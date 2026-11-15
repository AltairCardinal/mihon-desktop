package mihon.desktop.network

import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import mihon.desktop.platform.DesktopPlatformPaths
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.awt.Canvas
import java.awt.EventQueue
import java.awt.Frame
import java.io.File
import java.nio.file.Path
import java.util.concurrent.FutureTask

/** Actual hidden AWT peers: attachment/geometry and focus refusal, without activating the desktop. */
@Tag("native-window")
class WindowsSourceBrowserAttachmentNativeTest {
    @Test
    fun `production port attaches and syncs actual Canvas without owning its lifetime`(
        @TempDir root: Path,
    ) = runBlocking {
        val resources = File(checkNotNull(System.getProperty("mihon.sourceBrowser.testFixtures.dir")), "browser")
        val api = Native.load(resources.resolve("mihon-source-browser.dll").absolutePath, AttachmentProbe::class.java)
        val peer = onEdt {
            val frame = Frame("SB01 hidden production attachment")
            frame.layout = null
            val canvas = Canvas()
            canvas.setBounds(16, 24, 480, 300)
            frame.add(canvas)
            frame.setSize(720, 520)
            frame.addNotify()
            Triple(frame, canvas, Native.getComponentPointer(canvas))
        }
        try {
            val paths = DesktopPlatformPaths.resolve(
                "Windows",
                root.toString(),
                mapOf("APPDATA" to root.toString(), "LOCALAPPDATA" to root.toString()),
            )
            val host = assertInstanceOf(
                WindowsSourceBrowserHost.OpenResult.Opened::class.java,
                WindowsSourceBrowserHost.open(paths, visible = false, resourceDirectory = resources),
            ).host
            try {
                assertEquals(0, api.sb_test_attachment_exit(1), "owned anchor must keep default focus traversal")
                assertEquals(0L, host.state().focusExitSerial)
                host.attachTo(peer.third)
                val initial = metadata(api)
                assertEquals(Pointer.nativeValue(peer.third), initial.getValue("parent").jsonPrimitive.long)
                assertEquals(0L, initial.getValue("controllerVisible").jsonPrimitive.long)
                assertEquals(0, api.sb_test_attachment_resize_anchor())
                val afterAnchorResize = metadata(api)
                assertEquals(afterAnchorResize.getValue("clientWidth"), afterAnchorResize.getValue("boundsWidth"))
                assertEquals(afterAnchorResize.getValue("clientHeight"), afterAnchorResize.getValue("boundsHeight"))
                for ((index, direction) in listOf(1, 2, 1).withIndex()) {
                    assertEquals(1, api.sb_test_attachment_exit(direction), "attached exit must be handed to its owner")
                    assertEquals(index + 1L, host.state().focusExitSerial)
                    assertEquals(direction, host.state().focusExitDirection)
                }
                assertEquals(0, api.sb_test_attachment_exit(0))
                assertEquals(0, api.sb_test_attachment_exit(99))
                assertEquals(3L, host.state().focusExitSerial)
                assertEquals(0, api.sb_test_attachment_observer(1))
                try {
                    for ((width, height) in listOf(480 to 300, 620 to 380, 420 to 260)) {
                        onEdt { peer.second.setSize(width, height) }
                        host.attachTo(peer.third)
                        val state = metadata(api)
                        assertEquals(Pointer.nativeValue(peer.third), state.getValue("parent").jsonPrimitive.long)
                        assertEquals(state.getValue("clientWidth"), state.getValue("boundsWidth"))
                        assertEquals(state.getValue("clientHeight"), state.getValue("boundsHeight"))
                        for (reason in WindowsSourceBrowserHost.FocusReason.entries) {
                            assertFalse(
                                host.requestFocus(reason),
                            )
                        }
                    }
                } finally {
                    assertEquals(
                        0,
                        api.sb_test_attachment_observer(0),
                        "same-parent sync must neither reparent nor focus",
                    )
                }
                assertThrows(IllegalStateException::class.java) { runBlocking { host.attachTo(Pointer(1)) } }
            } finally {
                host.close()
            }
            assertEquals(1, api.sb_test_host_shape_is_window(peer.third), "close must not destroy the caller's peer")
            assertEquals(-1, api.sb_test_attachment_exit(1), "close must remove the callback's host ownership")
            assertThrows(IllegalStateException::class.java) { runBlocking { host.attachTo(peer.third) } }
            assertThrows(IllegalStateException::class.java) { runBlocking { host.requestFocus() } }
        } finally {
            onEdt { peer.first.dispose() }
        }
        Unit
    }

    private fun metadata(api: AttachmentProbe) = ByteArray(16 * 1024).let { bytes ->
        val count = api.sb_test_host_shape_metadata(bytes, bytes.size)
        check(count > 0) { "Actual COM metadata unavailable: $count" }
        val json = bytes.decodeToString(0, count)
        println("SB01_PRODUCTION_ATTACHMENT $json")
        Json.parseToJsonElement(json).jsonObject
    }

    private fun <T> onEdt(action: () -> T): T {
        check(!EventQueue.isDispatchThread())
        val task = FutureTask(action)
        EventQueue.invokeAndWait(task)
        return task.get()
    }
}

@Suppress("ktlint:standard:function-naming")
private interface AttachmentProbe : Library {
    fun sb_test_attachment_observer(install: Int): Int
    fun sb_test_attachment_resize_anchor(): Int
    fun sb_test_attachment_exit(reason: Int): Int
    fun sb_test_host_shape_metadata(output: ByteArray, capacity: Int): Int
    fun sb_test_host_shape_is_window(window: Pointer): Int
}
