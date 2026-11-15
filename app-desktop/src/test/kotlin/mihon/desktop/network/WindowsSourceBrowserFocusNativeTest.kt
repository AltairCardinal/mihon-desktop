package mihon.desktop.network

import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mihon.desktop.platform.DesktopPlatformPaths
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.jupiter.api.Assertions.assertAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.function.Executable
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Path

/** Hidden event/COM wiring only. It makes no claim about actual visible DOM or OS keyboard focus. */
@Tag("native-window")
class WindowsSourceBrowserFocusNativeTest {
    @Test
    fun `native host focus and Tab events delegate to the real controller while guards stop stale focus`(
        @TempDir root: Path,
    ) = runBlocking {
        val resources = File(checkNotNull(System.getProperty("mihon.sourceBrowser.testFixtures.dir")), "browser")
        val api = Native.load(resources.resolve("mihon-source-browser.dll").absolutePath, FocusFixtureApi::class.java)
        val paths = DesktopPlatformPaths.resolve(
            "Windows",
            root.toString(),
            mapOf(
                "APPDATA" to root.toString(),
                "LOCALAPPDATA" to root.toString(),
            ),
        )
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val bytes = "<input id='first'><button id='last'>Neutral fixture</button>".toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val host = assertInstanceOf(
                WindowsSourceBrowserHost.OpenResult.Opened::class.java,
                WindowsSourceBrowserHost.open(paths, visible = false, resourceDirectory = resources),
            ).host
            try {
                host.navigate("http://127.0.0.1:${server.address.port}/".toHttpUrl())
                withTimeout(10_000) { while (host.state().navigations < 1) delay(10) }
                val calibration = ByteArray(4096)
                val calibrationSize = api.sb_test_focus_dispatch(6, calibration, calibration.size)
                assertTrue(calibrationSize > 0)
                val calibrationJson = calibration.decodeToString(0, calibrationSize, throwOnInvalidSequence = true)
                println("SB01_FOCUS_OBSERVER_CALIBRATION $calibrationJson")
                assertEquals(1, Json.parseToJsonElement(calibrationJson).jsonObject.getValue("calls").jsonPrimitive.int)
                val results = ((0..5).toList() + 7).map { kind ->
                    val output = ByteArray(4096)
                    val length = api.sb_test_focus_dispatch(kind, output, output.size)
                    assertTrue(length > 0, "The real HWND/COM event probe failed: $length")
                    val json = output.decodeToString(0, length, throwOnInvalidSequence = true)
                    println("SB01_FOCUS_EVENT kind=$kind result=$json")
                    val result = Json.parseToJsonElement(json).jsonObject
                    assertEquals(0, result.getValue("windowVisible").jsonPrimitive.int)
                    kind to result
                }
                assertAll(
                    results.map { (kind, result) ->
                        Executable {
                            val expectedCalls = if (kind <= 2) 1 else 0
                            assertEquals(
                                expectedCalls,
                                result.getValue("calls").jsonPrimitive.int,
                                "Production host event kind=$kind must delegate exactly once to the actual controller",
                            )
                            if (kind <= 2) assertEquals(kind, result.getValue("reason").jsonPrimitive.int)
                            assertEquals(if (kind == 7) 1 else 0, result.getValue("returnRequested").jsonPrimitive.int)
                        }
                    },
                )
                assertTrue(
                    host.state().ready,
                    "The real controller must be restored before normal close/handler release",
                )
            } finally {
                host.close()
            }
        } finally {
            server.stop(0)
        }
    }
}

@Suppress("ktlint:standard:function-naming")
private interface FocusFixtureApi : Library {
    fun sb_test_focus_dispatch(kind: Int, output: ByteArray, capacity: Int): Int
}
