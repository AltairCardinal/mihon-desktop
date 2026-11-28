package eu.kanade.tachiyomi.network

import android.webkit.CookieManager
import androidx.webkit.CookieManagerCompat
import androidx.webkit.WebViewFeature
import eu.kanade.tachiyomi.util.system.WebViewUtil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import java.io.IOException
import java.util.UUID
import kotlin.coroutines.resume

class AndroidCookieJar : CookieJar {

    private val observationLock = Any()
    private val observedUrls = linkedSetOf<HttpUrl>()
    private val exportEpoch = UUID.randomUUID().toString()

    /**
     * A bounded view of the system authority, not an atomic domain enumeration or a CAS receipt.
     * Revision zero and epoch identify this reader's lifetime only; import must not use them as a
     * native mutation version. Unknown paths never imply deletion.
     */
    fun exportSession(scope: CookieScope, urls: Set<HttpUrl>): AndroidCookieExportResult {
        return AndroidCookieSessions.access { exportNative(scope, urls) }
    }

    /** Read only the exact URLs needed by a host-owned Cookie declaration. */
    fun exportDeclaredSession(scope: CookieScope, site: HttpUrl, keys: Set<CookieKey>): AndroidCookieExportResult {
        if (scope.allowedHosts != setOf(site.host) || keys.size !in 1..16 || keys.any {
                it.canonicalDomain != site.host || it.partitionKey != null || !it.path.startsWith('/')
            }
        ) {
            return AndroidCookieExportResult.NeedsAdapter
        }
        val urls = keys.mapTo(linkedSetOf()) {
            val url = site.newBuilder().encodedPath(it.path).build()
            if (url.encodedPath != it.path) return AndroidCookieExportResult.NeedsAdapter
            url
        }
        return AndroidCookieSessions.access { exportNative(scope, urls, keys) }
    }

    private fun exportNative(
        scope: CookieScope,
        urls: Set<HttpUrl>,
        declaredKeys: Set<CookieKey>? = null,
    ): AndroidCookieExportResult {
        val routedHost = scope.allowedHosts.firstOrNull { !AndroidCookieSessions.allowsDefaultHost(it) }
        val native = if (routedHost == null) {
            manager
        } else {
            if (scope.allowedHosts.size != 1) return AndroidCookieExportResult.NeedsAdapter
            try {
                AndroidCookieSessions.managerFor(routedHost, manager)
            } catch (_: IOException) {
                return AndroidCookieExportResult.NeedsAdapter
            }
        } ?: return AndroidCookieExportResult.NeedsAdapter
        if (urls.size > MAX_URLS || urls.any {
                it.host !in scope.allowedHosts || it.username.isNotEmpty() || it.password.isNotEmpty() ||
                    it.query != null || it.fragment != null || it.encodedPath.length > MAX_PATH_LENGTH
            }
        ) {
            return AndroidCookieExportResult.NeedsAdapter
        }
        val coverage = if (declaredKeys == null) {
            synchronized(observationLock) { urls + observedUrls.filter { it.host in scope.allowedHosts } }
        } else {
            urls
        }
        if (coverage.isEmpty() || coverage.size > MAX_URLS) return AndroidCookieExportResult.NeedsAdapter
        return try {
            if (!WebViewFeature.isFeatureSupported(WebViewFeature.GET_COOKIE_INFO)) {
                return AndroidCookieExportResult.NeedsAdapter
            }
            val cookies = linkedMapOf<CookieKey, SessionCookie>()
            for (url in coverage) {
                val lines = CookieManagerCompat.getCookieInfo(native, url.toString())
                if (!AndroidNativeCookieInfo.collect(url, lines, cookies, declaredKeys)) {
                    return AndroidCookieExportResult.NeedsAdapter
                }
            }
            val snapshot = CookieSnapshot(
                scope,
                0,
                exportEpoch,
                System.currentTimeMillis(),
                cookies.values.toList(),
                CookieCoverage.Urls(coverage),
            )
            if (SourceSessionMerge.validate(snapshot) != null) {
                AndroidCookieExportResult.NeedsAdapter
            } else {
                AndroidCookieExportResult.Exported(snapshot)
            }
        } catch (_: RuntimeException) {
            // Capability failure must never disable local system WebView login or leak native data.
            AndroidCookieExportResult.NeedsAdapter
        }
    }

    private val manager = if (WebViewUtil.storageAccessible) CookieManager.getInstance() else null

    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
        observe(url, cookies.map { it.path })
        if (manager != null) AndroidCookieSessions.save(manager, this, url, cookies)
    }

    override fun loadForRequest(url: HttpUrl): List<Cookie> {
        return AndroidCookieSessions.access(unknown = true) {
            AndroidCookieSessions.bridgeLoad()
            getNative(url, AndroidCookieSessions.requestManager(url.host, manager))
        }
    }

    fun get(url: HttpUrl): List<Cookie> {
        return AndroidCookieSessions.access(unknown = true) {
            AndroidCookieSessions.markUnsafe()
            getNative(url, AndroidCookieSessions.managerFor(url.host, manager))
        }
    }

    private fun getNative(url: HttpUrl, native: CookieManager?): List<Cookie> {
        observe(url)
        val cookies = native?.getCookie(url.toString())

        return if (cookies != null && cookies.isNotEmpty()) {
            cookies.split(";").mapNotNull { Cookie.parse(url, it) }
        } else {
            emptyList()
        }
    }

    internal fun readBrowserCookies(url: HttpUrl, profile: AndroidCookieSessions.BrowserProfile): List<Cookie> =
        AndroidCookieSessions.access { getNative(url, profile.managerFor(url.host, manager)) }

    internal fun expireBrowserCookie(
        url: HttpUrl,
        profile: AndroidCookieSessions.BrowserProfile,
        name: String,
    ): Cookie? = AndroidCookieSessions.access {
        val native = profile.managerFor(url.host, manager) ?: return@access null
        val old = getNative(url, native).firstOrNull { it.name == name } ?: return@access null
        AndroidCookieSessions.nativeStart()
        try {
            native.setCookie(url.toString(), "$name=; Max-Age=0") { AndroidCookieSessions.nativeEnd() }
        } catch (failure: RuntimeException) {
            AndroidCookieSessions.nativeEnd()
            throw failure
        }
        old
    }

    fun remove(url: HttpUrl, cookieNames: List<String>? = null, maxAge: Int = -1): Int {
        return AndroidCookieSessions.access(unknown = true) {
            AndroidCookieSessions.requireDefaultHost(url.host)
            AndroidCookieSessions.markUnsafe()
            val unknownUnsettled = !AndroidCookieSessions.hasManagedBinding() && android.os.Looper.myLooper() == null
            val op = AndroidCookieChanges.start(
                target = if (unknownUnsettled) {
                    AndroidCookieScopeTarget.Global
                } else {
                    AndroidCookieScopeTarget.forHost(url.host)
                },
                origin = AndroidCookieChangeOrigin.HostClear,
                limited = true,
                host = if (unknownUnsettled) null else url.host,
            )
            if (unknownUnsettled) {
                try {
                    return@access removeNative(url, cookieNames, maxAge, null)
                } finally {
                    AndroidCookieChanges.unsettled(op)
                }
            }
            val pending = PendingClear(op)
            try {
                removeNative(url, cookieNames, maxAge, pending)
            } finally {
                pending.done()
            }
        }
    }

    /** User-host clear: preserve the URL clear, then precisely clear only registered, verified auth keys. */
    suspend fun clearObserved(url: HttpUrl): Int {
        val caller = currentCoroutineContext()
        return withContext(NonCancellable) {
            withContext(Dispatchers.IO) {
                caller.ensureActive()
                val (op, matching) = AndroidCookieSessions.access {
                    AndroidCookieSessions.requireDefaultHost(url.host)
                    AndroidCookieSessions.markUnsafe()
                    val matching = readClearableUrlCookies(url)
                    val domains = matching.orEmpty().filterNot { it.hostOnly }.mapTo(linkedSetOf()) {
                        it.canonicalDomain
                    }
                    val target = AndroidCookieScopeTarget.forHost(url.host).copy(domainWide = domains)
                    AndroidCookieChanges.start(target, AndroidCookieChangeOrigin.HostClear, host = url.host) to matching
                }
                val pending = PendingClear(op)
                val verified = pending.verified
                try {
                    val known = AndroidCookieChanges.declarations(url.host).filter {
                        AndroidCookieChanges.present(it, this@AndroidCookieJar)
                    }
                    val count = if (matching == null) {
                        withContext(Dispatchers.Main.immediate) {
                            if (!AndroidCookieChanges.current(op)) throw IOException("Cookie clear was superseded")
                            removeNative(url, null, -1, pending)
                        }
                    } else {
                        withTimeoutOrNull(10_000) { clearUrlCookies(url, matching, pending) }
                            ?: throw IOException("Native Cookie deletion timed out")
                    }
                    for (watch in known) {
                        val target = HttpUrl.Builder().scheme(
                            "https",
                        ).host(watch.key.canonicalDomain).encodedPath(watch.key.path).build()
                        val applied = expireUrlCookie(
                            target,
                            "${watch.key.name}=; Path=${watch.key.path}; Max-Age=0",
                            pending,
                        )
                        if (applied && AndroidCookieChanges.current(op) &&
                            AndroidCookieChanges.absent(watch, this@AndroidCookieJar) &&
                            AndroidCookieChanges.current(op)
                        ) {
                            verified.add(watch.identity)
                        }
                    }
                    if (known.any { it.identity !in verified }) {
                        throw java.io.IOException("Declared Cookie deletion was not verified")
                    }
                    count
                } finally {
                    pending.done()
                }
            }
        }
    }

    private fun readClearableUrlCookies(url: HttpUrl): List<SessionCookie>? {
        val native = manager ?: return null
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.GET_COOKIE_INFO)) return null
        val lines = CookieManagerCompat.getCookieInfo(native, url.toString())
        if (lines.size > CookieLimits().maxCookies) throw IOException("Cookie clear exceeded the native query budget")
        return lines.filterNot(CookieHttpAttributes::hasPartitioned).map { line ->
            AndroidNativeCookieInfo.parse(url, line)
                ?: throw IOException("Cookie clear could not identify a native slot")
        }
    }

    private suspend fun clearUrlCookies(url: HttpUrl, cookies: List<SessionCookie>, pending: PendingClear): Int {
        if (readClearableUrlCookies(url)?.toSet() != cookies.toSet()) {
            throw IOException("Cookie clear was superseded")
        }
        for (cookie in cookies) {
            val line = buildString {
                append("${cookie.name}=; Path=${cookie.path}; Max-Age=0")
                if (!cookie.hostOnly) append("; Domain=${cookie.canonicalDomain}")
                if (cookie.secure) append("; Secure")
                if (cookie.httpOnly) append("; HttpOnly")
            }
            if (!expireUrlCookie(url, line, pending)) throw IOException("Native Cookie deletion failed")
        }
        val remaining = readClearableUrlCookies(url)?.mapTo(hashSetOf()) { it.key to it.hostOnly }
        if (!AndroidCookieChanges.current(pending.op) || remaining == null ||
            cookies.any { (it.key to it.hostOnly) in remaining }
        ) {
            throw IOException("Native Cookie deletion was not verified")
        }
        return cookies.size
    }

    private suspend fun expireUrlCookie(url: HttpUrl, line: String, pending: PendingClear): Boolean =
        withTimeoutOrNull(10_000) {
            withContext(Dispatchers.Main.immediate) {
                val native = manager ?: return@withContext false
                if (!AndroidCookieChanges.current(pending.op)) return@withContext false
                suspendCancellableCoroutine { continuation ->
                    pending.add()
                    try {
                        native.setCookie(url.toString(), line) {
                            try {
                                if (continuation.isActive) continuation.resume(it)
                            } finally {
                                pending.done()
                            }
                        }
                    } catch (failure: RuntimeException) {
                        pending.done()
                        throw failure
                    }
                }
            }
        } ?: false

    private class PendingClear(val op: AndroidCookieMutation) {
        private val remaining = java.util.concurrent.atomic.AtomicInteger(1)
        val verified: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
        fun add() {
            remaining.incrementAndGet()
        }
        fun done() {
            if (remaining.decrementAndGet() == 0) AndroidCookieChanges.complete(op, verified)
        }
    }

    private fun removeNative(url: HttpUrl, cookieNames: List<String>?, maxAge: Int, pending: PendingClear?): Int {
        val urlString = url.toString()
        val cookies = manager?.getCookie(urlString) ?: return 0

        fun List<String>.filterNames(): List<String> {
            return if (cookieNames != null) {
                this.filter { it in cookieNames }
            } else {
                this
            }
        }

        return cookies.split(";")
            .map { it.substringBefore("=") }
            .filterNames()
            .onEach { name ->
                val native = manager ?: return@onEach
                if (pending == null) {
                    native.setCookie(urlString, "$name=;Max-Age=$maxAge")
                    return@onEach
                }
                pending.add()
                val submitted = java.util.concurrent.CountDownLatch(1)
                val write = Runnable {
                    try {
                        native.setCookie(urlString, "$name=;Max-Age=$maxAge") { pending.done() }
                    } catch (
                        _: RuntimeException,
                    ) {
                        pending.done()
                    } finally {
                        submitted.countDown()
                    }
                }
                if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
                    write.run()
                } else {
                    android.os.Handler(android.os.Looper.getMainLooper()).post(write)
                    if (!submitted.await(10, java.util.concurrent.TimeUnit.SECONDS)) {
                        throw java.io.IOException("Cookie deletion submission is pending")
                    }
                }
            }
            .count()
    }

    fun removeAll() {
        AndroidCookieSessions.access(unknown = true) {
            AndroidCookieSessions.requireDefaultOnly()
            AndroidCookieSessions.markUnsafe()
            val op = AndroidCookieChanges.start(null, AndroidCookieChangeOrigin.HostClear)
            try {
                val known = AndroidCookieChanges.declarations().filter { AndroidCookieChanges.present(it, this) }
                val native = manager
                if (native == null) {
                    AndroidCookieChanges.complete(op)
                } else {
                    native.removeAllCookies { removed ->
                        val deleted = if (removed && AndroidCookieChanges.current(op)) {
                            known.filter {
                                runCatching { AndroidCookieChanges.absent(it, this) }.getOrDefault(false) &&
                                    AndroidCookieChanges.current(op)
                            }.mapTo(mutableSetOf()) { it.identity }
                        } else {
                            emptySet()
                        }
                        AndroidCookieChanges.complete(op, deleted)
                    }
                }
            } catch (failure: Exception) {
                AndroidCookieChanges.complete(op)
                throw failure
            }
        }
    }

    private fun observe(url: HttpUrl, paths: List<String> = emptyList()) = synchronized(observationLock) {
        // Request URLs can contain tokens. Only the origin/root and parsed Cookie paths are kept;
        // values remain exclusively in CookieManager. These are candidates, never full-domain coverage.
        for (path in listOf("/") + paths) {
            if (path.length > MAX_PATH_LENGTH) continue
            val candidate = url.newBuilder().username("").password("").encodedPath(path)
                .query(null).fragment(null).build()
            observedUrls.remove(candidate)
            observedUrls.add(candidate)
            if (observedUrls.size > MAX_URLS) observedUrls.remove(observedUrls.first())
        }
    }

    private companion object {
        const val MAX_URLS = 64
        const val MAX_PATH_LENGTH = 2048
    }
}

sealed interface AndroidCookieExportResult {
    data class Exported(val snapshot: CookieSnapshot) : AndroidCookieExportResult
    data object NeedsAdapter : AndroidCookieExportResult
}
