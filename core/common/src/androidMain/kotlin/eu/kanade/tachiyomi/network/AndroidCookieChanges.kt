package eu.kanade.tachiyomi.network

import okhttp3.HttpUrl
import java.util.UUID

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
)
class AndroidCookieVisit internal constructor(internal val identity: String)
enum class AndroidCookieChangeOrigin { JarWrite, WebViewReturn, HostClear, WebViewOpened }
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
    private class Slot(val watch: AndroidCookieWatch, var operation: Long) {
        val events = ArrayDeque<AndroidCookieChangeEvent>()
        var dropped = 0L
        var expiry: Long? = null
        var deleted = false
    }
    private val lock = Any()
    private val slots = linkedMapOf<String, Slot>()
    private val pending = linkedMapOf<Long, AndroidCookieMutation>()
    private val visits = linkedMapOf<String, MutableSet<String>>()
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
        if (pending.values.any {
                it.host == null ||
                    it.host == watch.url.host
            } ||
            visits.isNotEmpty()
        ) {
            return AndroidCookieObservation.Busy
        }
        return null
    }

    internal fun start(
        host: String?,
        origin: AndroidCookieChangeOrigin,
        limited: Boolean = false,
    ): AndroidCookieMutation = synchronized(lock) {
        if (operation == Long.MAX_VALUE ||
            pending.size >= 64
        ) {
            unsupported = true
        }
        val op = AndroidCookieMutation(++operation, host, origin)
        if (pending.size < 64) pending[op.id] = op
        if (limited) {
            if (host == null ||
                limitedHosts.size >= 64
            ) {
                limitedAll = true
            } else {
                limitedHosts.add(host)
            }
        }
        slots.values.filter {
            host == null ||
                it.watch.url.host == host
        }.forEach {
            it.operation = op.id
            it.expiry = null
            it.deleted = false
        }
        op
    }

    internal fun complete(op: AndroidCookieMutation, deleted: Set<String> = emptySet()) = synchronized(lock) {
        if (pending.remove(op.id) == null) return@synchronized
        slots.values.filter {
            op.host == null ||
                it.watch.url.host == op.host
        }.forEach { slot ->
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
    }

    /** Unknown native completion keeps local behavior but closes this profile's observation capability. */
    internal fun unsettled(op: AndroidCookieMutation) = synchronized(lock) {
        unsupported = true
        complete(op)
    }

    internal fun declarations(host: String? = null): List<AndroidCookieWatch> = synchronized(lock) {
        slots.values.map { it.watch }.filter {
            host == null ||
                it.url.host == host
        }
    }

    internal fun current(op: AndroidCookieMutation): Boolean = synchronized(lock) {
        operation == op.id &&
            op.id in pending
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
        slots.values.forEach {
            it.expiry = null
            it.deleted = false
        }
    }

    fun openWebView(url: HttpUrl? = null): AndroidCookieVisit = synchronized(lock) {
        val visit = AndroidCookieVisit(UUID.randomUUID().toString())
        if (visits.size >=
            64
        ) {
            unsupported = true
        } else {
            visits[visit.identity] = url?.let { linkedSetOf(it.host) } ?: linkedSetOf()
        }
        val op = start(null, AndroidCookieChangeOrigin.WebViewOpened, limited = true)
        complete(op)
        visit
    }

    fun webViewNavigation(visit: AndroidCookieVisit, url: HttpUrl) = synchronized(lock) {
        val hosts = visits[visit.identity] ?: return@synchronized
        if (hosts.size >= 16) unsupported = true else hosts.add(url.host)
        val op = start(null, AndroidCookieChangeOrigin.WebViewOpened, limited = true)
        complete(op)
    }

    fun returnFromWebView(visit: AndroidCookieVisit) = synchronized(lock) {
        visits.remove(visit.identity)?.let {
            val op = start(null, AndroidCookieChangeOrigin.WebViewReturn, limited = true)
            complete(op)
        }
    }
}
