package mihon.desktop.platform.browser

import com.sun.jna.Platform
import eu.kanade.tachiyomi.network.CookieCoverage
import eu.kanade.tachiyomi.network.CookiePartitionKnowledge.UNPARTITIONED
import eu.kanade.tachiyomi.network.CookieProjectionPort
import eu.kanade.tachiyomi.network.CookieProjectionResult
import eu.kanade.tachiyomi.network.CookieSnapshot
import eu.kanade.tachiyomi.network.SessionCookie
import eu.kanade.tachiyomi.network.SessionCookieSameSite
import eu.kanade.tachiyomi.network.SourceSessionMerge
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import mihon.desktop.network.DesktopCookieProjectionPort
import mihon.desktop.network.SourceBrowserNetworkContext
import mihon.desktop.network.SourceBrowserOpenFailure
import mihon.desktop.network.SourceBrowserRoute
import mihon.desktop.network.webkitCookieProjectionId
import mihon.desktop.platform.browser.DesktopSourceBrowserHost.OpenResult
import okhttp3.Cookie
import okhttp3.HttpUrl
import java.awt.Canvas
import java.awt.Rectangle
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import javax.swing.SwingUtilities

internal fun interface MacBrowserAdmission {
    fun allowed(): Boolean
}

internal object MacSourceBrowserBridge {
    external fun initialize(jawtPath: String): Boolean
    external fun create(userAgent: String, proxyHost: String, proxyPort: Int): Long
    external fun createCookieProjection(): Long
    external fun attach(
        handle: Long,
        canvas: Canvas,
        x: Int,
        y: Int,
        width: Int,
        height: Int,
        showing: Boolean,
    ): Boolean
    external fun navigate(handle: Long, target: String, permission: MacBrowserAdmission): Boolean
    external fun goBack(handle: Long, permission: MacBrowserAdmission): Int
    external fun status(handle: Long): IntArray
    external fun focus(handle: Long, permission: MacBrowserAdmission)
    external fun readCookies(handle: Long): String?
    external fun mutateCookie(
        handle: Long,
        payload: String,
        deleting: Boolean,
        permission: MacBrowserAdmission,
    ): Boolean
    external fun close(handle: Long): Boolean
}

internal class MacSourceBrowserPlatformHost private constructor(
    private var handle: Long,
    private val projectionId: String,
) : DesktopSourceBrowserHost {
    private val gate = Mutex()
    private val focusGeneration = AtomicLong()
    private val focusLease = AtomicLong()

    override suspend fun attachTo(canvas: Canvas): DesktopSourceBrowserHost.FocusAttachment = gate.withLock {
        val owned = requireHandle()
        val (bounds, showing) = browserEdt {
            check(canvas.isDisplayable)
            val window = checkNotNull(SwingUtilities.getWindowAncestor(canvas))
            val point = SwingUtilities.convertPoint(canvas, 0, 0, window)
            val insets = window.insets
            Rectangle(point.x - insets.left, point.y - insets.top, canvas.width, canvas.height) to canvas.isShowing
        }
        // AppKit may synchronously query AWT accessibility while attaching the view.
        // The EDT must be free to service that query before the native call returns.
        val attached = withContext(Dispatchers.IO) {
            MacSourceBrowserBridge.attach(owned, canvas, bounds.x, bounds.y, bounds.width, bounds.height, showing)
        }
        check(attached) { "Cannot attach the WebKit view to the current Canvas" }
        object : DesktopSourceBrowserHost.FocusAttachment {
            override fun grant(): Long = focusGeneration.incrementAndGet().also(focusLease::set)

            override fun revoke() {
                focusLease.set(0)
            }

            override suspend fun request(token: Long, reason: DesktopSourceBrowserHost.FocusReason) {
                withHost { MacSourceBrowserBridge.focus(it) { focusLease.get() == token } }
            }
        }
    }

    override suspend fun navigate(url: HttpUrl, isCurrent: () -> Boolean) = withHost { owned ->
        val work = currentCoroutineContext()
        check(MacSourceBrowserBridge.navigate(owned, url.toString()) { work.isActive && isCurrent() }) {
            "WebKit navigation unavailable"
        }
    }

    override suspend fun goBackStep(isCurrent: () -> Boolean): DesktopSourceBrowserHost.HistoryStep =
        withHost { owned ->
            val before = MacSourceBrowserBridge.status(owned)[0]
            val work = currentCoroutineContext()
            val result = MacSourceBrowserBridge.goBack(owned) { work.isActive && isCurrent() }
            check(result >= 0) { "WebKit history unavailable" }
            DesktopSourceBrowserHost.HistoryStep(result == 1, before.toLong(), before)
        }

    override suspend fun state(): DesktopSourceBrowserHost.State = withHost { owned ->
        val native = MacSourceBrowserBridge.status(owned)
        DesktopSourceBrowserHost.State(
            navigations = native[0],
            policyFailed = native[2] != 0,
            returnRequested = false,
            backRequestedSerial = native.getOrElse(3) { 0 }.toUInt().toLong(),
            historyChangedSerial = native[0].toLong(),
            focusExitSerial = 0,
            focusExitDirection = 0,
            navigationFailed = native[1] != 0,
        )
    }

    override suspend fun requestPolicyFailed(): Boolean = state().policyFailed

    override suspend fun captureForReturn(base: CookieSnapshot): CookieSnapshot? = withHost { owned ->
        if (SourceSessionMerge.validate(base) != null) return@withHost null
        val native = readCookies(owned)?.filter { it.inScope(base.scope.allowedHosts) } ?: return@withHost null
        val reference = base.cookies.associateBy { it.key }
        val captured = native.map { cookie ->
            val material = cookie.sessionCookie() ?: return@withHost null
            val unchangedSeed = reference[material.key]?.takeIf { it.atWebKitExpiryPrecision() == material }
            // A Secure cookie can have been partitioned even if WKHTTPCookieStore omits that information.
            // Require a complete match to the actual native representation of the known unpartitioned seed.
            if (material.secure && unchangedSeed == null) return@withHost null
            unchangedSeed ?: material
        }
        val result = base.copy(
            capturedAtMillis = System.currentTimeMillis(),
            cookies = captured,
            coverage = CookieCoverage.FullDomains(
                base.scope.allowedHosts + base.cookies.map { it.canonicalDomain } + captured.map { it.canonicalDomain },
            ),
        )
        result.takeIf { SourceSessionMerge.validate(it) == null }
    }

    override fun projectionPort(): DesktopCookieProjectionPort = Projection()

    suspend fun isEmptyCookieProjection(): Boolean = withHost { readCookies(it)?.isEmpty() == true }

    private inner class Projection(private val current: () -> Boolean = { true }) : DesktopCookieProjectionPort {
        override val id: String = projectionId

        override fun withLease(isCurrent: () -> Boolean): CookieProjectionPort = Projection(isCurrent)

        override suspend fun replaceScope(operationId: String, target: CookieSnapshot): CookieProjectionResult {
            if (SourceSessionMerge.validate(target) != null) return CookieProjectionResult.Unrepresentable
            val nativeTarget = target.cookies.map { it.atWebKitExpiryPrecision() }
            val payloads = nativeTarget.map { it.writePayload() ?: return CookieProjectionResult.Unrepresentable }
            return try {
                withHost { owned ->
                    val work = currentCoroutineContext()
                    val lease = MacBrowserAdmission { work.isActive && current() }
                    val hosts = target.scope.allowedHosts
                    val currentCookies = checkNotNull(readCookies(owned)).filter { it.inScope(hosts) }
                    for (cookie in currentCookies) {
                        check(MacSourceBrowserBridge.mutateCookie(owned, cookie.deletePayload(), true, lease))
                    }
                    for (payload in payloads) {
                        check(MacSourceBrowserBridge.mutateCookie(owned, payload, false, lease))
                    }
                    val confirmed = checkNotNull(readCookies(owned))
                        .filter { it.inScope(hosts) }
                        .map { checkNotNull(it.sessionCookie()) }
                    check(confirmed.size == nativeTarget.size && confirmed.toSet() == nativeTarget.toSet())
                    check(lease.allowed())
                    CookieProjectionResult.Applied
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                CookieProjectionResult.RetryableFailure
            }
        }
    }

    override suspend fun close() = withContext(NonCancellable + Dispatchers.IO) {
        gate.withLock {
            focusLease.set(0)
            if (handle != 0L) {
                check(MacSourceBrowserBridge.close(handle)) { "WebKit shutdown pending" }
                handle = 0
            }
        }
    }

    private fun requireHandle(): Long = handle.also { check(it != 0L) { "WebKit view is closed" } }

    private suspend fun <T> withHost(block: suspend (Long) -> T): T = withContext(Dispatchers.IO) {
        gate.withLock { block(requireHandle()) }
    }

    @Serializable
    private data class NativeCookie(
        val name: String,
        val value: String,
        val domain: String,
        val path: String,
        val expiresAt: Long?,
        val secure: Boolean,
        val httpOnly: Boolean,
        val sameSite: String?,
    ) {
        private val hostOnly get() = !domain.startsWith('.')

        fun inScope(hosts: Set<String>): Boolean {
            val canonical = SourceSessionMerge.canonicalCookieDomain(domain) ?: return false
            return hosts.any { it == canonical || (!hostOnly && it.endsWith(".$canonical")) }
        }

        fun sessionCookie(): SessionCookie? {
            val sameSite = when (sameSite?.lowercase()) {
                "lax" -> SessionCookieSameSite.LAX
                "strict" -> SessionCookieSameSite.STRICT
                else -> return null
            }
            val canonical = SourceSessionMerge.canonicalCookieDomain(domain) ?: return null
            return SessionCookie(
                name,
                value,
                canonical,
                hostOnly,
                path,
                expiresAt,
                secure,
                httpOnly,
                sameSite,
                partitionKnowledge = UNPARTITIONED,
            )
        }

        fun deletePayload(): String = buildJsonObject {
            put("name", name)
            put("domain", domain)
            put("path", path)
        }.toString()

        override fun toString(): String = "WebKitCookie(<redacted>)"
    }

    companion object {
        private val loaded by lazy {
            try {
                val resources = System.getProperty("compose.application.resources.dir") ?: return@lazy false
                val file = File(resources, "libmihon-source-browser.dylib")
                if (!file.isFile) return@lazy false
                System.load(file.canonicalPath)
                val jawt = File(System.getProperty("java.home"), "lib/libjawt.dylib")
                MacSourceBrowserBridge.initialize(jawt.canonicalPath)
            } catch (_: Exception) {
                false
            } catch (_: LinkageError) {
                false
            }
        }

        fun factory(configDirectory: File, context: SourceBrowserNetworkContext) = DesktopSourceBrowserHost.Factory {
            val route = context.route
            val major = System.getProperty("os.version").substringBefore('.').toIntOrNull()
            if (!Platform.isMac() || major == null || major < 14) {
                return@Factory OpenResult.Unavailable(SourceBrowserOpenFailure.RuntimeMissing)
            }
            if (context.headers.size != 0 || route !is SourceBrowserRoute.HttpProxy || !context.isCurrent()) {
                return@Factory OpenResult.Unavailable(SourceBrowserOpenFailure.NetworkContextUnsupported)
            }
            if (!loaded) return@Factory OpenResult.Unavailable(SourceBrowserOpenFailure.RuntimeMissing)
            val projection = webkitCookieProjectionId(configDirectory)
            // A returned native handle is always assigned to the session, even if open was cancelled while queued.
            val handle = MacSourceBrowserBridge.create(context.userAgent, route.host, route.port)
            when {
                handle == -1L -> OpenResult.Unavailable(SourceBrowserOpenFailure.NetworkContextUnsupported)
                handle == 0L -> OpenResult.Unavailable(SourceBrowserOpenFailure.Unavailable)
                else -> OpenResult.Opened(MacSourceBrowserPlatformHost(handle, projection))
            }
        }

        fun openCookieProjection(configDirectory: File): MacSourceBrowserPlatformHost? {
            if (!loaded) return null
            val projection = webkitCookieProjectionId(configDirectory)
            val handle = MacSourceBrowserBridge.createCookieProjection()
            return if (handle == 0L) null else MacSourceBrowserPlatformHost(handle, projection)
        }

        private fun readCookies(handle: Long): List<NativeCookie>? =
            MacSourceBrowserBridge.readCookies(handle)?.let { Json.decodeFromString(it) }

        // NSHTTPCookie and WKHTTPCookieStore store persistent expiry at whole-second precision.
        private fun SessionCookie.atWebKitExpiryPrecision(): SessionCookie =
            expiresAt?.let { copy(expiresAt = it - it % 1000) } ?: this

        private fun SessionCookie.writePayload(): String? {
            if (partitionKnowledge != UNPARTITIONED || partitionKey != null) return null
            val sameSite = when (sameSite) {
                SessionCookieSameSite.LAX -> "Lax"
                SessionCookieSameSite.STRICT -> "Strict"
                else -> return null
            }
            val cookie = Cookie.Builder().name(name).value(value).path(path)
                .apply {
                    if (hostOnly) hostOnlyDomain(canonicalDomain) else domain(canonicalDomain)
                    expiresAt?.let(::expiresAt)
                    if (secure) secure()
                    if (httpOnly) httpOnly()
                }.build()
            val url = HttpUrl.Builder().scheme(if (secure) "https" else "http").host(canonicalDomain).build()
            return buildJsonObject {
                put("name", name)
                put("domain", if (hostOnly) canonicalDomain else ".$canonicalDomain")
                put("path", path)
                put("url", url.toString())
                put("header", "$cookie; SameSite=$sameSite")
            }.toString()
        }
    }
}
