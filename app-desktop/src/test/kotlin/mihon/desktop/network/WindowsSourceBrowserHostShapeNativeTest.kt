package mihon.desktop.network

import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import mihon.desktop.platform.DesktopPlatformPaths
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.awt.Canvas
import java.awt.EventQueue
import java.awt.Frame
import java.io.ByteArrayInputStream
import java.io.File
import java.net.InetSocketAddress
import java.nio.channels.FileChannel
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.concurrent.FutureTask
import javax.imageio.ImageIO
import kotlin.math.abs

/** Hidden real AWT peers. These geometry/rendering experiments do not accept focus, IME, or popup UX. */
@Tag("native-window")
class WindowsSourceBrowserHostShapeNativeTest {
    @Test
    fun `owned production window retains a real hidden AWT owner through resize and close`(@TempDir root: Path) =
        runBlocking { compareShape(root, embedded = false) }

    @Test
    fun `same production controller can render inside a hidden real AWT Canvas and release it`(@TempDir root: Path) =
        runBlocking { compareShape(root, embedded = true) }

    private suspend fun compareShape(root: Path, embedded: Boolean) {
        assertFalse(EventQueue.isDispatchThread(), "The fixture must not wait for native STA/network on the EDT")
        val mode = if (embedded) "awt-canvas" else "awt-owned"
        val resources = File(checkNotNull(System.getProperty("mihon.sourceBrowser.testFixtures.dir")), "browser")
        val api = Native.load(
            resources.resolve("mihon-source-browser.dll").absolutePath,
            HostShapeFixtureApi::class.java,
        )
        val peer = onEdt {
            val frame = Frame("SB01 hidden host-shape experiment")
            frame.layout = null
            val canvas = Canvas()
            canvas.setBounds(24, 32, 480, 300)
            frame.add(canvas)
            frame.setSize(760, 560)
            frame.addNotify()
            check(frame.isDisplayable && canvas.isDisplayable)
            check(!frame.isVisible && !canvas.isShowing)
            AwtPeer(frame, canvas, Native.getComponentPointer(frame), Native.getComponentPointer(canvas))
        }
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val body = """
                <!doctype html><meta charset="utf-8"><title>SB01 hidden AWT host comparison</title>
                <style>html,body{margin:0;width:100%;height:100%}body{display:grid;grid-template-columns:1fr 1fr;grid-template-rows:1fr 1fr}</style>
                <div style="background:#e02030">红</div><div style="background:#20b040">绿</div>
                <div style="background:#2050e0">蓝</div><div style="background:#e0c020">黄</div>
            """.trimIndent().toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val paths = DesktopPlatformPaths.resolve(
                "Windows",
                root.toString(),
                mapOf("APPDATA" to root.toString(), "LOCALAPPDATA" to root.toString()),
            )
            val host = assertInstanceOf(
                WindowsSourceBrowserHost.OpenResult.Opened::class.java,
                WindowsSourceBrowserHost.open(
                    paths,
                    ownerWindow = peer.framePointer,
                    visible = false,
                    resourceDirectory = resources,
                ),
            ).host
            var browserWindow = 0L
            val ownedProcesses = mutableListOf<ProcessHandle>()
            val output = File("build/diagnostics/source-browser/host-shape-$mode-${System.nanoTime()}").absoluteFile
            check(output.mkdirs())
            try {
                val initial = metadata(api, output, "initial", mode)
                browserWindow = initial.number("window")
                assertEquals(browserWindow, initial.number("parent"))
                assertEquals(Pointer.nativeValue(peer.framePointer), initial.number("owner"))
                if (embedded) assertEquals(0, api.sb_test_host_shape_attach(peer.canvasPointer))
                assertEquals(0, api.sb_test_presentation_enable_controller())
                host.navigate("http://127.0.0.1:${server.address.port}/".toHttpUrl())
                withTimeout(10_000) { while (host.state().navigations < 1) delay(10) }
                val browser = ProcessHandle.of(host.state().browserPid).orElseThrow()
                ownedProcesses += browser
                browser.descendants().use { ownedProcesses += it.toList() }
                for ((index, size) in listOf(480 to 300, 620 to 380, 420 to 260).withIndex()) {
                    onEdt {
                        peer.canvas.setBounds(24, 32, size.first, size.second)
                        peer.frame.validate()
                        check(!peer.frame.isVisible && !peer.canvas.isShowing)
                    }
                    if (embedded) {
                        assertEquals(0, api.sb_test_host_shape_sync())
                    } else {
                        assertEquals(0, api.sb_test_host_shape_resize_owned(size.first, size.second))
                    }
                    val state = metadata(api, output, "size-$index", mode)
                    assertEquals(Pointer.nativeValue(peer.framePointer), state.number("owner"))
                    assertEquals(
                        if (embedded) Pointer.nativeValue(peer.canvasPointer) else browserWindow,
                        state.number("parent"),
                    )
                    assertEquals(ProcessHandle.current().pid(), state.number("pid"))
                    if (embedded) assertNotEquals(state.number("staThread"), state.number("parentThread"))
                    assertEquals(0L, state.number("parentVisible"))
                    assertEquals(0L, state.number("windowVisible"))
                    assertEquals(1L, state.number("controllerVisible"))
                    assertEquals(0L, state.number("boundsLeft"))
                    assertEquals(0L, state.number("boundsTop"))
                    assertEquals(state.number("clientWidth"), state.number("boundsWidth"))
                    assertEquals(state.number("clientHeight"), state.number("boundsHeight"))
                    assertTrue(state.number("clientWidth") > 0 && state.number("clientHeight") > 0)
                    assertTrue(state.number("dpi") >= 96)
                    assertTrue(state.getValue("rasterization").jsonPrimitive.double > 0)
                    assertEquals(1.0, state.getValue("zoom").jsonPrimitive.double)
                    val awt = onEdt {
                        "logical=${peer.canvas.width}x${peer.canvas.height} " +
                            "defaultScale=${peer.canvas.graphicsConfiguration.defaultTransform.scaleX}," +
                            peer.canvas.graphicsConfiguration.defaultTransform.scaleY
                    }
                    println("SB01_HOST_SHAPE_AWT mode=$mode index=$index $awt")
                    delay(200)
                    assertRendered(api, output, "size-$index", state)
                }
            } finally {
                host.close()
            }
            withTimeout(5_000) { while (ownedProcesses.any { it.isAlive }) delay(25) }
            assertEquals(0, api.sb_test_host_shape_is_window(Pointer(browserWindow)))
            assertEquals(1, api.sb_test_host_shape_is_window(peer.framePointer))
            assertEquals(1, api.sb_test_host_shape_is_window(peer.canvasPointer))
            FileChannel.open(
                host.profileDirectory.resolve(".mihon-browser.lock").toPath(),
                StandardOpenOption.READ,
                StandardOpenOption.WRITE,
            ).use { channel -> requireNotNull(channel.tryLock()).use { } }
            println(
                "SB01_HOST_SHAPE_CLOSED mode=$mode browserWindow=0 awtPeers=alive ownedProcesses=${ownedProcesses.size} remainingProcesses=0 profileLock=released output=$output",
            )
        } finally {
            server.stop(0)
            val displayable = onEdt {
                peer.frame.dispose()
                peer.frame.isDisplayable to peer.canvas.isDisplayable
            }
            val disposedAt = System.nanoTime()
            assertFalse(displayable.first, "Frame Java peer remains displayable after dispose")
            assertFalse(displayable.second, "Canvas Java peer remains displayable after dispose")
            // JDK 21.0.11+10 AwtObject::Dispose posts WM_AWT_DELETEOBJECT. The toolkit
            // defers deletion until CanBeDeleted(), and the component destructor destroys HWND.
            // Fixed observation bound: 5s / 25ms, matching the existing owned-process close bound.
            var previous: Pair<Int, Int>? = null
            withTimeout(5_000) {
                while (true) {
                    val windows = api.sb_test_host_shape_is_window(peer.framePointer) to
                        api.sb_test_host_shape_is_window(peer.canvasPointer)
                    if (windows != previous) {
                        println(
                            "SB01_HOST_SHAPE_AWT_DISPOSE mode=$mode elapsedAfterDisposeMs=${(System.nanoTime() - disposedAt) / 1_000_000} javaFrameDisplayable=${displayable.first} javaCanvasDisplayable=${displayable.second} frameWindow=${windows.first} canvasWindow=${windows.second}",
                        )
                        previous = windows
                    }
                    if (windows.first == 0 && windows.second == 0) break
                    delay(25)
                }
            }
            assertEquals(0, api.sb_test_host_shape_is_window(peer.framePointer))
            assertEquals(0, api.sb_test_host_shape_is_window(peer.canvasPointer))
        }
    }

    private fun metadata(api: HostShapeFixtureApi, output: File, label: String, mode: String): JsonObject {
        val bytes = ByteArray(16 * 1024)
        val count = api.sb_test_host_shape_metadata(bytes, bytes.size)
        assertTrue(count > 0, "Host-shape metadata failed: $count")
        val json = bytes.decodeToString(0, count, throwOnInvalidSequence = true)
        output.resolve("$label.json").writeText(json, Charsets.UTF_8)
        println("SB01_HOST_SHAPE mode=$mode phase=$label metadata=$json")
        return Json.parseToJsonElement(json).jsonObject
    }

    private fun assertRendered(api: HostShapeFixtureApi, output: File, label: String, state: JsonObject) {
        val bytes = ByteArray(8 * 1024 * 1024)
        val count = api.sb_test_presentation_preview(bytes, bytes.size)
        assertTrue(count > 0, "Internal rendering failed at $label: $count")
        val png = bytes.copyOf(count)
        output.resolve("$label.png").writeBytes(png)
        val image = requireNotNull(ImageIO.read(ByteArrayInputStream(png)))
        // Frozen before this experiment: the existing 150% presentation probe recorded
        // 938x664 controller bounds and a 939x665 PNG. Allow only that one-pixel raster rounding;
        // native bounds/client equality and quadrant colors remain exact above/below.
        assertTrue(abs(state.number("boundsWidth") - image.width) <= 1, "Preview width exceeds one-pixel DPI rounding")
        assertTrue(
            abs(state.number("boundsHeight") - image.height) <= 1,
            "Preview height exceeds one-pixel DPI rounding",
        )
        val actual = listOf(
            image.getRGB(image.width / 4, image.height / 4),
            image.getRGB(image.width * 3 / 4, image.height / 4),
            image.getRGB(image.width / 4, image.height * 3 / 4),
            image.getRGB(image.width * 3 / 4, image.height * 3 / 4),
        ).map { it and 0xffffff }
        val expected = listOf(0xe02030, 0x20b040, 0x2050e0, 0xe0c020)
        expected.zip(actual).forEach { (wanted, pixel) ->
            assertTrue(
                listOf(0, 8, 16).all { shift -> abs(((pixel shr shift) and 255) - ((wanted shr shift) and 255)) <= 4 },
                "Rendered quadrant mismatch at $label: expected=$expected actual=$actual",
            )
        }
    }

    private fun JsonObject.number(key: String): Long = getValue(key).jsonPrimitive.long

    private fun <T> onEdt(action: () -> T): T {
        check(!EventQueue.isDispatchThread())
        val task = FutureTask(action)
        EventQueue.invokeAndWait(task)
        return task.get()
    }

    private data class AwtPeer(
        val frame: Frame,
        val canvas: Canvas,
        val framePointer: Pointer,
        val canvasPointer: Pointer,
    )
}

@Suppress("ktlint:standard:function-naming")
private interface HostShapeFixtureApi : Library {
    fun sb_test_host_shape_attach(canvas: Pointer): Int
    fun sb_test_host_shape_sync(): Int
    fun sb_test_host_shape_resize_owned(width: Int, height: Int): Int
    fun sb_test_host_shape_metadata(output: ByteArray, capacity: Int): Int
    fun sb_test_host_shape_is_window(window: Pointer): Int
    fun sb_test_presentation_enable_controller(): Int
    fun sb_test_presentation_preview(output: ByteArray, capacity: Int): Int
}
