package mihon.desktop.network

import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.NativeLibrary
import com.sun.jna.Pointer
import com.sun.jna.WString
import eu.kanade.tachiyomi.network.CookieCoverage
import eu.kanade.tachiyomi.network.CookieScope
import eu.kanade.tachiyomi.network.CookieSnapshot
import eu.kanade.tachiyomi.network.SessionCookie
import eu.kanade.tachiyomi.network.SessionCookieSameSite
import eu.kanade.tachiyomi.network.SourceSessionMerge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import mihon.desktop.platform.DesktopPlatformPaths
import okhttp3.HttpUrl
import java.io.File
import kotlin.coroutines.CoroutineContext
import kotlin.math.abs

/** Native platform port only. It does not interpret snapshots as complete source sessions or commit them. */
class WindowsSourceBrowserHost private constructor(
    private val api: SourceBrowserNativeApi,
    @Volatile private var handle: Long,
    val profileDirectory: File,
    val runtimeVersion: String,
) {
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
    )

    class Cookie(
        val name: String,
        val value: String,
        val domain: String,
        val path: String,
        val expiresAt: Long?,
        val secure: Boolean,
        val httpOnly: Boolean,
        val sameSite: Int,
    ) {
        val hostOnly: Boolean get() = !domain.startsWith('.')
        override fun toString(): String = "NativeBrowserCookie(value=<redacted>)"
    }

    /** All seed writes finish before this navigation; other host operations cannot interleave with the batch. */
    suspend fun navigate(url: HttpUrl, initialCookies: List<Cookie> = emptyList()) = withContext(Dispatchers.IO) {
        val cookies = initialCookies.toList()
        require(cookies.size <= 4096) { "Cookie count exceeds native limit" }
        cookies.forEach { cookie ->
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
            require(cookie.sameSite in 0..2) { "Invalid SameSite" }
            // Validate all HTTP-consumable fields before the batch's first native mutation.
            okhttp3.Cookie.Builder().name(cookie.name).value(cookie.value)
                .domain(cookie.domain.trimStart('.')).path(cookie.path).build()
        }
        require(
            cookies.map { Triple(it.name, it.domain.trimStart('.').lowercase(), it.path) }.distinct().size ==
                cookies.size,
        ) { "Duplicate cookie key" }
        seedAndNavigate(url, cookies, currentCoroutineContext())
    }

    @Synchronized
    private fun seedAndNavigate(url: HttpUrl, cookies: List<Cookie>, context: CoroutineContext) {
        context.ensureActive()
        check(handle != 0L) { "Browser is closed" }
        writeAndConfirmCookies(cookies, context)
        context.ensureActive()
        call(1, url.toString())
    }

    private fun writeAndConfirmCookies(cookies: List<Cookie>, context: CoroutineContext) {
        cookies.forEach { cookie ->
            context.ensureActive()
            val result = api.sb_cookie(
                handle, WString(cookie.name), WString(cookie.value), WString(cookie.domain), WString(cookie.path),
                cookie.expiresAt?.div(
                    1000.0,
                ) ?: -1.0,
                if (cookie.secure) 1 else 0, if (cookie.httpOnly) 1 else 0, cookie.sameSite,
            )
            check(result == 0) { "Browser cookie write failed (code=$result); navigation was not started" }
        }
        if (cookies.isNotEmpty()) {
            context.ensureActive()
            val snapshot = readCookies()
            val now = System.currentTimeMillis()
            cookies.forEach { expected ->
                val actual = snapshot.singleOrNull {
                    it.name == expected.name &&
                        it.domain.trimStart('.').equals(expected.domain.trimStart('.'), ignoreCase = true) &&
                        it.path == expected.path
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
        )
    }

    /** Enumerates this isolated profile, including HttpOnly and cookies outside the current URL's path. */
    suspend fun cookies(): List<Cookie> = withContext(Dispatchers.IO) { readCookies() }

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
                        0 -> SessionCookieSameSite.NONE
                        1 -> SessionCookieSameSite.LAX
                        2 -> SessionCookieSameSite.STRICT
                        else -> throw IllegalArgumentException("Unsupported browser Cookie attributes")
                    },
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
            val existing = readCookies().filter { it.inScope(hosts) }
            existing.forEach { cookie ->
                // The delimiter protocol carries only a bounded exact identity, never Cookie values.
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
            existing.forEach { cookie ->
                context.ensureActive()
                call(4, "${cookie.name}\n${cookie.domain}\n${cookie.path}")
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

    private fun readCookies(): List<Cookie> = Json.parseToJsonElement(call(2)).jsonArray.map { entry ->
        val cookie = entry.jsonObject
        Cookie(
            cookie.getValue("name").jsonPrimitive.content,
            cookie.getValue("value").jsonPrimitive.content,
            cookie.getValue("domain").jsonPrimitive.content,
            cookie.getValue("path").jsonPrimitive.content,
            cookie.getValue("expiresAt").takeUnless { it == JsonNull }?.jsonPrimitive?.long,
            cookie.getValue("secure").jsonPrimitive.boolean,
            cookie.getValue("httpOnly").jsonPrimitive.boolean,
            cookie.getValue("sameSite").jsonPrimitive.int,
        )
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
    private fun call(operation: Int, input: String = ""): String {
        check(handle != 0L) { "Browser is closed" }
        val output = ByteArray(4 * 1024 * 1024)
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
    }

    companion object {
        /** Caller supplies the actual instance paths. No daily browser profile or global DLL search is used. */
        suspend fun open(
            paths: DesktopPlatformPaths,
            ownerWindow: Pointer? = null,
            visible: Boolean = true,
            resourceDirectory: File? = (
                System.getProperty("mihon.sourceBrowser.resources.dir")
                    ?: System.getProperty("compose.application.resources.dir")
                )?.let(::File),
        ): OpenResult {
            var acquired: WindowsSourceBrowserHost? = null
            return try {
                withContext(Dispatchers.IO) {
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
                            "sb_call",
                            "sb_cookie",
                            "sb_attach",
                            "sb_focus",
                            "sb_focus_intent",
                            "sb_focus_with_intent",
                            "sb_close",
                        ).forEach(native::getFunction)
                        native.getFunction("sb_abi").invokeInt(emptyArray()) == 50064
                    } catch (_: LinkageError) {
                        false
                    }
                    if (!compatible) {
                        native.close()
                        return@withContext OpenResult.Unavailable(Reason.AbiMismatch)
                    }
                    val api = try {
                        Native.load(library.absolutePath, SourceBrowserNativeApi::class.java)
                    } catch (_: LinkageError) {
                        return@withContext OpenResult.Unavailable(Reason.NativeMissing)
                    }
                    val runtime = Memory(512L * Native.WCHAR_SIZE).use { buffer ->
                        if (api.sb_runtime(buffer, 512) < 0) null else buffer.getWideString(0)
                    } ?: return@withContext OpenResult.Unavailable(Reason.RuntimeMissing)
                    val profile = paths.configDir.resolve("source-browser/webview2").canonicalFile
                    check(profile.mkdirs() || profile.isDirectory) { "Cannot create browser profile" }
                    val handle = api.sb_open(WString(profile.path), ownerWindow, if (visible) 1 else 0)
                    if (handle == 0L) return@withContext OpenResult.Unavailable(Reason.ProfileBusy)
                    val host = WindowsSourceBrowserHost(api, handle, profile, runtime)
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

@Suppress("ktlint:standard:function-naming") // C ABI names must match their exported symbols.
private interface SourceBrowserNativeApi : Library {
    fun sb_abi(): Int
    fun sb_runtime(output: Pointer, capacity: Int): Int
    fun sb_open(profile: WString, owner: Pointer?, visible: Int): Long
    fun sb_call(handle: Long, operation: Int, input: WString, output: ByteArray, capacity: Int): Int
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
