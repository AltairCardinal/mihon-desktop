package mihon.desktop.network

import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.NativeLibrary
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mihon.desktop.platform.DesktopPlatformPaths
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.jupiter.api.Assertions.assertAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.function.Executable
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger

/** Actual engine default dialogs plus the production COM accelerator; no desktop keyboard is generated. */
@Tag("native-window")
class WindowsSourceBrowserDialogNativeTest {
    @Test
    fun `default dialogs consume Escape before return and the same held key cannot leak after close`(
        @TempDir root: File,
    ) = runBlocking {
        val resources = File(checkNotNull(System.getProperty("mihon.sourceBrowser.testFixtures.dir")), "browser")
        val production = NativeLibrary.getInstance(
            File(
                checkNotNull(System.getProperty("mihon.sourceBrowser.resources.dir")),
                "mihon-source-browser.dll",
            ).absolutePath,
        )
        for (entry in listOf("start", "escape", "state", "dismiss", "release")) {
            assertThrows(UnsatisfiedLinkError::class.java) { production.getFunction("sb_test_dialog_$entry") }
        }
        val api = Native.load(resources.resolve("mihon-source-browser.dll").absolutePath, DialogFixtureApi::class.java)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val resumed = AtomicInteger()
        server.createContext("/") { exchange ->
            if (exchange.requestURI.path == "/resumed") resumed.incrementAndGet()
            val body = "<!doctype html><meta charset=utf-8><input aria-label='neutral'>".toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        val assertions = mutableListOf<Executable>()
        try {
            for (kind in 0..3) {
                val directory = root.resolve("kind-$kind")
                val paths = DesktopPlatformPaths.resolve(
                    "Windows",
                    directory.path,
                    mapOf("APPDATA" to directory.path, "LOCALAPPDATA" to directory.path),
                )
                val host = assertInstanceOf(
                    WindowsSourceBrowserHost.OpenResult.Opened::class.java,
                    WindowsSourceBrowserHost.open(paths, visible = false, resourceDirectory = resources),
                ).host
                try {
                    host.navigate("http://127.0.0.1:${server.address.port}/".toHttpUrl())
                    withTimeout(10_000) { while (host.state().navigations == 0) delay(10) }
                    val beforeResume = resumed.get()
                    assertEquals(0, api.sb_test_dialog_start(kind), "Fixed native dialog command failed")
                    withTimeout(10_000) { while (state(api).number("active") != 1) delay(10) }
                    val opening = state(api)
                    assertEquals(1, opening.number("defaultDialogs"), "Production default dialogs must remain enabled")
                    assertEquals(1, opening.number("browserHandler"), "The real browser must provide its default UI")
                    assertEquals(kind, opening.number("kind"), "The engine must really open the requested dialog type")
                    assertTrue(opening.number("openedAt") > 0)
                    val firstHandled = api.sb_test_dialog_escape(0, 0, 1)
                    val firstReturn = host.state().returnRequested
                    val key = state(api)
                    assertTrue(key.number("keyAt") > key.number("openedAt"))
                    assertEquals(0, api.sb_test_dialog_dismiss(), "Only test code dismisses the actual default dialog")
                    withTimeout(10_000) {
                        while (state(api).number("active") != 0 || state(api).number("closedAt") == 0) delay(10)
                    }
                    if (kind < 3) withTimeout(5_000) { while (resumed.get() == beforeResume) delay(10) }
                    val closed = state(api)
                    assertTrue(closed.number("closedAt") > key.number("keyAt"))
                    assertEquals(1, closed.number("defaultDialogs"))
                    assertEquals(0, closed.number("commandError"))
                    val repeatHandled = api.sb_test_dialog_escape(0, 1, 2)
                    val repeatReturn = host.state().returnRequested
                    if (kind != 0) {
                        assertEquals(0, api.sb_test_dialog_escape(1, 1, 1), "Key up is not a return action")
                    }
                    val nextHandled = api.sb_test_dialog_escape(0, 0, 1)
                    val nextReturn = host.state().returnRequested
                    println(
                        "SB01_DEFAULT_DIALOG kind=$kind opening=$opening key=$key closed=$closed " +
                            "firstHandled=$firstHandled repeatHandled=$repeatHandled missedKeyUp=${kind == 0}",
                    )
                    assertions += Executable {
                        assertEquals(0, firstHandled, "Dialog kind=$kind must keep Escape for the default engine UI")
                        assertFalse(firstReturn, "Dialog kind=$kind must not request application return")
                        assertEquals(
                            0,
                            repeatHandled,
                            "The same held Escape must not return after dialog kind=$kind closes",
                        )
                        assertFalse(repeatReturn)
                        assertEquals(1, nextHandled)
                        assertTrue(nextReturn, "A fresh Escape with no dialog must still return to the app")
                    }
                } finally {
                    if (state(api).number("active") == 1) api.sb_test_dialog_dismiss()
                    api.sb_test_dialog_release()
                    host.close()
                }
            }
            assertAll(assertions)
        } finally {
            server.stop(0)
        }
    }

    private fun state(api: DialogFixtureApi): JsonObject {
        val bytes = ByteArray(4096)
        val size = api.sb_test_dialog_state(bytes, bytes.size)
        check(size > 0) { "Actual dialog state unavailable: $size" }
        return Json.parseToJsonElement(bytes.decodeToString(0, size)).jsonObject
    }
    private fun JsonObject.number(key: String): Int = getValue(key).jsonPrimitive.int
}

@Suppress("ktlint:standard:function-naming")
private interface DialogFixtureApi : Library {
    fun sb_test_dialog_start(kind: Int): Int
    fun sb_test_dialog_escape(kind: Int, wasDown: Int, repeats: Int): Int
    fun sb_test_dialog_state(output: ByteArray, capacity: Int): Int
    fun sb_test_dialog_dismiss(): Int
    fun sb_test_dialog_release(): Int
}
