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
import kotlinx.serialization.json.long
import mihon.desktop.platform.DesktopPlatformPaths
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.math.abs

@Tag("native-window")
class WindowsSourceBrowserPresentationNativeTest {
    @Test
    fun `hidden native host exposes topology and renders real fixture pixels internally`(
        @TempDir root: Path,
    ) = runBlocking {
        val resources = File(checkNotNull(System.getProperty("mihon.sourceBrowser.testFixtures.dir")), "browser")
        val diagnostic = Native.load(
            resources.resolve("mihon-source-browser.dll").absolutePath,
            PresentationFixtureApi::class.java,
        )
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
            val page = """
                <!doctype html><meta charset="utf-8"><title>SB01 internal presentation fixture</title>
                <style>html,body{margin:0;width:100%;height:100%}body{display:grid;grid-template-columns:1fr 1fr;grid-template-rows:1fr 1fr}div{padding:20px;box-sizing:border-box;font:20px sans-serif}</style>
                <div style="background:#e02030">SB-01 红</div><div style="background:#20b040">SB-01 绿</div>
                <div style="background:#2050e0">SB-01 蓝</div><div style="background:#e0c020">SB-01 黄</div>
            """.trimIndent().toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
            exchange.sendResponseHeaders(200, page.size.toLong())
            exchange.responseBody.use { it.write(page) }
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
                delay(200)
                val metadataBuffer = ByteArray(16 * 1024)
                val metadataSize = diagnostic.sb_test_presentation_metadata(metadataBuffer, metadataBuffer.size)
                assertTrue(metadataSize > 0, "Native metadata failed: $metadataSize")
                val metadata = metadataBuffer.decodeToString(0, metadataSize, throwOnInvalidSequence = true)
                val state = Json.parseToJsonElement(metadata).jsonObject
                println("SB01_PRESENTATION_METADATA $metadata")
                assertEquals(
                    0,
                    state.getValue("windowVisible").jsonPrimitive.int,
                    "This diagnostic must never show GUI",
                )
                assertEquals(ProcessHandle.current().pid(), state.getValue("pid").jsonPrimitive.long)
                assertEquals(1, state.getValue("parentMatches").jsonPrimitive.int)
                assertEquals(state.getValue("clientWidth"), state.getValue("boundsWidth"))
                assertEquals(state.getValue("clientHeight"), state.getValue("boundsHeight"))
                val output = File(
                    "build/diagnostics/source-browser/presentation-${System.currentTimeMillis()}",
                ).absoluteFile
                check(output.mkdirs())
                output.resolve("metadata-before.json").writeText(metadata, Charsets.UTF_8)
                val before = ByteArray(8 * 1024 * 1024)
                val beforeSize = diagnostic.sb_test_presentation_preview(before, before.size)
                println("SB01_PRESENTATION_BEFORE_PREVIEW status=$beforeSize output=$output")
                output.resolve("preview-before-status.txt").writeText(beforeSize.toString())
                if (beforeSize > 0) output.resolve("preview-before.png").writeBytes(before.copyOf(beforeSize))
                assertEquals(0, diagnostic.sb_test_presentation_enable_controller())
                val afterSize = diagnostic.sb_test_presentation_metadata(metadataBuffer, metadataBuffer.size)
                assertTrue(afterSize > 0)
                val after = metadataBuffer.decodeToString(0, afterSize, throwOnInvalidSequence = true)
                println("SB01_PRESENTATION_AFTER_METADATA $after")
                output.resolve("metadata-after.json").writeText(after, Charsets.UTF_8)
                val afterState = Json.parseToJsonElement(after).jsonObject
                assertEquals(0, afterState.getValue("windowVisible").jsonPrimitive.int)
                assertEquals(1, afterState.getValue("controllerVisible").jsonPrimitive.int)
                delay(200)
                val bytes = ByteArray(8 * 1024 * 1024)
                val size = diagnostic.sb_test_presentation_preview(bytes, bytes.size)
                assertTrue(size > 0, "Engine CapturePreview failed under hidden-parent diagnostic conditions: $size")
                val png = bytes.copyOf(size)
                val image = requireNotNull(ImageIO.read(ByteArrayInputStream(png)))
                output.resolve("preview-after.png").writeBytes(png)
                val actual = listOf(
                    image.getRGB(image.width / 4, image.height / 4),
                    image.getRGB(image.width * 3 / 4, image.height / 4),
                    image.getRGB(image.width / 4, image.height * 3 / 4),
                    image.getRGB(image.width * 3 / 4, image.height * 3 / 4),
                ).map { it and 0xffffff }
                println(
                    "SB01_PRESENTATION_PREVIEW path=${output.resolve(
                        "preview-after.png",
                    )} width=${image.width} height=${image.height} quadrantRgb=${actual.map {
                        it.toString(16)
                    }}",
                )
                assertTrue(image.width > 300 && image.height > 200)
                val expected = listOf(0xe02030, 0x20b040, 0x2050e0, 0xe0c020)
                expected.zip(actual).forEach { (wanted, pixel) ->
                    assertTrue(
                        listOf(0, 8, 16).all { shift ->
                            abs(((pixel shr shift) and 255) - ((wanted shr shift) and 255)) <=
                                4
                        },
                        "Internal fixture pixels were not rendered: expected=${expected.map {
                            it.toString(16)
                        }} actual=${actual.map { it.toString(16) }}",
                    )
                }
            } finally {
                host.close()
            }
        } finally {
            server.stop(0)
        }
    }
}

@Suppress("ktlint:standard:function-naming")
private interface PresentationFixtureApi : Library {
    fun sb_test_presentation_metadata(output: ByteArray, capacity: Int): Int
    fun sb_test_presentation_preview(output: ByteArray, capacity: Int): Int
    fun sb_test_presentation_enable_controller(): Int
}
