package mihon.desktop.network

import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.NativeLibrary
import com.sun.jna.Pointer
import com.sun.jna.WString
import eu.kanade.tachiyomi.network.CookieCoverage
import eu.kanade.tachiyomi.network.CookiePartitionKnowledge
import eu.kanade.tachiyomi.network.CookieScope
import eu.kanade.tachiyomi.network.CookieSnapshot
import eu.kanade.tachiyomi.network.SessionCookie
import eu.kanade.tachiyomi.network.SessionCookieSameSite
import eu.kanade.tachiyomi.network.SourceSessionMerge
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import mihon.desktop.platform.DesktopPlatformPaths
import mihon.desktop.platform.WindowsProxyHostPattern
import okhttp3.HttpUrl
import java.io.File
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.UUID
import kotlin.coroutines.CoroutineContext
import kotlin.math.abs

internal sealed interface BrowserAccessTokenCapture {
    data object Absent : BrowserAccessTokenCapture
    data object Unavailable : BrowserAccessTokenCapture

    class Present(
        val value: String,
        internal val document: CreativeComicDocument,
    ) : BrowserAccessTokenCapture {
        override fun toString() = "BrowserAccessTokenCapture.Present(<redacted>)"
    }
}

internal class CreativeComicDocument(
    val owner: WindowsSourceBrowserHost,
    val origin: String,
    val frameId: String,
    val epoch: Long,
) {
    override fun toString() = "CreativeComicDocument(<opaque>)"
}

/** Native platform port only. It does not interpret snapshots as complete source sessions or commit them. */
class WindowsSourceBrowserHost private constructor(
    private val api: SourceBrowserNativeApi,
    @Volatile private var handle: Long,
    val profileDirectory: File,
    val runtimeVersion: String,
    private val supportsCreativeComicStorage: Boolean,
    private val creativeComicClearOwner: Boolean = false,
) : DesktopSourceBrowserCookies {
    private var creativeComicClearPrepared = false

    /** Only the dedicated hidden owner can delete this fixed group; false leaves its caller's gate pending. */
    internal suspend fun clearCreativeComicAccountStorage(
        isCurrent: () -> Boolean,
    ): Boolean = withContext(Dispatchers.IO) {
        val context = currentCoroutineContext()
        synchronized(this@WindowsSourceBrowserHost) {
            fun current() = handle != 0L && runCatching(isCurrent).getOrDefault(false)
            context.ensureActive()
            if (!creativeComicClearOwner || !current()) return@synchronized false
            try {
                if (!creativeComicClearPrepared) {
                    require(Json.parseToJsonElement(call(11)).jsonObject.isEmpty())
                    creativeComicClearPrepared = true
                }
                val deadline = System.nanoTime() + 10_000_000_000L
                while (true) {
                    if (!current()) return@synchronized false
                    if (runCatching { call(9, outputCapacity = MAX_STORAGE_REPLY_BYTES) }.isSuccess) break
                    if (System.nanoTime() >= deadline) return@synchronized false
                    Thread.sleep(20)
                }
                if (!current()) return@synchronized false
                val result = Json.parseToJsonElement(call(12, outputCapacity = 1024)).jsonObject
                context.ensureActive()
                result.size == 1 && result["cleared"] == JsonPrimitive(true) && current()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                false
            }
        }
    }

    override fun projectionPort(): DesktopCookieProjectionPort = WindowsCookieProjectionPort(this)

    override suspend fun captureForReturn(base: CookieSnapshot): CookieSnapshot? =
        (captureCookies(base) as? CookieCaptureResult.Complete)?.snapshot

    override suspend fun requestPolicyFailed(): Boolean = state().policyFailed

    internal suspend fun revalidateCreativeComicAccessToken(
        capture: BrowserAccessTokenCapture.Present,
        isCurrent: () -> Boolean,
    ): Boolean = withContext(Dispatchers.IO) {
        val context = currentCoroutineContext()
        synchronized(this@WindowsSourceBrowserHost) {
            context.ensureActive()
            val proof = capture.document
            fun current() = handle != 0L && runCatching(isCurrent).getOrDefault(false)
            if (proof.owner !== this@WindowsSourceBrowserHost || !current()) return@synchronized false
            val value = try {
                readCreativeComicDocument(proof)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                return@synchronized false
            }
            context.ensureActive()
            value == capture.value && current()
        }
    }

    /** Reads only the declared key from the currently committed top-level document. */
    internal suspend fun readCreativeComicAccessToken(
        expectedOrigin: HttpUrl,
        isCurrent: () -> Boolean,
    ): BrowserAccessTokenCapture = withContext(Dispatchers.IO) {
        val context = currentCoroutineContext()
        synchronized(this@WindowsSourceBrowserHost) {
            context.ensureActive()
            val current = { handle != 0L && runCatching(isCurrent).getOrDefault(false) }
            if (!supportsCreativeComicStorage || !current() ||
                expectedOrigin.username.isNotEmpty() || expectedOrigin.password.isNotEmpty() ||
                expectedOrigin.encodedPath != "/" || expectedOrigin.query != null || expectedOrigin.fragment != null
            ) {
                return@synchronized BrowserAccessTokenCapture.Unavailable
            }
            val result = try {
                val origin = expectedOrigin.toString().removeSuffix("/")
                val document = call(9, outputCapacity = MAX_STORAGE_REPLY_BYTES)
                val separator = document.indexOf('\n')
                val epoch = document.substring(0, separator).toLong().also { require(it > 0) }
                val frame = Json.parseToJsonElement(document.substring(separator + 1)).jsonObject
                    .getValue("frameTree").jsonObject.getValue("frame").jsonObject
                if (frame.getValue("securityOrigin").jsonPrimitive.content != origin || !current()) {
                    return@synchronized BrowserAccessTokenCapture.Unavailable
                }
                val frameId = frame.getValue("id").jsonPrimitive.content
                require(STORAGE_FRAME_ID.matches(frameId))
                val proof = CreativeComicDocument(this@WindowsSourceBrowserHost, origin, frameId, epoch)
                val value = readCreativeComicDocument(proof)
                if (value == null) {
                    BrowserAccessTokenCapture.Absent
                } else {
                    BrowserAccessTokenCapture.Present(value, proof)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                BrowserAccessTokenCapture.Unavailable
            }
            context.ensureActive()
            if (current()) result else BrowserAccessTokenCapture.Unavailable
        }
    }

    private fun readCreativeComicDocument(proof: CreativeComicDocument): String? {
        val response = Json.parseToJsonElement(
            call(10, "${proof.origin}\n${proof.frameId}\n${proof.epoch}", MAX_STORAGE_REPLY_BYTES),
        ).jsonObject
        require("exceptionDetails" !in response)
        val remoteObject = response.getValue("result").jsonObject
        val type = remoteObject.getValue("type").jsonPrimitive.content
        val value = remoteObject.getValue("value")
        if (value == JsonNull && type == "object" && remoteObject["subtype"] == JsonPrimitive("null")) return null
        require(value is JsonPrimitive && value.isString && type == "string")
        return value.content.also {
            require(
                it.length in 1..MAX_ACCESS_TOKEN_BYTES &&
                    it.encodeToByteArray().size <= MAX_ACCESS_TOKEN_BYTES && it.none(Char::isISOControl),
            )
        }
    }

    enum class FocusReason(val nativeValue: Int) { PROGRAMMATIC(0), NEXT(1), PREVIOUS(2) }

    /** Synchronizes a caller-owned in-process AWT peer; the caller must close this host before disposing it. */
    suspend fun attachTo(parent: Pointer) = withContext(Dispatchers.IO) {
        val context = currentCoroutineContext()
        synchronized(this@WindowsSourceBrowserHost) {
            context.ensureActive()
            require(Pointer.nativeValue(parent) != 0L) { "Invalid browser parent" }
            check(handle != 0L) { "Browser is closed" }
            check(api.sb_attach(handle, parent) == 0) { "Browser attachment failed" }
        }
    }

    /** Never activates a window: the caller must first focus its visible foreground AWT peer. */
    suspend fun requestFocus(reason: FocusReason = FocusReason.PROGRAMMATIC): Boolean = withContext(Dispatchers.IO) {
        val context = currentCoroutineContext()
        synchronized(this@WindowsSourceBrowserHost) {
            context.ensureActive()
            check(handle != 0L) { "Browser is closed" }
            val result = api.sb_focus(handle, reason.nativeValue)
            check(result >= 0) { "Browser focus request failed" }
            result == 1
        }
    }

    /** Short native-only update: safe for EDT, never takes the host's blocking operation monitor. */
    fun grantFocusIntent(parent: Pointer): Long {
        val current = handle
        return if (current == 0L) 0L else api.sb_focus_intent(current, parent, 1)
    }

    /** Invalidates queued handoffs before the EDT callback returns, without waiting for the STA. */
    fun revokeFocusIntent(parent: Pointer) {
        val current = handle
        if (current != 0L) api.sb_focus_intent(current, parent, 0)
    }

    suspend fun requestFocusIntent(
        parent: Pointer,
        token: Long,
        reason: FocusReason = FocusReason.PROGRAMMATIC,
    ): Boolean = withContext(Dispatchers.IO) {
        val context = currentCoroutineContext()
        synchronized(this@WindowsSourceBrowserHost) {
            context.ensureActive()
            check(handle != 0L) { "Browser is closed" }
            val result = api.sb_focus_with_intent(handle, parent, token, reason.nativeValue)
            check(result >= 0) { "Browser focus request failed" }
            result == 1
        }
    }
    data class State(
        val ready: Boolean,
        val error: Int,
        val navigations: Int,
        val returnRequested: Boolean,
        val browserPid: Long,
        val focusExitSerial: Long,
        val focusExitDirection: Int,
        val policyFailed: Boolean = false,
        val backRequestedSerial: Long = 0,
        val historyChangedSerial: Long = 0,
        val navigationFailed: Boolean = false,
        val navigationHttpStatus: Int = 0,
        val documentReady: Boolean = false,
    )

    private var cookieProtocolSupported: Boolean? = null

    class CookieAttributesUnavailableException internal constructor() :
        IllegalStateException("Browser Cookie attributes unavailable")

    enum class CookiePartitionState { Unknown, Unpartitioned, Partitioned, Opaque }

    sealed interface CookieCaptureResult {
        data class Complete(val snapshot: CookieSnapshot) : CookieCaptureResult
        data object NeedsAdapter : CookieCaptureResult
    }

    class Cookie(
        val name: String,
        val value: String,
        val domain: String,
        val path: String,
        val expiresAt: Long?,
        val secure: Boolean,
        val httpOnly: Boolean,
        val sameSite: Int,
        val partitionState: CookiePartitionState = CookiePartitionState.Unknown,
        val partitionKey: String? = null,
    ) {
        val hostOnly: Boolean get() = !domain.startsWith('.')
        override fun toString(): String = "NativeBrowserCookie(value=<redacted>)"
    }

    /** All seed writes finish before this navigation; other host operations cannot interleave with the batch. */
    suspend fun navigate(
        url: HttpUrl,
        initialCookies: List<Cookie> = emptyList(),
        isCurrent: () -> Boolean = { true },
    ) = withContext(Dispatchers.IO) {
        val cookies = initialCookies.toList()
        require(cookies.size <= 4096) { "Cookie count exceeds native limit" }
        cookies.forEach { cookie ->
            require(cookie.partitionState == CookiePartitionState.Unpartitioned && cookie.partitionKey == null) {
                "Unsupported browser Cookie partition knowledge"
            }
            require(
                cookie.name.isNotEmpty() && cookie.name.length <= 1024 &&
                    cookie.name.all {
                        it.code in 33..126 && it !in "()<>@,;:/[]?={}" && it.code != 34 && it.code != 92
                    },
            ) { "Invalid cookie name" }
            require(
                cookie.value.length <= 16_384 && cookie.value.none {
                    it.code < 32 || it.code == 127
                },
            ) { "Invalid cookie value" }
            require(
                cookie.domain.length in 1..255 && cookie.domain.none {
                    it.code <= 32 || it.code == 127
                },
            ) { "Invalid cookie domain" }
            require(
                cookie.path.startsWith('/') && cookie.path.length <= 4096 &&
                    cookie.path.none { it.code < 32 || it.code == 127 },
            ) { "Invalid cookie path" }
            require(cookie.expiresAt == null || cookie.expiresAt >= 0) { "Invalid cookie expiry" }
            require(cookie.sameSite in -1..2) { "Invalid SameSite" }
            // Validate all HTTP-consumable fields before the batch's first native mutation.
            okhttp3.Cookie.Builder().name(cookie.name).value(cookie.value)
                .domain(cookie.domain.trimStart('.')).path(cookie.path).build()
        }
        require(
            cookies.map { Triple(it.name, it.domain.trimStart('.').lowercase(), it.path) }.distinct().size ==
                cookies.size,
        ) { "Duplicate cookie key" }
        seedAndNavigate(url, cookies, currentCoroutineContext(), isCurrent)
    }

    @Synchronized
    private fun seedAndNavigate(
        url: HttpUrl,
        cookies: List<Cookie>,
        context: CoroutineContext,
        isCurrent: () -> Boolean,
    ) {
        context.ensureActive()
        check(handle != 0L) { "Browser is closed" }
        writeAndConfirmCookies(cookies, context)
        context.ensureActive()
        // This callback stays on JVM IO under the host monitor, never on the native STA/EDT.
        check(runCatching(isCurrent).getOrDefault(false)) { "Browser navigation policy changed" }
        call(1, url.toString())
    }

    private fun writeAndConfirmCookies(cookies: List<Cookie>, context: CoroutineContext) {
        if (cookies.isNotEmpty()) {
            context.ensureActive()
            if (!ensureCookieCapabilities()) throw CookieAttributesUnavailableException()
            mutateCookies(
                6,
                buildJsonObject {
                    put("cookies", buildJsonArray { cookies.forEach { add(cookieParameters(it)) } })
                },
            )
        }
        if (cookies.isNotEmpty()) {
            context.ensureActive()
            val snapshot = readCookies()
            val now = System.currentTimeMillis()
            cookies.forEach { expected ->
                val actual = snapshot.singleOrNull {
                    it.name == expected.name &&
                        it.domain.trimStart('.').equals(expected.domain.trimStart('.'), ignoreCase = true) &&
                        it.path == expected.path && it.partitionState == CookiePartitionState.Unpartitioned
                }
                val confirmed = if (expected.expiresAt != null && expected.expiresAt <= now) {
                    actual == null
                } else {
                    actual != null && actual.value == expected.value && actual.hostOnly == expected.hostOnly &&
                        actual.secure == expected.secure && actual.httpOnly == expected.httpOnly &&
                        actual.sameSite == expected.sameSite &&
                        (
                            (actual.expiresAt == null && expected.expiresAt == null) ||
                                (
                                    actual.expiresAt != null && expected.expiresAt != null &&
                                        abs(actual.expiresAt - expected.expiresAt) < 1000
                                    )
                            )
                }
                check(confirmed) { "Browser did not confirm cookie write; navigation was not started" }
            }
        }
    }

    suspend fun state(): State = withContext(Dispatchers.IO) {
        val value = Json.parseToJsonElement(call(3)).jsonObject
        State(
            value.getValue("ready").jsonPrimitive.boolean,
            value.getValue("error").jsonPrimitive.int,
            value.getValue("navigations").jsonPrimitive.int,
            value.getValue("returnRequested").jsonPrimitive.boolean,
            value.getValue("browserPid").jsonPrimitive.long,
            value.getValue("focusExitSerial").jsonPrimitive.long,
            value.getValue("focusExitDirection").jsonPrimitive.int,
            value["policyFailed"]?.jsonPrimitive?.boolean ?: false,
            value["backRequestedSerial"]?.jsonPrimitive?.long ?: 0,
            value.getValue("historyChangedSerial").jsonPrimitive.long,
            value["navigationFailed"]?.jsonPrimitive?.boolean ?: false,
            value["navigationHttpStatus"]?.jsonPrimitive?.int ?: 0,
            value["documentReady"]?.jsonPrimitive?.boolean ?: false,
        )
    }

    /** Query and GoBack execute in one STA action; false leaves the return/import decision to the Session. */
    suspend fun goBack(isCurrent: () -> Boolean = { true }): Boolean = goBackStep(isCurrent).wentBack

    internal data class HistoryStep(val wentBack: Boolean, val historySerial: Long, val navigations: Int)

    internal suspend fun goBackStep(isCurrent: () -> Boolean): HistoryStep = withContext(Dispatchers.IO) {
        val context = currentCoroutineContext()
        synchronized(this@WindowsSourceBrowserHost) {
            context.ensureActive()
            check(handle != 0L) { "Browser is closed" }
            check(runCatching(isCurrent).getOrDefault(false)) { "Browser navigation policy changed" }
            val result = Json.parseToJsonElement(call(8)).jsonObject
            HistoryStep(
                result.getValue("wentBack").jsonPrimitive.boolean,
                result.getValue("historySerial").jsonPrimitive.long,
                result.getValue("navigations").jsonPrimitive.int,
            )
        }
    }

    /** Reports presence only. Cookie values never leave WebView2 for this check. */
    internal suspend fun hasVerificationCookies(origin: HttpUrl, names: Set<String>): Boolean =
        withContext(Dispatchers.IO) {
            if (names.isEmpty() || names.size > 32 || names.any { name ->
                    name.isBlank() || name.length > 1024 || name.any { it <= ' ' || it > '~' }
                }
            ) {
                return@withContext false
            }
            call(13, names.joinToString("\n", prefix = "$origin\n"), outputCapacity = 16) == "true"
        }

    /** Enumerates this isolated profile, including HttpOnly and cookies outside the current URL's path. */
    suspend fun cookies(): List<Cookie> = withContext(Dispatchers.IO) { readCookies() }

    /** Returns full scope coverage only when native attribute knowledge is complete. */
    suspend fun captureCookies(base: CookieSnapshot): CookieCaptureResult = withContext(Dispatchers.IO) {
        val frozen = base.copy(
            scope = base.scope.copy(allowedHosts = base.scope.allowedHosts.toSet()),
            cookies = base.cookies.toList(),
        )
        val context = currentCoroutineContext()
        synchronized(this@WindowsSourceBrowserHost) {
            context.ensureActive()
            try {
                require(SourceSessionMerge.validate(frozen) == null)
                val hosts = frozen.scope.allowedHosts.map {
                    checkNotNull(SourceSessionMerge.canonicalCookieDomain(it))
                }.toSet()
                val observed = readCookies().filter { it.inScope(hosts) }
                if (observed.any { it.partitionState != CookiePartitionState.Unpartitioned }) {
                    return@synchronized CookieCaptureResult.NeedsAdapter
                }
                val captured = frozen.copy(
                    capturedAtMillis = System.currentTimeMillis(),
                    cookies = observed.map { it.sessionCookie() },
                    coverage = CookieCoverage.FullDomains(
                        hosts + frozen.cookies.map { it.canonicalDomain } + observed.map { it.domain.trimStart('.') },
                    ),
                )
                if (SourceSessionMerge.validate(captured) == null) {
                    CookieCaptureResult.Complete(captured)
                } else {
                    CookieCaptureResult.NeedsAdapter
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                CookieCaptureResult.NeedsAdapter
            }
        }
    }

    /** Replaces only this local Cookie scope; the caller owns the durable apply barrier. */
    suspend fun replaceCookies(
        scope: CookieScope,
        cookies: List<Cookie>,
        isCurrent: () -> Boolean = { true },
    ) = withContext(Dispatchers.IO) {
        val frozenScope = scope.copy(allowedHosts = scope.allowedHosts.toSet())
        val desired = cookies.toList()
        val target = CookieSnapshot(
            frozenScope,
            0,
            "native-projection",
            System.currentTimeMillis(),
            desired.map { cookie ->
                SessionCookie(
                    cookie.name, cookie.value, cookie.domain, cookie.hostOnly, cookie.path, cookie.expiresAt,
                    cookie.secure, cookie.httpOnly,
                    when (cookie.sameSite) {
                        -1 -> SessionCookieSameSite.UNSPECIFIED
                        0 -> SessionCookieSameSite.NONE
                        1 -> SessionCookieSameSite.LAX
                        2 -> SessionCookieSameSite.STRICT
                        else -> throw IllegalArgumentException("Unsupported browser Cookie attributes")
                    },
                    partitionKnowledge = CookiePartitionKnowledge.UNPARTITIONED,
                )
            },
            CookieCoverage.FullDomains(frozenScope.allowedHosts + desired.map { it.domain }),
        )
        require(SourceSessionMerge.validate(target) == null) { "Invalid browser Cookie projection" }
        val hosts = frozenScope.allowedHosts.map { checkNotNull(SourceSessionMerge.canonicalCookieDomain(it)) }.toSet()
        val context = currentCoroutineContext()
        synchronized(this@WindowsSourceBrowserHost) {
            context.ensureActive()
            check(handle != 0L) { "Browser is closed" }
            check(isCurrent()) { "Browser Cookie projection lease expired" }
            if (desired.any { it.partitionState != CookiePartitionState.Unpartitioned || it.partitionKey != null }) {
                throw CookieAttributesUnavailableException()
            }
            val existing = readCookies().filter { it.inScope(hosts) }
            if (existing.any { it.partitionState != CookiePartitionState.Unpartitioned }) {
                throw CookieAttributesUnavailableException()
            }
            existing.forEach { cookie ->
                // Deletion carries only a bounded exact identity, never Cookie values.
                require(
                    cookie.name.length in 1..1024 && cookie.domain.length in 1..255 && cookie.path.length in 1..4096,
                )
                require(
                    listOf(cookie.name, cookie.domain, cookie.path).none {
                        '\n' in it || '\r' in it ||
                            '\u0000' in it
                    },
                )
            }
            // Attribute probing and enumeration can wait for COM; recheck before the first user mutation.
            check(isCurrent()) { "Browser Cookie projection lease expired" }
            existing.forEach { cookie ->
                context.ensureActive()
                // Wait for the native delete completion before the next mutation or CDP read.
                mutateCookies(
                    7,
                    buildJsonObject {
                        put("name", cookie.name)
                        put("domain", cookie.domain)
                        put("path", cookie.path)
                    },
                )
            }
            writeAndConfirmCookies(desired, context)
            context.ensureActive()
            val now = System.currentTimeMillis()
            val expectedKeys = desired.filter {
                it.expiresAt == null || it.expiresAt > now
            }.map { it.projectionKey() }.toSet()
            val actualKeys = readCookies().filter { it.inScope(hosts) }.map { it.projectionKey() }.toSet()
            check(expectedKeys == actualKeys) { "Browser Cookie projection is incomplete" }
        }
    }

    private fun Cookie.inScope(hosts: Set<String>): Boolean {
        val canonical = SourceSessionMerge.canonicalCookieDomain(domain) ?: return false
        return hosts.any { it == canonical || (!hostOnly && it.endsWith(".$canonical")) }
    }

    private fun Cookie.projectionKey() = Triple(name, SourceSessionMerge.canonicalCookieDomain(domain), path)

    @Synchronized
    private fun readCookies(): List<Cookie> {
        if (!ensureCookieCapabilities()) throw CookieAttributesUnavailableException()
        return readProtocolCookies()
    }

    private fun Cookie.sessionCookie() = SessionCookie(
        name, value, domain.trimStart('.'), hostOnly, path, expiresAt, secure, httpOnly,
        when (sameSite) {
            -1 -> SessionCookieSameSite.UNSPECIFIED
            0 -> SessionCookieSameSite.NONE
            1 -> SessionCookieSameSite.LAX
            2 -> SessionCookieSameSite.STRICT
            else -> throw CookieAttributesUnavailableException()
        },
        partitionKnowledge = CookiePartitionKnowledge.UNPARTITIONED,
    )

    private fun cookieParameters(cookie: Cookie): JsonObject = buildJsonObject {
        require(cookie.sameSite in -1..2)
        put("name", cookie.name)
        put("value", cookie.value)
        put(
            "url",
            HttpUrl.Builder().scheme(
                if (cookie.secure) "https" else "http",
            ).host(cookie.domain.trimStart('.')).build().toString(),
        )
        if (!cookie.hostOnly) put("domain", cookie.domain)
        put("path", cookie.path)
        put("secure", cookie.secure)
        put("httpOnly", cookie.httpOnly)
        when (cookie.sameSite) {
            0 -> put("sameSite", "None")
            1 -> put("sameSite", "Lax")
            2 -> put("sameSite", "Strict")
        }
        cookie.expiresAt?.let { put("expires", it / 1000.0) }
    }

    private fun mutateCookies(operation: Int, parameters: JsonObject) {
        check(Json.parseToJsonElement(call(operation, parameters.toString())).jsonObject.isEmpty())
    }

    /** Probe random session identities on the reserved .invalid domain, without navigation or user identity changes. */
    private fun ensureCookieCapabilities(): Boolean {
        cookieProtocolSupported?.let { return it }
        val domain = "mihon-cookie-probe.invalid"
        val prefix = "mihon_probe_" + UUID.randomUUID().toString().replace("-", "")
        val names = listOf(prefix + "_u", prefix + "_s", prefix + "_p")
        val key = buildJsonObject {
            put("topLevelSite", "https://$domain")
            put("hasCrossSiteAncestor", false)
        }
        var attempted = false
        var supported = false
        var cleaned = false
        try {
            check(readProtocolCookies().none { it.domain.trimStart('.') == domain && it.name in names })
            val entries = names.mapIndexed { index, name ->
                val attributes = cookieParameters(
                    Cookie(
                        name,
                        "capability",
                        domain,
                        "/",
                        null,
                        true,
                        true,
                        if (index ==
                            1
                        ) {
                            2
                        } else {
                            -1
                        },
                    ),
                )
                JsonObject(
                    attributes +
                        if (index ==
                            2
                        ) {
                            mapOf(
                                "sameSite" to kotlinx.serialization.json.JsonPrimitive("None"),
                                "partitionKey" to key,
                            )
                        } else {
                            emptyMap()
                        },
                )
            }
            attempted = true
            mutateCookies(6, buildJsonObject { put("cookies", JsonArray(entries)) })
            val observed = readProtocolCookies().filter { it.domain.trimStart('.') == domain && it.name in names }
            check(
                observed.size == 3 && observed.all {
                    it.expiresAt == null && it.hostOnly && it.secure && it.httpOnly
                },
            )
            check(
                observed.single { it.name == names[0] }.let {
                    it.sameSite == -1 &&
                        it.partitionState == CookiePartitionState.Unpartitioned
                },
            )
            check(
                observed.single { it.name == names[1] }.let {
                    it.sameSite == 2 &&
                        it.partitionState == CookiePartitionState.Unpartitioned
                },
            )
            check(
                observed.single { it.name == names[2] }.let {
                    it.sameSite == 0 &&
                        it.partitionState == CookiePartitionState.Partitioned &&
                        it.partitionKey?.let { value -> Json.parseToJsonElement(value) } == key
                },
            )
            supported = true
        } catch (_: Exception) {
            supported = false
        } finally {
            cleaned = !attempted || runCatching {
                var deleted = true
                names.forEach { name ->
                    if (runCatching {
                            mutateCookies(
                                7,
                                buildJsonObject {
                                    put("name", name)
                                    put("domain", domain)
                                    put("path", "/")
                                },
                            )
                        }.isFailure
                    ) {
                        deleted = false
                    }
                }
                if (runCatching {
                        mutateCookies(
                            7,
                            buildJsonObject {
                                put("name", names[2])
                                put("domain", domain)
                                put("path", "/")
                                put("partitionKey", key)
                            },
                        )
                    }.isFailure
                ) {
                    deleted = false
                }
                val absent = readProtocolCookies().none { it.domain.trimStart('.') == domain && it.name in names }
                deleted && absent
            }.getOrDefault(false)
        }
        return (supported && cleaned).also { cookieProtocolSupported = it }
    }

    private fun readProtocolCookies(): List<Cookie> {
        val root = Json.parseToJsonElement(call(5)).jsonObject
        require(root.keys == setOf("cookies"))
        val entries = root.getValue("cookies").jsonArray
        require(entries.size <= 4096)
        return entries.map { entry ->
            val cookie = entry.jsonObject
            require(
                cookie.keys.all {
                    it in
                        setOf(
                            "name",
                            "value",
                            "domain",
                            "path",
                            "expires",
                            "size",
                            "httpOnly",
                            "secure",
                            "session",
                            "sameSite",
                            "priority",
                            "sourceScheme",
                            "sourcePort",
                            "partitionKey",
                            "partitionKeyOpaque",
                        )
                },
            )
            val sameSite = when (cookie["sameSite"]?.jsonPrimitive?.content) {
                null -> -1
                "None" -> 0
                "Lax" -> 1
                "Strict" -> 2
                else -> throw CookieAttributesUnavailableException()
            }
            val key = cookie["partitionKey"]?.jsonObject?.also {
                require(it.keys == setOf("topLevelSite", "hasCrossSiteAncestor"))
                require(it.getValue("topLevelSite").jsonPrimitive.isString)
                require(it.getValue("topLevelSite").jsonPrimitive.content.length in 1..2048)
                it.getValue("hasCrossSiteAncestor").jsonPrimitive.boolean
            }
            val opaque = cookie["partitionKeyOpaque"]?.jsonPrimitive?.boolean ?: false
            val session = cookie.getValue("session").jsonPrimitive.boolean
            val expiry = cookie.getValue("expires").jsonPrimitive.double
            require(expiry.isFinite())
            if (!session) require(expiry >= 0 && expiry <= 253402300799.999)
            fun text(name: String): String = cookie.getValue(name).jsonPrimitive.also { require(it.isString) }.content
            Cookie(
                text("name"), text("value"), text("domain"), text("path"),
                if (session) null else (expiry * 1000).toLong(),
                cookie.getValue("secure").jsonPrimitive.boolean,
                cookie.getValue("httpOnly").jsonPrimitive.boolean,
                sameSite,
                when {
                    opaque -> CookiePartitionState.Opaque
                    key != null -> CookiePartitionState.Partitioned
                    else -> CookiePartitionState.Unpartitioned
                },
                key?.toString(),
            )
        }
    }

    /** Failed shutdown retains the handle for a retry; callbacks never borrow JVM buffers. */
    suspend fun close() = withContext(NonCancellable) {
        withContext(Dispatchers.IO) {
            synchronized(this@WindowsSourceBrowserHost) {
                if (handle != 0L) {
                    check(api.sb_close(handle) == 0) { "Browser shutdown pending; retry close" }
                    handle = 0
                }
            }
        }
    }

    @Synchronized
    private fun call(operation: Int, input: String = "", outputCapacity: Int = 4 * 1024 * 1024): String {
        check(handle != 0L) { "Browser is closed" }
        val output = ByteArray(outputCapacity)
        val length = api.sb_call(handle, operation, WString(input), output, output.size)
        check(length >= 0) { "Browser operation failed (code=$length)" }
        return output.decodeToString(0, length, throwOnInvalidSequence = true)
    }

    sealed interface OpenResult {
        class Opened(val host: WindowsSourceBrowserHost) : OpenResult
        data class Unavailable(val reason: Reason) : OpenResult
        class CleanupPending(val host: WindowsSourceBrowserHost) : OpenResult
    }

    class CleanupPendingException(val host: WindowsSourceBrowserHost, cause: Throwable) :
        IllegalStateException("Browser initialization cancelled; native shutdown requires retry", cause)

    enum class Reason {
        UnsupportedPlatform,
        NativeMissing,
        AbiMismatch,
        RuntimeMissing,
        EnvironmentOverride,
        ProfileBusy,
        InitializationFailed,
        NetworkContextUnsupported,
    }

    companion object {
        private val STORAGE_FRAME_ID = Regex("[0-9a-fA-F]{32}")
        private const val MAX_STORAGE_REPLY_BYTES = 64 * 1024
        private const val MAX_ACCESS_TOKEN_BYTES = 8 * 1024

        internal suspend fun openCreativeComicClear(
            paths: DesktopPlatformPaths,
            resourceDirectory: File? = (
                System.getProperty("mihon.sourceBrowser.resources.dir")
                    ?: System.getProperty("compose.application.resources.dir")
                )?.let(::File),
        ): OpenResult = openConfigured(
            paths,
            visible = false,
            resourceDirectory = resourceDirectory,
            creativeComicClear = true,
        )

        /** Caller supplies the actual instance paths. No daily browser profile or global DLL search is used. */
        suspend fun open(
            paths: DesktopPlatformPaths,
            ownerWindow: Pointer? = null,
            visible: Boolean = true,
            resourceDirectory: File? = (
                System.getProperty("mihon.sourceBrowser.resources.dir")
                    ?: System.getProperty("compose.application.resources.dir")
                )?.let(::File),
            networkContext: SourceBrowserNetworkContext? = null,
        ): OpenResult = openConfigured(paths, ownerWindow, visible, resourceDirectory, networkContext)

        private suspend fun openConfigured(
            paths: DesktopPlatformPaths,
            ownerWindow: Pointer? = null,
            visible: Boolean = true,
            resourceDirectory: File?,
            networkContext: SourceBrowserNetworkContext? = null,
            creativeComicClear: Boolean = false,
        ): OpenResult {
            var acquired: WindowsSourceBrowserHost? = null
            return try {
                withContext(Dispatchers.IO) {
                    val configuration = try {
                        networkContext?.let(::nativeNetworkConfiguration)
                    } catch (_: IllegalArgumentException) {
                        return@withContext OpenResult.Unavailable(Reason.NetworkContextUnsupported)
                    }
                    if (networkContext?.isCurrent?.invoke() == false) {
                        return@withContext OpenResult.Unavailable(Reason.NetworkContextUnsupported)
                    }
                    if (!System.getProperty("os.name").startsWith("Windows") ||
                        System.getProperty("os.arch").lowercase() !in setOf("amd64", "x86_64")
                    ) {
                        return@withContext OpenResult.Unavailable(Reason.UnsupportedPlatform)
                    }
                    if (listOf(
                            "WEBVIEW2_USER_DATA_FOLDER",
                            "WEBVIEW2_BROWSER_EXECUTABLE_FOLDER",
                            "WEBVIEW2_ADDITIONAL_BROWSER_ARGUMENTS",
                        )
                            .any { !System.getenv(it).isNullOrEmpty() }
                    ) {
                        return@withContext OpenResult.Unavailable(Reason.EnvironmentOverride)
                    }
                    val library = resourceDirectory?.resolve("mihon-source-browser.dll")?.canonicalFile
                    if (library?.isFile != true) return@withContext OpenResult.Unavailable(Reason.NativeMissing)
                    val native = try {
                        NativeLibrary.getInstance(library.absolutePath)
                    } catch (_: LinkageError) {
                        return@withContext OpenResult.Unavailable(Reason.NativeMissing)
                    }
                    val compatible = try {
                        listOf(
                            "sb_abi",
                            "sb_runtime",
                            "sb_open",
                            "sb_open_context",
                            "sb_call",
                            "sb_cookie",
                            "sb_attach",
                            "sb_focus",
                            "sb_focus_intent",
                            "sb_focus_with_intent",
                            "sb_close",
                        ).forEach(native::getFunction)
                        native.getFunction("sb_abi").invokeInt(emptyArray()) == 80064
                    } catch (_: LinkageError) {
                        false
                    }
                    if (!compatible) {
                        native.close()
                        return@withContext OpenResult.Unavailable(Reason.AbiMismatch)
                    }
                    val api = try {
                        if (creativeComicClear) {
                            native.getFunction("sb_open_creativecomic_clear")
                            if (native.getFunction("sb_storage_clear_abi").invokeInt(emptyArray()) != 1) {
                                return@withContext OpenResult.Unavailable(Reason.AbiMismatch)
                            }
                        }
                        Native.load(library.absolutePath, SourceBrowserNativeApi::class.java)
                    } catch (_: LinkageError) {
                        return@withContext OpenResult.Unavailable(
                            if (creativeComicClear) Reason.AbiMismatch else Reason.NativeMissing,
                        )
                    }
                    val runtime = Memory(512L * Native.WCHAR_SIZE).use { buffer ->
                        if (api.sb_runtime(buffer, 512) < 0) null else buffer.getWideString(0)
                    } ?: return@withContext OpenResult.Unavailable(Reason.RuntimeMissing)
                    val supportsStorage = try {
                        native.getFunction("sb_storage_abi").invokeInt(emptyArray()) == 1
                    } catch (_: LinkageError) {
                        false
                    }
                    val profile = paths.configDir.resolve("source-browser/webview2").canonicalFile
                    check(profile.mkdirs() || profile.isDirectory) { "Cannot create browser profile" }
                    if (networkContext?.isCurrent?.invoke() == false) {
                        return@withContext OpenResult.Unavailable(Reason.NetworkContextUnsupported)
                    }
                    val handle = if (creativeComicClear) {
                        api.sb_open_creativecomic_clear(WString(profile.path))
                    } else if (configuration == null) {
                        api.sb_open(WString(profile.path), ownerWindow, if (visible) 1 else 0)
                    } else {
                        api.sb_open_context(
                            WString(profile.path),
                            ownerWindow,
                            if (visible) 1 else 0,
                            WString(configuration[0]),
                            WString(configuration[1]),
                            WString(configuration[2]),
                            WString(configuration[3]),
                        )
                    }
                    if (handle == 0L) return@withContext OpenResult.Unavailable(Reason.ProfileBusy)
                    val host =
                        WindowsSourceBrowserHost(api, handle, profile, runtime, supportsStorage, creativeComicClear)
                    acquired = host
                    try {
                        withTimeout(20_000) {
                            while (true) {
                                val state = host.state()
                                if (state.ready) break
                                check(state.error == -2147483638 || state.error >= 0) {
                                    "Browser initialization failed"
                                }
                                delay(25)
                            }
                        }
                        OpenResult.Opened(host)
                    } catch (error: Exception) {
                        try {
                            host.close()
                        } catch (cleanup: Exception) {
                            if (error is kotlinx.coroutines.CancellationException) {
                                throw CleanupPendingException(
                                    host,
                                    error,
                                )
                            }
                            return@withContext OpenResult.CleanupPending(host)
                        }
                        if (error is kotlinx.coroutines.CancellationException) throw error
                        OpenResult.Unavailable(Reason.InitializationFailed)
                    }
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                // Includes prompt cancellation while withContext is returning an already-created host.
                val host = acquired
                try {
                    host?.close()
                } catch (cleanup: Exception) {
                    throw CleanupPendingException(checkNotNull(host), cancelled)
                }
                throw cancelled
            }
        }
    }
}

/** Fixed, bounded ABI fields; callers cannot supply Chromium flags or arbitrary protocol commands. */
private fun nativeNetworkConfiguration(context: SourceBrowserNetworkContext): List<String> {
    require(context.userAgent.length in 1..2048 && context.userAgent.none { it.code < 32 || it.code == 127 })
    require(context.allowedOrigins.size in 1..64)
    val origins = context.allowedOrigins.map {
        require(it.username.isEmpty() && it.password.isEmpty())
        it.newBuilder().encodedPath("/").query(null).fragment(null).build().toString().removeSuffix("/")
    }
    val forbidden =
        setOf("host", "connection", "proxy-authorization", "proxy-connection", "content-length", "transfer-encoding")
    require(context.headers.size <= 64)
    val names = mutableSetOf<String>()
    val fields = buildList {
        for ((name, value) in context.headers) {
            val lower = name.lowercase()
            require(names.add(lower) && lower !in forbidden)
            require(name.isNotEmpty() && name.all { it.code in 33..126 && it !in "()<>@,;:\\\"/[]?={}\t" })
            require(value.none { (it.code < 32 && it != '\t') || it.code == 127 })
            if (lower == "user-agent") {
                require(value == context.userAgent)
            } else {
                add(name)
                add(value)
            }
        }
    }
    val encodedHeaders = fields.joinToString("\n")
    require(encodedHeaders.toByteArray(Charsets.UTF_8).size <= 65_536)
    fun proxyEndpoint(scheme: String, proxyHost: String, port: Int): String {
        require(port in 1..65535)
        val canonical = HttpUrl.Builder().scheme("http").host(proxyHost).port(port).build()
        val host = if (':' in canonical.host) "[${canonical.host}]" else canonical.host
        return "$scheme://$host:${canonical.port}"
    }
    val route = when (val route = context.route) {
        SourceBrowserRoute.Direct -> "direct"
        SourceBrowserRoute.System -> "system"
        is SourceBrowserRoute.HttpProxy -> proxyEndpoint("http", route.host, route.port)
        is SourceBrowserRoute.WindowsSystemProxy -> {
            val scheme = when (route.proxy.type()) {
                Proxy.Type.HTTP -> "http"
                Proxy.Type.SOCKS -> "socks5"
                Proxy.Type.DIRECT -> error("Missing Windows proxy")
            }
            val address = route.proxy.address() as InetSocketAddress
            val bypass = route.bypassHosts.joinToString("\n")
            require(bypass.length <= 4096 && route.bypassHosts.all { it == "<local>" || WindowsProxyHostPattern.matches(it) })
            val endpoint = proxyEndpoint(scheme, address.hostString, address.port)
            if (bypass.isEmpty()) endpoint else "$endpoint\n$bypass"
        }
    }
    return listOf(context.userAgent, origins.joinToString("\n"), encodedHeaders, route)
}

@Suppress("ktlint:standard:function-naming") // C ABI names must match their exported symbols.
private interface SourceBrowserNativeApi : Library {
    fun sb_abi(): Int
    fun sb_runtime(output: Pointer, capacity: Int): Int
    fun sb_open(profile: WString, owner: Pointer?, visible: Int): Long
    fun sb_open_context(
        profile: WString,
        owner: Pointer?,
        visible: Int,
        userAgent: WString,
        origins: WString,
        headers: WString,
        route: WString,
    ): Long
    fun sb_call(handle: Long, operation: Int, input: WString, output: ByteArray, capacity: Int): Int
    fun sb_open_creativecomic_clear(profile: WString): Long
    fun sb_cookie(
        handle: Long,
        name: WString,
        value: WString,
        domain: WString,
        path: WString,
        expires: Double,
        secure: Int,
        httpOnly: Int,
        sameSite: Int,
    ): Int
    fun sb_close(handle: Long): Int
    fun sb_attach(handle: Long, parent: Pointer): Int
    fun sb_focus(handle: Long, reason: Int): Int
    fun sb_focus_intent(handle: Long, parent: Pointer, active: Int): Long
    fun sb_focus_with_intent(handle: Long, parent: Pointer, token: Long, reason: Int): Int
}
