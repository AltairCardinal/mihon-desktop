package eu.kanade.tachiyomi.network

import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import okhttp3.Call
import okhttp3.Cookie
import okhttp3.HttpUrl
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

interface AndroidCookieJournal {
    fun read(): String?
    fun compareAndSet(expected: String?, value: String?): Boolean
}

enum class AndroidCookieSessionStatus { Initializing, Ready, Applying, RepairRequired }
enum class AndroidCookieImportResult {
    Applied,
    Restored,
    NothingPending,
    Busy,
    NeedsRestart,
    NeedsAdapter,
    BudgetExceeded,
    Conflict,
    RepairRequired,
    StorageFailure,
    NativeFailure,
}

/** Process/profile native authority guard. No constructor/reset can clear its history. */
object AndroidCookieSessions {
    private val lock = Any()
    private var phase = AndroidCookieSessionStatus.Ready

    @Volatile private var engine: AndroidCookieImportEngine? = null
    private var everCreated = false
    private var unsafe = false
    private var readers = 0
    private var nativePending = 0
    private var activationRoutes = emptyMap<String, CookieManager?>()
    private val calls = mutableSetOf<Call>()
    private val denied = mutableSetOf<Call>()
    private class Binding(val call: Call, var loads: Int = 0, var proof: Boolean = false)
    private val bound = ThreadLocal<Binding?>()
    val status get() = synchronized(lock) { phase }

    /** The real Application closes access before importing lazy business DI. Plain ABI users stay local-only. */
    fun beginInitialization() = synchronized(lock) {
        check(engine == null) { "Cookie recovery owner is already initialized" }
        phase = AndroidCookieSessionStatus.Initializing
    }

    fun initialize(journal: AndroidCookieJournal) = initialize(journal, null)

    fun initialize(journal: AndroidCookieJournal, activationJournal: AndroidCookieJournal?) {
        val owner = synchronized(lock) {
            check(engine == null) { "Cookie recovery owner is already initialized" }
            AndroidCookieImportEngine(journal, activationJournal).also { engine = it }
        }
        owner.initialize()
    }

    fun allowWebView(): Boolean = synchronized(lock) {
        if (phase != AndroidCookieSessionStatus.Ready ||
            activationRoutes.isNotEmpty() ||
            !eu.kanade.tachiyomi.util.system.WebViewUtil.storageAccessible
        ) {
            false
        } else {
            everCreated = true
            true
        }
    }

    internal fun restoreActivationRoutes(routes: Map<String, CookieManager?>) = synchronized(lock) {
        check(phase == AndroidCookieSessionStatus.Initializing)
        activationRoutes = routes.toMap()
    }

    internal fun allowsDefaultHost(host: String): Boolean = synchronized(lock) { host !in activationRoutes }

    internal fun managerFor(host: String, default: CookieManager?): CookieManager? = synchronized(lock) {
        if (host !in activationRoutes) return@synchronized default
        activationRoutes[host] ?: throw IOException("Cookie profile recovery is pending for this host")
    }

    internal fun requireDefaultHost(host: String) {
        if (!allowsDefaultHost(host)) throw IOException("Cookie profile recovery is pending for this host")
    }

    internal fun requireDefaultOnly() = synchronized(lock) {
        if (activationRoutes.isNotEmpty()) throw IOException("Cookie profile recovery is pending")
    }

    suspend fun applyPatch(
        scope: CookieScope,
        cookies: List<SessionCookie>,
        deletes: Set<CookieKey> = emptySet(),
        expected: List<SessionCookie> = emptyList(),
    ): AndroidCookieImportResult =
        engine?.apply(scope, cookies, deletes, expected) ?: AndroidCookieImportResult.NeedsAdapter

    suspend fun recover(): AndroidCookieImportResult = engine?.recover() ?: AndroidCookieImportResult.RepairRequired

    suspend fun prepareHotProfile(scope: CookieScope): AndroidCookieImportResult =
        engine?.prepareHotProfile(scope) ?: AndroidCookieImportResult.NeedsAdapter

    internal fun callStart(call: Call) = synchronized(lock) {
        if (phase == AndroidCookieSessionStatus.Ready) calls.add(call) else denied.add(call)
        Unit
    }
    internal fun callFinished(call: Call) = synchronized(lock) {
        calls.remove(call)
        denied.remove(call)
        Unit
    }
    internal fun <T> bind(call: Call, action: () -> T): T {
        val previous = bound.get()
        val frame = synchronized(lock) {
            if (call in denied) throw IOException("Cookie recovery is pending")
            if (call in calls) {
                readers++
                Binding(call)
            } else {
                null
            }
        }
        bound.set(frame)
        return try {
            action()
        } finally {
            if (frame != null) {
                synchronized(lock) {
                    if (frame.loads != 1 || !frame.proof) unsafe = true
                    readers--
                }
            }
            bound.set(previous)
        }
    }

    internal fun bridgeLoad() {
        bound.get()?.let { it.loads++ }
    }
    internal fun prove(call: Call) {
        bound.get()?.takeIf { it.call === call }?.proof = true
    }

    internal fun <T> access(unknown: Boolean = false, action: () -> T): T {
        synchronized(lock) {
            ready()
            if (unknown && bound.get() == null) unsafe = true
            readers++
        }
        return try {
            action()
        } finally {
            synchronized(lock) { readers-- }
        }
    }

    private fun ready() {
        if (phase != AndroidCookieSessionStatus.Ready) throw IOException("Cookie recovery is pending")
    }

    internal fun claim(recovery: Boolean = false): AndroidCookieImportResult? = synchronized(lock) {
        when {
            recovery && phase == AndroidCookieSessionStatus.Ready -> AndroidCookieImportResult.NothingPending
            recovery && phase != AndroidCookieSessionStatus.RepairRequired -> AndroidCookieImportResult.Busy
            !recovery && phase == AndroidCookieSessionStatus.RepairRequired -> AndroidCookieImportResult.RepairRequired
            !recovery && phase != AndroidCookieSessionStatus.Ready -> AndroidCookieImportResult.Busy
            calls.isNotEmpty() || readers != 0 || nativePending != 0 -> AndroidCookieImportResult.Busy
            !recovery && everCreated -> AndroidCookieImportResult.NeedsRestart
            !recovery && unsafe -> AndroidCookieImportResult.NeedsAdapter
            else -> {
                phase = AndroidCookieSessionStatus.Applying
                null
            }
        }
    }

    internal fun finish(result: AndroidCookieImportResult): AndroidCookieImportResult {
        synchronized(lock) { phase = AndroidCookieSessionStatus.Ready }
        return result
    }
    internal fun repair(): AndroidCookieImportResult {
        synchronized(lock) { phase = AndroidCookieSessionStatus.RepairRequired }
        return AndroidCookieImportResult.RepairRequired
    }
    internal fun nativeStart() = synchronized(lock) {
        nativePending++
        Unit
    }
    internal fun nativeEnd() = synchronized(lock) {
        nativePending--
        Unit
    }
    internal fun nativeSettled() = synchronized(lock) { nativePending == 0 }
    internal fun markUnsafe() = synchronized(lock) { unsafe = true }

    internal fun hasManagedBinding(): Boolean = bound.get() != null && engine != null

    internal fun save(
        defaultManager: CookieManager,
        jar: AndroidCookieJar,
        url: HttpUrl,
        cookies: List<Cookie>,
    ) = access(unknown = true) {
        val manager = managerFor(url.host, defaultManager) ?: return@access
        markUnsafe()
        if (cookies.isEmpty()) return@access
        val managed = hasManagedBinding()
        val change = AndroidCookieChanges.start(
            target = if (managed) {
                AndroidCookieScopeTarget.forCookies(url.host, cookies)
            } else {
                AndroidCookieScopeTarget.Global
            },
            origin = AndroidCookieChangeOrigin.JarWrite,
            limited = true,
            host = if (managed) url.host else null,
        )
        if (!managed) {
            try {
                cookies.forEach { manager.setCookie(url.toString(), it.toString()) }
            } finally {
                AndroidCookieChanges.unsettled(change)
            }
            return@access
        }
        run {
            val submitted = CountDownLatch(1)
            val done = CountDownLatch(cookies.size)
            val remaining = java.util.concurrent.atomic.AtomicInteger(cookies.size)
            val deleted = java.util.concurrent.ConcurrentHashMap.newKeySet<CookieKey>()
            val watches = AndroidCookieChanges.declarations(url.host)
            fun finish() {
                if (remaining.decrementAndGet() != 0) return
                val verified = if (AndroidCookieChanges.current(change)) {
                    watches.filter { watch ->
                        watch.key in deleted && AndroidCookieChanges.current(change) &&
                            runCatching { AndroidCookieChanges.absent(watch, jar) }.getOrDefault(false) &&
                            AndroidCookieChanges.current(change)
                    }.mapTo(mutableSetOf()) { it.identity }
                } else {
                    emptySet()
                }
                AndroidCookieChanges.complete(change, verified)
            }
            cookies.forEach { nativeStart() }
            val write = Runnable {
                cookies.forEach { cookie ->
                    try {
                        manager.setCookie(url.toString(), cookie.toString()) { accepted ->
                            if (accepted && cookie.persistent && cookie.hostOnly && cookie.domain == url.host &&
                                cookie.expiresAt <= System.currentTimeMillis()
                            ) {
                                deleted.add(CookieKey(cookie.name, cookie.domain, cookie.path))
                            }
                            nativeEnd()
                            finish()
                            done.countDown()
                        }
                    } catch (_: RuntimeException) {
                        synchronized(lock) { unsafe = true }
                        nativeEnd()
                        finish()
                        done.countDown()
                    }
                }
                submitted.countDown()
            }
            if (Looper.myLooper() == Looper.getMainLooper()) {
                write.run()
            } else {
                Handler(Looper.getMainLooper()).post(write)
                if (!submitted.await(10, TimeUnit.SECONDS)) throw IOException("Cookie write submission is pending")
                if (bound.get() != null && engine != null && !done.await(10, TimeUnit.SECONDS)) {
                    throw IOException("Cookie write completion is pending")
                }
            }
        }
    }
}
