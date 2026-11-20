package mihon.desktop.network

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.awt.ComposeWindow
import androidx.compose.ui.window.launchApplication
import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mihon.desktop.DesktopUiDependencies
import mihon.desktop.LocalDesktopUiDependencies
import mihon.desktop.di.inMemoryDesktopPreferenceStore
import mihon.desktop.di.initDesktopDIForTest
import mihon.desktop.platform.DesktopPlatformPaths
import mihon.desktop.platform.browser.DesktopSourceBrowserSession
import mihon.desktop.ui.browser.DesktopSourceBrowserWindow
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.Isolated
import java.awt.Canvas
import java.awt.Component
import java.awt.Container
import java.awt.Window
import java.awt.event.ComponentEvent
import java.awt.event.FocusEvent
import java.awt.event.WindowEvent
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.FutureTask
import javax.swing.SwingUtilities

/** Controlled delivery to registered listeners on hidden real peers; never manufactures OS/AWT focus ownership. */
@Tag("native-window")
@Isolated
class WindowsSourceBrowserFocusIntentComposeNativeTest {
    @Test
    fun `real Canvas and owner callbacks revoke native focus intent before leaving the browser`(@TempDir root: File) =
        runBlocking {
            val context = initDesktopDIForTest(root.resolve("di"), inMemoryDesktopPreferenceStore())
            val fixture = SourceBrowserInputFixture()
            val resources = File(checkNotNull(System.getProperty("mihon.sourceBrowser.testFixtures.dir")), "browser")
            val api = Native.load(
                resources.resolve("mihon-source-browser.dll").absolutePath,
                ComposeIntentProbe::class.java,
            )
            val paths = DesktopPlatformPaths.resolve(
                "Windows",
                root.resolve("profile").path,
                mapOf("APPDATA" to root.path, "LOCALAPPDATA" to root.path),
            )
            val returning = CompletableDeferred<Unit>()
            val allowReturn = CompletableDeferred<Unit>()
            val session = DesktopSourceBrowserSession.createWindowsFixture(paths, fixture.url.toHttpUrl(), resources) {
                returning.complete(Unit)
                allowReturn.await()
            }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val dependencies = DesktopUiDependencies.fromInjekt()
            val app = scope.launchApplication {
                CompositionLocalProvider(LocalDesktopUiDependencies provides dependencies) {
                    DesktopSourceBrowserWindow(session, visible = false) { exitApplication() }
                }
            }
            try {
                withTimeout(20_000) {
                    while (session.state.value.phase != DesktopSourceBrowserSession.Phase.Ready) delay(10)
                }
                val window = edt {
                    Window.getWindows().filterIsInstance<ComposeWindow>().single {
                        it.isDisplayable && it.title.endsWith(session.displayHost)
                    }
                }
                val canvas = edt {
                    descendants(window).filterIsInstance<Canvas>().single {
                        it.javaClass.simpleName ==
                            "BrowserCanvasPeer"
                    }
                }
                val parent = edt { Native.getComponentPointer(canvas) }
                val handle = api.sb_test_focus_intent_host()
                assertTrue(handle != 0L)
                fun assertRevoked(label: String, action: () -> Unit) {
                    val token = api.sb_focus_intent(handle, parent, 1)
                    assertTrue(token != 0L, "$label must begin with an actual native intent")
                    edt(action)
                    assertEquals(
                        2,
                        api.sb_focus_with_intent(handle, parent, token, 1),
                        "$label must expire the intent, rather than merely reach the hidden-window guard",
                    )
                }
                assertRevoked("Canvas focusLost") {
                    val event = FocusEvent(canvas, FocusEvent.FOCUS_LOST)
                    canvas.focusListeners.forEach { it.focusLost(event) }
                }
                assertRevoked("owner windowLostFocus") {
                    val event = WindowEvent(window, WindowEvent.WINDOW_LOST_FOCUS)
                    window.windowFocusListeners.forEach { it.windowLostFocus(event) }
                }
                assertRevoked("owner windowDeactivated") {
                    val event = WindowEvent(window, WindowEvent.WINDOW_DEACTIVATED)
                    window.windowListeners.forEach { it.windowDeactivated(event) }
                }
                assertRevoked("Canvas componentHidden") {
                    val event = ComponentEvent(canvas, ComponentEvent.COMPONENT_HIDDEN)
                    canvas.componentListeners.forEach { it.componentHidden(event) }
                }
                assertRevoked("returnToApp") { session.returnToApp() }
                withTimeout(5_000) { returning.await() }
            } finally {
                allowReturn.complete(Unit)
                withTimeout(35_000) { session.closeAndJoin() }
                withTimeout(10_000) { app.join() }
                scope.cancel()
                fixture.close()
                context.closeAndJoin()
            }
        }

    private fun descendants(component: Component): List<Component> = listOf(component) +
        if (component is Container) component.components.flatMap(::descendants) else emptyList()

    private fun <T> edt(action: () -> T): T {
        val task = FutureTask(Callable(action))
        SwingUtilities.invokeAndWait(task)
        return task.get()
    }
}

@Suppress("ktlint:standard:function-naming")
private interface ComposeIntentProbe : Library {
    fun sb_test_focus_intent_host(): Long
    fun sb_focus_intent(handle: Long, parent: Pointer, active: Int): Long
    fun sb_focus_with_intent(handle: Long, parent: Pointer, token: Long, reason: Int): Int
}
