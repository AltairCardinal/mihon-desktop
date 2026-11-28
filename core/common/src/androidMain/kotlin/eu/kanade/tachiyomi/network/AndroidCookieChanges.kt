package eu.kanade.tachiyomi.network

import okhttp3.Cookie
import okhttp3.HttpUrl
import java.util.UUID

internal data class AndroidCookieScopeTarget(
    val global: Boolean = false,
    val hostOnly: Set<String> = emptySet(),
    val domainWide: Set<String> = emptySet(),
) {
    fun matchesHost(host: String): Boolean {
        if (global) return true
        val canonical = SourceSessionMerge.canonicalCookieDomain(host) ?: return true
        return canonical in hostOnly || domainWide.any { domainMatchesHost(canonical, it) }
    }

    fun intersects(other: AndroidCookieScopeTarget): Boolean {
        if (global || other.global) return true
        if (hostOnly.any { it in other.hostOnly }) return true
        if (hostOnly.any { host -> other.domainWide.any { domainMatchesHost(host, it) } }) return true
        if (other.hostOnly.any { host -> domainWide.any { domainMatchesHost(host, it) } }) return true
        return domainWide.any { left ->
            other.domainWide.any { right ->
                domainMatchesHost(left, right) || domainMatchesHost(right, left)
            }
        }
    }

    companion object {
        val Global = AndroidCookieScopeTarget(global = true)

        fun forHost(host: String?): AndroidCookieScopeTarget {
            if (host == null) return Global
            val canonical = SourceSessionMerge.canonicalCookieDomain(host) ?: return Global
            return AndroidCookieScopeTarget(hostOnly = setOf(canonical))
        }

        fun forCookies(urlHost: String, cookies: List<Cookie>): AndroidCookieScopeTarget {
            if (cookies.isEmpty()) return forHost(urlHost)
            val hosts = linkedSetOf<String>()
            val domains = linkedSetOf<String>()
            for (cookie in cookies) {
                val canonical = SourceSessionMerge.canonicalCookieDomain(cookie.domain) ?: return Global
                if (cookie.hostOnly) {
                    hosts.add(canonical)
                } else {
                    domains.add(canonical)
                }
                if (hosts.size + domains.size > 64) return Global
            }
            return AndroidCookieScopeTarget(hostOnly = hosts, domainWide = domains)
        }

        private fun domainMatchesHost(host: String, domain: String): Boolean =
            host == domain || host.endsWith(".$domain")
    }
}

class AndroidCookieWatch internal constructor(
    val scope: CookieScope,
    val key: CookieKey,
    val url: HttpUrl,
    internal val identity: String = UUID.randomUUID().toString(),
) {
    override fun toString() = "AndroidCookieWatch(<redacted>)"
}
class AndroidCookieCapture internal constructor(
    internal val identity: String,
    internal val operation: Long,
    internal val authority: Long,
)
class AndroidCookieMutation internal constructor(
    internal val id: Long,
    internal val host: String?,
    internal val origin: AndroidCookieChangeOrigin,
    internal val target: AndroidCookieScopeTarget = AndroidCookieScopeTarget.forHost(host),
    internal val localAuthorization: LocalCookieChanges.Authorization? = null,
)
class AndroidCookieVisit internal constructor(internal val identity: String)
enum class AndroidCookieChangeOrigin { JarWrite, WebViewReturn, HostClear, WebViewOpened, AccountChanged }
enum class AndroidCookieObservationKind { Present, Absent, Expired, ExplicitDelete }
data class AndroidCookieChangeEvent(
    val sequence: Long,
    val origin: AndroidCookieChangeOrigin,
    val operation: Long = 0,
    val explicitDelete: Boolean = false,
)
data class AndroidCookieChangeBatch(val events: List<AndroidCookieChangeEvent>, val rescanRequired: Boolean)
sealed interface AndroidCookieObservation {
    data class Observed(
        val kind: AndroidCookieObservationKind,
        val cookie: SessionCookie?,
        val limitedSource: Boolean = false,
    ) : AndroidCookieObservation {
        val account: String get() = "Unknown"
        val nativeViewOnly: Boolean get() = true
        override fun toString() = "Observed(kind=$kind)"
    }
    data object Stale : AndroidCookieObservation
    data object Busy : AndroidCookieObservation
    data object NeedsAdapter : AndroidCookieObservation
}

/** Local-operation observations only; native CookieManager remains the only Cookie value authority. */
object AndroidCookieChanges {
    val localChanges = LocalCookieChanges()

    private class Slot(val watch: AndroidCookieWatch, var operation: Long) {
        val events = ArrayDeque<AndroidCookieChangeEvent>()
        var dropped = 0L
        var expiry: Long? = null
        var deleted = false
    }
    private class PendingMutation(
        val op: AndroidCookieMutation,
        var superseded: Boolean = false,
    )
    private class VisitState(
        val hosts: MutableSet<String>,
        private val profile: AndroidCookieSessions.BrowserProfile?,
        val localAuthorization: LocalCookieChanges.Authorization,
    ) {
        fun isCurrent() = profile?.isCurrent() != false
    }
    private val lock = Any()
    private val slots = linkedMapOf<String, Slot>()
    private val pending = linkedMapOf<Long, PendingMutation>()
    private val visits = linkedMapOf<String, VisitState>()
    private val limitedHosts = mutableSetOf<String>()
    private var limitedAll = false
    private var unsupported = false
    private var operation = 0L
    private var authority = 0L
    private var sequence = 0L

    fun watch(scope: CookieScope, key: CookieKey, url: HttpUrl): AndroidCookieWatch? = synchronized(lock) {
        if (scope.id.isBlank() || scope.id.length > 256 || key.name.length > 1024 ||
            url.encodedPath.length > 2048 || scope.allowedHosts != setOf(url.host) ||
            key.canonicalDomain != url.host ||
            key.partitionKey != null ||
            SourceSessionMerge.canonicalCookieDomain(url.host) != url.host ||
            url.username.isNotEmpty() ||
            url.password.isNotEmpty() ||
            url.query != null ||
            url.fragment != null ||
            key.path.length > 2048 ||
            !key.path.startsWith('/') ||
            key.path.any {
                it <= ' ' ||
                    it >= '\u007f' ||
                    it in ";?#\\"
            } ||
            !key.name.matches(Regex("[!#$%&'*+.^_`|~0-9A-Za-z-]+"))
        ) {
            return@synchronized null
        }
        if (url.newBuilder().encodedPath(key.path).build().encodedPath != key.path) return@synchronized null
        slots.values.firstOrNull { it.watch.scope.id == scope.id }?.let {
            return@synchronized it.watch.takeIf { w ->
                w.scope == scope &&
                    w.key == key &&
                    w.url == url
            }
        }
        if (slots.size >= 64) return@synchronized null
        AndroidCookieWatch(
            scope.copy(allowedHosts = scope.allowedHosts.toSet()),
            key,
            url,
        ).also { slots[it.identity] = Slot(it, operation) }
    }

    fun close(watch: AndroidCookieWatch) {
        synchronized(lock) { slots.remove(watch.identity) }
    }
    fun begin(watch: AndroidCookieWatch): AndroidCookieCapture = synchronized(lock) {
        AndroidCookieCapture(watch.identity, slots[watch.identity]?.operation ?: -1, authority)
    }

    /**
     * Returns the current settled host operation/authority generation, or null while a local
     * mutation/WebView visit is in flight or observation has latched unsupported.
     */
    fun hostOperationGeneration(host: String): Long? = synchronized(lock) {
        if (unsupported || AndroidCookieWebViewReleases.hasPending || visits.values.any(VisitState::isCurrent)) {
            return@synchronized null
        }
        if (pending.values.any { it.op.target.matchesHost(host) }) {
            return@synchronized null
        }
        (operation shl 20) xor authority
    }

    /** A historical event is proof only while its exact operation is still the current authority. */
    fun isCurrentOperation(host: String, eventOperation: Long, generation: Long): Boolean = synchronized(lock) {
        eventOperation == operation && hostOperationGeneration(host) == generation
    }

    fun events(watch: AndroidCookieWatch, after: Long = 0): AndroidCookieChangeBatch = synchronized(lock) {
        val slot = slots[watch.identity] ?: return@synchronized AndroidCookieChangeBatch(emptyList(), true)
        AndroidCookieChangeBatch(
            slot.events.filter { it.sequence > after },
            unsupported ||
                after < 0 ||
                after > sequence ||
                after < slot.dropped,
        )
    }

    fun collect(
        watch: AndroidCookieWatch,
        attempt: AndroidCookieCapture,
        jar: AndroidCookieJar,
    ): AndroidCookieObservation {
        synchronized(lock) { check(watch, attempt)?.let { return it } }
        if (!eu.kanade.tachiyomi.util.system.WebViewUtil.storageAccessible) {
            return AndroidCookieObservation.NeedsAdapter
        }
        val native = try {
            jar.exportSession(watch.scope, setOf(watch.url))
        } catch (_: java.io.IOException) {
            return AndroidCookieObservation.Busy
        }
        val snapshot = (native as? AndroidCookieExportResult.Exported)?.snapshot
            ?: return AndroidCookieObservation.NeedsAdapter
        val named = snapshot.cookies.filter { it.name == watch.key.name }
        if (named.any { it.key != watch.key } ||
            named.size > 1
        ) {
            return AndroidCookieObservation.NeedsAdapter
        }
        val cookie = named.singleOrNull()
        if (cookie != null &&
            (
                !cookie.hostOnly ||
                    cookie.expiresAt == null ||
                    cookie.partitionKnowledge != CookiePartitionKnowledge.UNPARTITIONED ||
                    cookie.sameSite == SessionCookieSameSite.UNKNOWN
                )
        ) {
            return AndroidCookieObservation.NeedsAdapter
        }
        return synchronized(lock) {
            check(watch, attempt)?.let { return@synchronized it }
            val slot = slots.getValue(watch.identity)
            val kind = if (cookie != null) {
                slot.deleted = false
                slot.expiry = cookie.expiresAt
                if (cookie.expiresAt!! <= System.currentTimeMillis()) {
                    AndroidCookieObservationKind.Expired
                } else {
                    AndroidCookieObservationKind.Present
                }
            } else {
                when {
                    slot.deleted -> AndroidCookieObservationKind.ExplicitDelete
                    slot.expiry?.let {
                        it <= System.currentTimeMillis()
                    } == true -> AndroidCookieObservationKind.Expired
                    else -> AndroidCookieObservationKind.Absent
                }
            }
            // This is a finite native view, not authentication, original HTTP provenance or an atomic CAS.
            AndroidCookieObservation.Observed(
                kind,
                cookie,
                limitedAll ||
                    watch.url.host in limitedHosts,
            )
        }
    }

    private fun check(
        watch: AndroidCookieWatch,
        token: AndroidCookieCapture,
    ): AndroidCookieObservation? {
        val slot = slots[watch.identity] ?: return AndroidCookieObservation.Stale
        if (token.identity != watch.identity) return AndroidCookieObservation.Stale
        if (token.operation != slot.operation) return AndroidCookieObservation.Stale
        if (token.authority != authority) return AndroidCookieObservation.Stale
        if (unsupported) return AndroidCookieObservation.NeedsAdapter
        if (AndroidCookieWebViewReleases.hasPending) return AndroidCookieObservation.Busy
        if (pending.values.any { it.op.target.matchesHost(watch.url.host) } ||
            visits.values.any(VisitState::isCurrent)
        ) {
            return AndroidCookieObservation.Busy
        }
        return null
    }

    internal fun start(
        host: String?,
        origin: AndroidCookieChangeOrigin,
        limited: Boolean = false,
    ): AndroidCookieMutation = start(
        target = AndroidCookieScopeTarget.forHost(host),
        origin = origin,
        limited = limited,
        host = host,
    )

    internal fun start(
        target: AndroidCookieScopeTarget,
        origin: AndroidCookieChangeOrigin,
        limited: Boolean = false,
        host: String? = null,
    ): AndroidCookieMutation = synchronized(lock) {
        if (operation == Long.MAX_VALUE ||
            pending.size >= 64
        ) {
            unsupported = true
            pending.values.forEach { it.superseded = true }
        }
        val authorization = if (origin == AndroidCookieChangeOrigin.JarWrite) localChanges.authorization() else null
        val op = AndroidCookieMutation(++operation, host, origin, target, authorization)
        pending.values.forEach { entry ->
            if (unsupported || entry.op.target.intersects(target)) {
                entry.superseded = true
            }
        }
        if (pending.size < 64) {
            pending[op.id] = PendingMutation(op, superseded = unsupported)
        }
        if (limited) {
            if (target.global ||
                target.domainWide.isNotEmpty() ||
                limitedHosts.size + target.hostOnly.size > 64
            ) {
                limitedAll = true
            } else {
                limitedHosts.addAll(target.hostOnly)
            }
        }
        slots.values.filter { target.matchesHost(it.watch.url.host) }.forEach {
            it.operation = op.id
            it.expiry = null
            it.deleted = false
        }
        op
    }

    internal fun complete(
        op: AndroidCookieMutation,
        deleted: Set<String> = emptySet(),
        changedKeys: Set<CookieKey> = emptySet(),
    ) = synchronized(lock) {
        val entry = pending.remove(op.id) ?: return@synchronized
        slots.values.filter { op.target.matchesHost(it.watch.url.host) }.forEach { slot ->
            if (slot.operation == op.id &&
                slot.watch.identity in deleted
            ) {
                slot.deleted = true
            }
            if (sequence == Long.MAX_VALUE) unsupported = true
            slot.events.addLast(
                AndroidCookieChangeEvent(
                    ++sequence,
                    op.origin,
                    op.id,
                    slot.watch.identity in deleted,
                ),
            )
            if (slot.events.size > 64) slot.dropped = slot.events.removeFirst().sequence
        }
        if (!unsupported && !entry.superseded && op.localAuthorization != null) {
            localChanges.record(changedKeys, authorization = op.localAuthorization)
        }
    }

    /** Unknown native completion keeps local behavior but closes this profile's observation capability. */
    internal fun unsettled(op: AndroidCookieMutation) = synchronized(lock) {
        unsupported = true
        pending.values.forEach { it.superseded = true }
        complete(op)
    }

    internal fun declarations(host: String? = null): List<AndroidCookieWatch> = synchronized(lock) {
        slots.values.map { it.watch }.filter {
            host == null ||
                it.url.host == host
        }
    }

    internal fun current(op: AndroidCookieMutation): Boolean = synchronized(lock) {
        val entry = pending[op.id] ?: return@synchronized false
        !unsupported && !entry.superseded
    }

    internal fun present(watch: AndroidCookieWatch, jar: AndroidCookieJar): Boolean {
        val native = jar.exportSession(watch.scope, setOf(watch.url)) as? AndroidCookieExportResult.Exported
            ?: return false
        val named = native.snapshot.cookies.filter { it.name == watch.key.name }
        val cookie = named.singleOrNull()
            ?: return false
        return cookie.key == watch.key &&
            cookie.hostOnly &&
            cookie.expiresAt?.let { it > System.currentTimeMillis() } == true &&
            cookie.partitionKnowledge == CookiePartitionKnowledge.UNPARTITIONED
    }

    internal fun absent(watch: AndroidCookieWatch, jar: AndroidCookieJar): Boolean {
        val native = jar.exportSession(watch.scope, setOf(watch.url)) as? AndroidCookieExportResult.Exported
            ?: return false
        // Only an actual URL covering this exact declared path can verify deletion.
        if ((native.snapshot.coverage as? CookieCoverage.Urls)?.urls?.none {
                it.host == watch.key.canonicalDomain &&
                    (
                        watch.key.path == "/" ||
                            it.encodedPath == watch.key.path ||
                            it.encodedPath.startsWith(watch.key.path.trimEnd('/') + "/")
                        )
            } != false
        ) {
            return false
        }
        return native.snapshot.cookies.none { it.key == watch.key }
    }

    /** Remote apply/recovery invalidate captures without creating a local dirty/revoke feedback loop. */
    internal fun authorityBoundary() = synchronized(lock) {
        if (authority == Long.MAX_VALUE) unsupported = true else authority++
        pending.values.forEach { it.superseded = true }
        slots.values.forEach {
            it.expiry = null
            it.deleted = false
        }
    }

    fun openWebView(url: HttpUrl? = null): AndroidCookieVisit = openWebView(url, null)

    fun openWebView(
        url: HttpUrl?,
        profile: AndroidCookieSessions.BrowserProfile?,
    ): AndroidCookieVisit = synchronized(lock) {
        val visit = AndroidCookieVisit(UUID.randomUUID().toString())
        val hosts = url?.host?.let { linkedSetOf(it) } ?: linkedSetOf()
        val state = VisitState(hosts, profile, localChanges.authorization())
        if (visits.size >=
            64
        ) {
            unsupported = true
        } else {
            visits[visit.identity] = state
        }
        if (!state.isCurrent()) return@synchronized visit
        val op = start(AndroidCookieScopeTarget.Global, AndroidCookieChangeOrigin.WebViewOpened, limited = true)
        complete(op)
        visit
    }

    fun webViewNavigation(visit: AndroidCookieVisit, url: HttpUrl) = synchronized(lock) {
        val state = visits[visit.identity]?.takeIf(VisitState::isCurrent) ?: return@synchronized
        val hosts = state.hosts
        if (url.host !in hosts) {
            if (hosts.size >= 16) unsupported = true else hosts.add(url.host)
        }
        val op = start(AndroidCookieScopeTarget.Global, AndroidCookieChangeOrigin.WebViewOpened, limited = true)
        complete(op)
    }

    fun returnFromWebView(visit: AndroidCookieVisit) = synchronized(lock) {
        visits.remove(visit.identity)?.takeIf(VisitState::isCurrent)?.let {
            val op = start(AndroidCookieScopeTarget.Global, AndroidCookieChangeOrigin.WebViewReturn, limited = true)
            complete(op)
            if (!unsupported) localChanges.record(browserHosts = it.hosts, authorization = it.localAuthorization)
        }
    }

    /** Advances local operation generation for declared hosts when a plugin account preference changes. */
    fun recordHostAccountChange(hosts: Set<String>): Long = synchronized(lock) {
        val canonical = hosts.asSequence()
            .take(16)
            .mapNotNull(SourceSessionMerge::canonicalCookieDomain)
            .toSet()
        val target = if (canonical.isEmpty()) {
            AndroidCookieScopeTarget.Global
        } else {
            AndroidCookieScopeTarget(hostOnly = canonical)
        }
        val op = start(target, AndroidCookieChangeOrigin.AccountChanged, limited = false)
        complete(op)
        op.id
    }
}
