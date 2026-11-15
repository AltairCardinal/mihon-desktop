package mihon.desktop.network

import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.WString
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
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

/** Native platform port only. It does not interpret snapshots as complete source sessions or commit them. */
class WindowsSourceBrowserHost private constructor(
    private val api: SourceBrowserNativeApi,
    private var handle: Long,
    val profileDirectory: File,
    val runtimeVersion: String,
) {
    data class State(
        val ready: Boolean,
        val error: Int,
        val navigations: Int,
        val returnRequested: Boolean,
        val browserPid: Long,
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

    suspend fun navigate(url: HttpUrl) = withContext(Dispatchers.IO) {
        call(1, url.toString())
        Unit
    }

    suspend fun state(): State = withContext(Dispatchers.IO) {
        val value = Json.parseToJsonElement(call(3)).jsonObject
        State(
            value.getValue("ready").jsonPrimitive.boolean,
            value.getValue("error").jsonPrimitive.int,
            value.getValue("navigations").jsonPrimitive.int,
            value.getValue("returnRequested").jsonPrimitive.boolean,
            value.getValue("browserPid").jsonPrimitive.long,
        )
    }

    /** Enumerates this isolated profile, including HttpOnly and cookies outside the current URL's path. */
    suspend fun cookies(): List<Cookie> = withContext(Dispatchers.IO) {
        Json.parseToJsonElement(call(2)).jsonArray.map { entry ->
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
                    val api = try {
                        Native.load(library.absolutePath, SourceBrowserNativeApi::class.java)
                    } catch (_: LinkageError) {
                        return@withContext OpenResult.Unavailable(Reason.NativeMissing)
                    }
                    if (api.sb_abi() != 10064) return@withContext OpenResult.Unavailable(Reason.AbiMismatch)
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
    fun sb_close(handle: Long): Int
}
