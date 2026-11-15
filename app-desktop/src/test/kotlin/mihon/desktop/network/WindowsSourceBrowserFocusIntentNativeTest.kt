package mihon.desktop.network

import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.NativeLibrary
import com.sun.jna.Pointer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mihon.desktop.platform.DesktopPlatformPaths
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.awt.Canvas
import java.awt.EventQueue
import java.awt.Frame
import java.io.File
import java.nio.file.Path
import java.util.concurrent.FutureTask

/** Hidden real peers prove ticket/queue refusal, never visible OS focus admission. */
@Tag("native-window")
class WindowsSourceBrowserFocusIntentNativeTest {
    @Test
    fun `a queued focus request rejects an intent revoked while STA is paused`(@TempDir root: Path) = runBlocking {
        val resources = File(checkNotNull(System.getProperty("mihon.sourceBrowser.testFixtures.dir")), "browser")
        val api = Native.load(resources.resolve("mihon-source-browser.dll").absolutePath, FocusIntentProbe::class.java)
        val production = NativeLibrary.getInstance(
            File(
                checkNotNull(System.getProperty("mihon.sourceBrowser.resources.dir")),
                "mihon-source-browser.dll",
            ).absolutePath,
        )
        for (entry in listOf("host", "pause", "pending")) {
            assertThrows(UnsatisfiedLinkError::class.java) { production.getFunction("sb_test_focus_intent_$entry") }
        }
        val peer = onEdt {
            val frame = Frame("SB01 hidden focus intent")
            frame.layout = null
            val canvas = Canvas()
            canvas.setBounds(0, 0, 480, 300)
            val other = Canvas()
            other.setBounds(0, 310, 480, 100)
            frame.add(canvas)
            frame.add(other)
            frame.setSize(640, 480)
            frame.addNotify()
            Triple(frame, Native.getComponentPointer(canvas), Native.getComponentPointer(other))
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
                host.attachTo(peer.second)
                val id = api.sb_test_focus_intent_host()
                assertTrue(id > 0)
                assertEquals(0, api.sb_test_attachment_observer(1))
                try {
                    val initial = onEdt { host.grantFocusIntent(peer.second) }
                    assertTrue(initial > 0)
                    assertEquals(2, api.sb_focus_with_intent(id, peer.second, 0, 1))
                    assertEquals(2, api.sb_focus_with_intent(id, peer.third, initial, 1))
                    assertEquals(
                        0,
                        api.sb_focus_with_intent(id, peer.second, initial, 1),
                        "valid ticket retains hidden guard",
                    )
                    assertFalse(host.requestFocusIntent(peer.second, initial))
                    assertFalse(host.requestFocus())
                    val ticket = onEdt { host.grantFocusIntent(peer.second) }
                    assertTrue(ticket > 0)
                    assertTrue(ticket != initial)
                    assertEquals(
                        2,
                        api.sb_focus_with_intent(id, peer.second, initial, 1),
                        "regrant expires old generation",
                    )
                    host.attachTo(peer.second)
                    assertEquals(
                        0,
                        api.sb_focus_with_intent(id, peer.second, ticket, 1),
                        "same-parent geometry keeps intent",
                    )
                    assertEquals(0, api.sb_test_focus_intent_pause(1))
                    val request = async(Dispatchers.IO) { api.sb_focus_with_intent(id, peer.second, ticket, 1) }
                    val monitoredRequest = async(Dispatchers.IO) { host.requestFocusIntent(peer.second, ticket) }
                    try {
                        withTimeout(5_000) { while (api.sb_test_focus_intent_pending() < 2) delay(5) }
                        // Both requests are in the actual native queue. The Host request
                        // holds its operation monitor while waiting for the blocked STA.
                        val revoked = async(Dispatchers.IO) { onEdt { host.revokeFocusIntent(peer.second) } }
                        withTimeout(2_000) { revoked.await() }
                    } finally {
                        assertEquals(0, api.sb_test_focus_intent_pause(0))
                    }
                    assertEquals(2, request.await(), "ExpiredIntent must be reported before hidden-window refusal")
                    assertFalse(monitoredRequest.await(), "EDT revoke must bypass the occupied Host operation monitor")
                } finally {
                    assertEquals(0, api.sb_test_attachment_observer(0), "stale request must never call real MoveFocus")
                }
                val beforeReparent = onEdt { host.grantFocusIntent(peer.second) }
                host.attachTo(peer.third)
                assertEquals(2, api.sb_focus_with_intent(id, peer.second, beforeReparent, 1))
                assertEquals(0L, onEdt { host.grantFocusIntent(peer.second) })
                val otherTicket = onEdt { host.grantFocusIntent(peer.third) }
                assertTrue(otherTicket > 0)
                assertEquals(0, api.sb_focus_with_intent(id, peer.third, otherTicket, 1))
                host.attachTo(peer.second)
                assertEquals(2, api.sb_focus_with_intent(id, peer.third, otherTicket, 1))
                assertEquals(
                    2,
                    api.sb_focus_with_intent(id, peer.second, beforeReparent, 1),
                    "reattach cannot revive old ticket",
                )
                val beforeFailure = onEdt { host.grantFocusIntent(peer.second) }
                assertThrows(IllegalStateException::class.java) { runBlocking { host.attachTo(Pointer(1)) } }
                assertEquals(
                    2,
                    api.sb_focus_with_intent(id, peer.second, beforeFailure, 1),
                    "failed attach expires intent",
                )
                host.close()
                assertEquals(0L, onEdt { host.grantFocusIntent(peer.second) })
                assertEquals(0L, api.sb_focus_intent(id, peer.second, 1))
                assertTrue(api.sb_focus_with_intent(id, peer.second, beforeFailure, 1) < 0)
            } finally {
                host.close()
            }
        } finally {
            onEdt { peer.first.dispose() }
        }
    }

    private fun <T> onEdt(action: () -> T): T {
        check(!EventQueue.isDispatchThread())
        val task = FutureTask(action)
        EventQueue.invokeAndWait(task)
        return task.get()
    }
}

@Suppress("ktlint:standard:function-naming")
private interface FocusIntentProbe : Library {
    fun sb_focus_intent(id: Long, parent: Pointer, active: Int): Long
    fun sb_focus_with_intent(id: Long, parent: Pointer, token: Long, reason: Int): Int
    fun sb_test_focus_intent_host(): Long
    fun sb_test_focus_intent_pause(pause: Int): Int
    fun sb_test_focus_intent_pending(): Int
    fun sb_test_attachment_observer(install: Int): Int
}
