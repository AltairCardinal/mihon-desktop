package eu.kanade.tachiyomi.network

import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.WebView
import androidx.webkit.CookieManagerCompat
import androidx.webkit.Profile
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import eu.kanade.tachiyomi.util.system.WebViewUtil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Cookie
import okhttp3.HttpUrl
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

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
    internal const val COPY_MANGA_WEBSITE_DOMAIN = "copy4000.com"
    internal val copyMangaWebsiteKey = CookieKey("token", COPY_MANGA_WEBSITE_DOMAIN, "/")

    private fun isCopyMangaHost(host: String) =
        host == COPY_MANGA_WEBSITE_DOMAIN || host.endsWith(".$COPY_MANGA_WEBSITE_DOMAIN")

    private val lock = Any()
    private var phase = AndroidCookieSessionStatus.Ready

    @Volatile private var engine: AndroidCookieImportEngine? = null
    private var everCreated = false
    private var untrackedWebView = false
    private var unsafe = false
    private var hotUnsupported = false
    private var hotApplying = false
    private var retiring = false
    private var writes = 0
    private var writeRevision = 0L
    private var readers = 0
    private var nativePending = 0
    internal class NamedBackend(val route: AndroidCookieActivationState.Route, val manager: CookieManager) {
        val name get() = route.profile.name

        @Volatile var current = true
    }
    private var activationRoutes = emptyMap<String, NamedBackend?>()

    @Volatile private var defaultBrowserAuthority = Any()

    private val browserProfiles = mutableSetOf<BrowserProfile>()
    private var defaultStorageReservation: Any? = null

    /** A finite local storage read/CAS may proceed only with no live default-profile browser. */
    fun reserveDefaultBrowserStorage(host: String): AutoCloseable? = synchronized(lock) {
        if (phase != AndroidCookieSessionStatus.Ready || host in activationRoutes ||
            defaultStorageReservation != null || browserProfiles.any { it.backend == null }
        ) {
            return@synchronized null
        }
        val reservation = Any()
        defaultStorageReservation = reservation
        AutoCloseable {
            synchronized(lock) {
                if (defaultStorageReservation === reservation) defaultStorageReservation = null
            }
        }
    }
    private val sealedRetirements = mutableMapOf<Pair<String, String?>, Set<CookieKey>>()
    internal class CallRoutes(
        val call: Call,
        val managers: Map<String, NamedBackend?>,
        val defaultBrowserAuthority: Any,
    )
    private val calls = mutableMapOf<Call, CallRoutes?>()
    private val denied = mutableSetOf<Call>()
    private class Binding(
        val call: Call,
        val routes: CallRoutes?,
        val body: Boolean = false,
        var loads: Int = 0,
        var proof: Boolean = false,
    )
    private val bound = ThreadLocal<Binding?>()
    val status get() = synchronized(lock) { phase }

    /** The real Application closes access before importing lazy business DI. Plain ABI users stay local-only. */
    fun beginInitialization() = synchronized(lock) {
        check(engine == null) { "Cookie recovery owner is already initialized" }
        phase = AndroidCookieSessionStatus.Initializing
    }

    fun initialize(journal: AndroidCookieJournal) = initialize(journal, null)

    /**
     * The startup action runs after native Cookie recovery and before public Cookie or browser access.
     * It must own its failure handling and use only its bounded, direct native operation.
     */
    fun initialize(
        journal: AndroidCookieJournal,
        activationJournal: AndroidCookieJournal?,
        beforeFirstReady: suspend (ColdStart) -> Unit = {},
    ) {
        val owner = synchronized(lock) {
            check(engine == null) { "Cookie recovery owner is already initialized" }
            check(phase == AndroidCookieSessionStatus.Initializing) { "Cookie startup has not closed public access" }
            AndroidCookieImportEngine(journal, activationJournal, beforeFirstReady).also { engine = it }
        }
        owner.initialize()
    }

    class ColdStart internal constructor(
        private val clear: suspend (HttpUrl, () -> Boolean, (() -> Unit) -> Boolean) -> Boolean,
    ) {
        private val active = AtomicBoolean(true)

        fun ownsDefaultRoute(host: String): Boolean = active.get() && allowsDefaultHost(host)

        /** Recovery must inspect the registry without loading the profile whose name it owns. */
        suspend fun deleteUnloadedIsolatedProfile(name: String): Boolean = withContext(Dispatchers.Main.immediate) {
            if (!active.get() || !validIsolatedName(name)) return@withContext false
            runCatching {
                val store = isolatedProfileStore() ?: return@runCatching false
                // A missing registry entry cannot prove that WebView discarded its numbered directory.
                name in store.allProfileNames && store.deleteProfile(name) &&
                    active.get() && name !in store.allProfileNames
            }.getOrDefault(false)
        }

        suspend fun clearHostOnlyCookies(
            page: HttpUrl,
            isCurrent: () -> Boolean,
            authorizeWrite: (() -> Unit) -> Boolean,
        ): Boolean = clear(page, { ownsDefaultRoute(page.host) && isCurrent() }) { submit ->
            ownsDefaultRoute(page.host) && authorizeWrite(submit)
        }

        internal fun release() {
            active.set(false)
        }
    }

    fun canScheduleDefaultBrowserClear(host: String): Boolean =
        status == AndroidCookieSessionStatus.Ready && allowsDefaultHost(host) &&
            WebViewFeature.isFeatureSupported(WebViewFeature.GET_COOKIE_INFO)

    /** A newly constructed native view used by the cold startup owner must not have a named profile. */
    fun isDefaultNativeProfile(view: WebView): Boolean =
        !WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE) ||
            WebViewCompat.getProfile(view).name == Profile.DEFAULT_PROFILE_NAME

    /** This profile is never registered as the active Cookie route. */
    class IsolatedProfile internal constructor(private val profile: Profile) {
        /** Empty metadata at every declared request URL is the only token-only candidate we accept. */
        fun hasNoCookies(urls: Set<HttpUrl>): Boolean = hasOnlyCookies(urls) { false }

        /** Values stay in the original isolated profile; only exact independently declared metadata is accepted. */
        fun hasOnlyCookies(urls: Set<HttpUrl>, accepts: (SessionCookie) -> Boolean): Boolean = runCatching {
            status == AndroidCookieSessionStatus.Ready && urls.isNotEmpty() && urls.size <= 16 &&
                WebViewFeature.isFeatureSupported(WebViewFeature.GET_COOKIE_INFO) &&
                urls.all { url ->
                    val lines = CookieManagerCompat.getCookieInfo(profile.cookieManager, url.toString())
                    lines.size <= 16 && lines.all { line ->
                        AndroidNativeCookieInfo.parse(url, line)?.let(accepts) == true
                    }
                }
        }.getOrDefault(false)

        fun bind(view: WebView): Boolean = runCatching {
            if (status != AndroidCookieSessionStatus.Ready ||
                profile.name !in isolatedProfileStore()?.allProfileNames.orEmpty()
            ) {
                return@runCatching false
            }
            WebViewCompat.setProfile(view, profile.name)
            matches(view)
        }.getOrDefault(false)

        fun matches(view: WebView): Boolean = runCatching {
            val actual = WebViewCompat.getProfile(view)
            actual.name == profile.name && actual.cookieManager === profile.cookieManager
        }.getOrDefault(false)
    }

    suspend fun isUnusedIsolatedProfileName(name: String): Boolean = withContext(Dispatchers.Main.immediate) {
        if (!validIsolatedName(name) || status != AndroidCookieSessionStatus.Ready) return@withContext false
        runCatching {
            val store = isolatedProfileStore() ?: return@runCatching false
            name !in store.allProfileNames
        }.getOrDefault(false)
    }

    suspend fun createIsolatedProfile(name: String): IsolatedProfile? = withContext(Dispatchers.Main.immediate) {
        if (!validIsolatedName(name) || status != AndroidCookieSessionStatus.Ready) return@withContext null
        runCatching {
            val store = isolatedProfileStore() ?: return@runCatching null
            if (name in store.allProfileNames) return@runCatching null
            val profile = store.getOrCreateProfile(name)
            if (profile.name != name || profile.cookieManager === CookieManager.getInstance()) return@runCatching null
            IsolatedProfile(profile)
        }.getOrNull()
    }

    private fun isolatedProfileStore(): ProfileStore? =
        if (WebViewUtil.storageAccessible && WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
            ProfileStore.getInstance()
        } else {
            null
        }

    private fun validIsolatedName(name: String): Boolean =
        name.length in 1..96 && name != Profile.DEFAULT_PROFILE_NAME &&
            name.all { it in 'a'..'z' || it in '0'..'9' || it == '-' }

    fun allowWebView(): Boolean = synchronized(lock) {
        if (phase != AndroidCookieSessionStatus.Ready ||
            activationRoutes.isNotEmpty() ||
            !eu.kanade.tachiyomi.util.system.WebViewUtil.storageAccessible
        ) {
            false
        } else {
            everCreated = true
            untrackedWebView = true
            true
        }
    }

    class BrowserProfile internal constructor(
        internal val backend: NamedBackend?,
        private val defaultAuthority: Any,
        private val host: String?,
        private val originatingCall: CallRoutes? = null,
    ) {
        @Volatile private var released = false

        internal fun isCurrent() = !released && (backend?.current ?: (defaultAuthority === defaultBrowserAuthority))

        fun bind(view: WebView): Boolean {
            synchronized(lock) {
                val pendingCall = originatingCall?.let { calls[it.call] === it } == true
                if (released || phase != AndroidCookieSessionStatus.Ready || (!isCurrent() && !pendingCall) ||
                    (backend == null && defaultStorageReservation != null)
                ) {
                    return false
                }
                if (this !in browserProfiles && browserProfiles.size >= MAX_BROWSER_PROFILES) return false
                browserProfiles += this
            }
            val named = backend ?: return true
            return runCatching {
                val store = ProfileStore.getInstance()
                if (named.name !in store.allProfileNames) return@runCatching false
                val existing = store.getProfile(named.name) ?: return@runCatching false
                if (existing.name != named.name || existing.cookieManager !== named.manager) return@runCatching false
                WebViewCompat.setProfile(view, named.name)
                val bound = WebViewCompat.getProfile(view)
                bound.name == named.name && bound.cookieManager === named.manager
            }.getOrDefault(false)
        }

        internal fun managerFor(targetHost: String, default: CookieManager?): CookieManager? {
            if (released || targetHost != host) return null
            return backend?.manager ?: default
        }

        fun release() {
            val removed = synchronized(lock) {
                released = true
                browserProfiles.remove(this)
            }
            if (removed) engine?.checkRuntimeRetirements()
        }
    }

    fun canOpenBrowser(host: String?): Boolean = synchronized(lock) { browserProfileAvailable(host) }

    fun browserProfile(host: String?): BrowserProfile? = synchronized(lock) {
        if (!browserProfileAvailable(host)) return@synchronized null
        everCreated = true
        BrowserProfile(host?.let(activationRoutes::get), defaultBrowserAuthority, host)
    }

    internal fun browserProfileForCall(call: Call, host: String): BrowserProfile? = synchronized(lock) {
        val routes = bound.get()?.routes?.takeIf { it.call === call }
        if (routes == null) {
            if (!allowWebView()) return@synchronized null
            return@synchronized BrowserProfile(null, defaultBrowserAuthority, host)
        }
        if (phase != AndroidCookieSessionStatus.Ready ||
            !eu.kanade.tachiyomi.util.system.WebViewUtil.storageAccessible
        ) {
            return@synchronized null
        }
        val named = routes.managers[host]
        if (host in routes.managers && named == null) return@synchronized null
        everCreated = true
        BrowserProfile(named, routes.defaultBrowserAuthority, host, routes)
    }

    private fun browserProfileAvailable(host: String?): Boolean =
        phase == AndroidCookieSessionStatus.Ready &&
            (defaultStorageReservation == null || host?.let(activationRoutes::get) != null) &&
            eu.kanade.tachiyomi.util.system.WebViewUtil.storageAccessible &&
            (activationRoutes.isEmpty() || host?.let(activationRoutes::get) != null)

    internal fun restoreActivationRoutes(routes: AndroidCookieActivationState.Restored?) = synchronized(lock) {
        check(phase == AndroidCookieSessionStatus.Initializing)
        activationRoutes = routes?.let { restored ->
            restored.state.activeRoutes.mapValues { (host, route) ->
                restored.managers[host]?.let { NamedBackend(route, it) }
            }
        }.orEmpty()
    }

    internal fun allowsDefaultHost(host: String): Boolean = synchronized(lock) { host !in activationRoutes }

    internal fun activeNamedBackend(host: String): NamedBackend? = synchronized(lock) {
        if (host !in activationRoutes) return@synchronized null
        activationRoutes[host] ?: throw IOException("Cookie profile recovery is pending for this host")
    }

    internal fun managerFor(host: String, default: CookieManager?): CookieManager? = synchronized(lock) {
        managerFor(activationRoutes, host, default)
    }

    internal fun requestManager(host: String, default: CookieManager?): CookieManager? = synchronized(lock) {
        managerFor(bound.get()?.routes?.managers ?: activationRoutes, host, default)
    }

    private fun managerFor(
        routes: Map<String, NamedBackend?>,
        host: String,
        default: CookieManager?,
    ): CookieManager? {
        if (host !in routes) return default
        return routes[host]?.manager ?: throw IOException("Cookie profile recovery is pending for this host")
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
        exactSiteDomain: Boolean = false,
    ): AndroidCookieImportResult =
        engine?.apply(scope, cookies, deletes, expected, exactSiteDomain) ?: AndroidCookieImportResult.NeedsAdapter

    fun captureCopyMangaWebsiteCookies(): List<SessionCookie>? = access {
        if (synchronized(lock) { activationRoutes.keys.any(::isCopyMangaHost) }) {
            null
        } else {
            engine?.readCopyMangaWebsiteCookies()
        }
    }

    /** The verified CopyManga site uses a persistent non-Secure Domain Cookie in the default profile. */
    suspend fun applyCopyMangaWebsitePatch(
        cookies: List<SessionCookie>,
        deletes: Set<CookieKey>,
        expected: List<SessionCookie>,
        expectedGeneration: Long,
        authorizeNativeWrite: ((() -> Unit) -> Boolean)? = null,
        authorizeCommit: (suspend (() -> Boolean) -> Boolean)? = null,
    ): AndroidCookieImportResult = engine?.apply(
        CookieScope("host:$COPY_MANGA_WEBSITE_DOMAIN", setOf(COPY_MANGA_WEBSITE_DOMAIN)),
        cookies,
        deletes,
        expected,
        exactSiteDomain = true,
        copyMangaWebsite = true,
        expectedGeneration = expectedGeneration,
        authorizeNativeWrite = authorizeNativeWrite,
        authorizeCommit = authorizeCommit,
    ) ?: AndroidCookieImportResult.NeedsAdapter

    suspend fun recover(): AndroidCookieImportResult = engine?.recover() ?: AndroidCookieImportResult.RepairRequired

    suspend fun prepareHotProfile(scope: CookieScope): AndroidCookieImportResult =
        engine?.prepareHotProfile(scope) ?: AndroidCookieImportResult.NeedsAdapter

    suspend fun activatePreparedProfile(
        scope: CookieScope,
        cookies: List<SessionCookie>,
        expected: List<SessionCookie>,
        preserve: Set<CookieKey>,
        deletes: Set<CookieKey> = emptySet(),
        authorizeNativeWrite: ((operation: () -> Unit) -> Boolean)? = null,
        authorizeCommit: suspend (operation: () -> AndroidCookieImportResult) -> AndroidCookieImportResult = { it() },
        canCommit: () -> Boolean,
    ): AndroidCookieImportResult =
        engine?.activatePreparedProfile(
            scope,
            cookies,
            expected,
            preserve,
            deletes,
            authorizeNativeWrite,
            authorizeCommit,
            canCommit,
        )
            ?: AndroidCookieImportResult.NeedsAdapter

    internal fun beginHot(): AndroidCookieImportResult? = synchronized(lock) {
        when {
            phase == AndroidCookieSessionStatus.RepairRequired -> AndroidCookieImportResult.RepairRequired
            phase != AndroidCookieSessionStatus.Ready || hotApplying -> AndroidCookieImportResult.Busy
            untrackedWebView -> AndroidCookieImportResult.NeedsRestart
            hotUnsupported -> AndroidCookieImportResult.NeedsAdapter
            else -> {
                hotApplying = true
                null
            }
        }
    }

    internal fun endHot() = synchronized(lock) { hotApplying = false }

    internal fun hotWriteRevision(): Long? = synchronized(lock) {
        writeRevision.takeIf {
            hotApplying && !untrackedWebView && !hotUnsupported && writes == 0 && nativePending == 0
        }
    }

    internal fun publishHot(
        host: String,
        backend: NamedBackend,
        revision: Long,
        canCommit: () -> Boolean,
        persist: () -> Boolean,
    ): AndroidCookieImportResult = synchronized(lock) {
        if (hotWriteRevision() != revision || !canCommit()) return@synchronized AndroidCookieImportResult.Conflict
        if (!persist()) return@synchronized AndroidCookieImportResult.StorageFailure
        activationRoutes[host]?.current = false
        defaultBrowserAuthority = Any()
        AndroidCookieChanges.authorityBoundary()
        activationRoutes = activationRoutes + (host to backend)
        AndroidCookieImportResult.Applied
    }

    internal fun beginRetirement(retirement: AndroidCookieActivationState.Retirement): CookieManager? =
        synchronized(lock) {
            if (phase != AndroidCookieSessionStatus.Ready || hotApplying || retiring ||
                nativePending != 0 || writes != 0
            ) {
                return@synchronized null
            }
            val host = retirement.host
            val previous = retirement.profile?.name
            val active = activationRoutes[host]?.takeUnless { it.name == previous } ?: return@synchronized null
            if (browserProfiles.any { it.backend?.name == previous } ||
                calls.values.any { routes ->
                    routes == null ||
                        if (previous == null) host !in routes.managers else routes.managers[host]?.name == previous
                }
            ) {
                return@synchronized null
            }
            sealedRetirements[host to previous] = retirement.keys
            retiring = true
            active.manager
        }

    internal fun finishRetirement() = synchronized(lock) { retiring = false }

    internal fun callStart(call: Call, canPin: Boolean) = synchronized(lock) {
        if (phase == AndroidCookieSessionStatus.Ready) {
            if (!canPin) hotUnsupported = true
            calls[call] = if (canPin) CallRoutes(call, activationRoutes, defaultBrowserAuthority) else null
        } else {
            denied.add(call)
        }
        Unit
    }

    internal fun callRoutes(call: Call): CallRoutes? = synchronized(lock) { calls[call] }

    internal fun callFinished(call: Call) {
        synchronized(lock) {
            calls.remove(call)
            denied.remove(call)
        }
        engine?.checkRuntimeRetirements()
    }
    internal fun <T> bind(call: Call, action: () -> T): T {
        val previous = bound.get()
        val frame = synchronized(lock) {
            if (call in denied) throw IOException("Cookie recovery is pending")
            if (call in calls) {
                readers++
                Binding(call, calls[call])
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
                    if (frame.loads > 1 && frame.routes == null) hotUnsupported = true
                    readers--
                }
            }
            bound.set(previous)
        }
    }

    internal fun <T> bindBody(routes: CallRoutes, action: () -> T): T {
        val previous = bound.get()
        bound.set(Binding(routes.call, routes, body = true))
        return try {
            action()
        } finally {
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
            if (unknown && bound.get() == null) markUnsafe()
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

    internal fun claim(
        recovery: Boolean = false,
        startup: Boolean = false,
        copyMangaWebsite: Boolean = false,
    ): AndroidCookieImportResult? = synchronized(lock) {
        val recoveryPhase = if (startup) {
            AndroidCookieSessionStatus.Initializing
        } else {
            AndroidCookieSessionStatus.RepairRequired
        }
        when {
            recovery && phase == AndroidCookieSessionStatus.Ready -> AndroidCookieImportResult.NothingPending
            recovery && phase != recoveryPhase -> AndroidCookieImportResult.Busy
            !recovery && phase == AndroidCookieSessionStatus.RepairRequired -> AndroidCookieImportResult.RepairRequired
            !recovery && phase != AndroidCookieSessionStatus.Ready -> AndroidCookieImportResult.Busy
            hotApplying || retiring || calls.isNotEmpty() || readers != 0 || nativePending != 0 ->
                AndroidCookieImportResult.Busy
            copyMangaWebsite && (defaultStorageReservation != null || browserProfiles.any { it.backend == null }) ->
                AndroidCookieImportResult.Busy
            copyMangaWebsite && (untrackedWebView || hotUnsupported || activationRoutes.keys.any(::isCopyMangaHost)) ->
                AndroidCookieImportResult.NeedsRestart
            !recovery && !copyMangaWebsite && everCreated -> AndroidCookieImportResult.NeedsRestart
            !recovery && !copyMangaWebsite && unsafe -> AndroidCookieImportResult.NeedsAdapter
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
    internal fun nativeEnd() {
        val settled = synchronized(lock) {
            nativePending--
            nativePending == 0 && !retiring
        }
        if (settled) engine?.checkRuntimeRetirements()
    }
    internal fun nativeSettled() = synchronized(lock) { nativePending == 0 }
    internal fun markUnsafe() = synchronized(lock) {
        unsafe = true
        hotUnsupported = true
    }

    internal fun hasManagedBinding(): Boolean = bound.get()?.body == false && engine != null

    internal fun save(
        defaultManager: CookieManager,
        jar: AndroidCookieJar,
        url: HttpUrl,
        cookies: List<Cookie>,
    ) = access(unknown = true) {
        val (manager, active, accepted) = synchronized(lock) {
            val pinned = bound.get()?.routes
            if (pinned == null && url.host in activationRoutes) {
                throw IOException("Cookie write has no profile route for this call")
            }
            val native = managerFor(pinned?.managers ?: activationRoutes, url.host, defaultManager)
                ?: return@access
            unsafe = true
            if (cookies.isEmpty()) return@access
            val active = native === managerFor(activationRoutes, url.host, defaultManager)
            val sealed = if (active) null else sealedRetirements[url.host to pinned?.managers?.get(url.host)?.name]
            val accepted = if (sealed == null) {
                cookies
            } else {
                cookies.filterNot { CookieKey(it.name, it.domain, it.path) in sealed }
            }
            if (accepted.isEmpty()) return@access
            if (writeRevision == Long.MAX_VALUE) hotUnsupported = true else writeRevision++
            writes++
            Triple(native, active, accepted)
        }
        try {
            writeResponseCookies(manager, active, jar, url, accepted)
        } finally {
            val settled = synchronized(lock) {
                writes--
                writes == 0 && nativePending == 0 && !retiring
            }
            if (settled) engine?.checkRuntimeRetirements()
        }
    }

    private fun writeResponseCookies(
        manager: CookieManager,
        active: Boolean,
        jar: AndroidCookieJar,
        url: HttpUrl,
        cookies: List<Cookie>,
    ) {
        val managed = hasManagedBinding()
        val change = if (active) {
            AndroidCookieChanges.start(
                target = if (managed) {
                    AndroidCookieScopeTarget.forCookies(url.host, cookies)
                } else {
                    AndroidCookieScopeTarget.Global
                },
                origin = AndroidCookieChangeOrigin.JarWrite,
                limited = true,
                host = if (managed) url.host else null,
            )
        } else {
            null
        }
        if (!managed && bound.get()?.routes == null) {
            try {
                cookies.forEach { manager.setCookie(url.toString(), it.toString()) }
            } finally {
                change?.let(AndroidCookieChanges::unsettled)
            }
            return
        }
        run {
            val submitted = CountDownLatch(1)
            val done = CountDownLatch(cookies.size)
            val remaining = java.util.concurrent.atomic.AtomicInteger(cookies.size)
            val deleted = java.util.concurrent.ConcurrentHashMap.newKeySet<CookieKey>()
            val changed = java.util.concurrent.ConcurrentHashMap.newKeySet<CookieKey>()
            val watches = AndroidCookieChanges.declarations(url.host)
            fun finish() {
                if (remaining.decrementAndGet() != 0 || change == null) return
                if (!managed) {
                    AndroidCookieChanges.unsettled(change)
                    return
                }
                val verified = if (AndroidCookieChanges.current(change)) {
                    watches.filter { watch ->
                        watch.key in deleted && AndroidCookieChanges.current(change) &&
                            runCatching { AndroidCookieChanges.absent(watch, jar) }.getOrDefault(false) &&
                            AndroidCookieChanges.current(change)
                    }.mapTo(mutableSetOf()) { it.identity }
                } else {
                    emptySet()
                }
                AndroidCookieChanges.complete(change, verified, changed)
            }
            cookies.forEach { nativeStart() }
            val write = Runnable {
                cookies.forEach { cookie ->
                    try {
                        manager.setCookie(url.toString(), cookie.toString()) { accepted ->
                            if (accepted && cookie.persistent && cookie.hostOnly && cookie.domain == url.host) {
                                val key = CookieKey(cookie.name, cookie.domain, cookie.path)
                                if (cookie.expiresAt <= System.currentTimeMillis()) {
                                    deleted.add(key)
                                } else if (change != null && AndroidCookieChanges.localChanges.watches(key)) {
                                    changed.add(key)
                                }
                            }
                            try {
                                finish()
                            } finally {
                                nativeEnd()
                                done.countDown()
                            }
                        }
                    } catch (_: RuntimeException) {
                        markUnsafe()
                        try {
                            finish()
                        } finally {
                            nativeEnd()
                            done.countDown()
                        }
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

    private const val MAX_BROWSER_PROFILES = 64
}
