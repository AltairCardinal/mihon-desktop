package mihon.desktop.network

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.awt.ComposeWindow
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.window.launchApplication
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mihon.desktop.DesktopUiDependencies
import mihon.desktop.LocalDesktopUiDependencies
import mihon.desktop.di.inMemoryDesktopPreferenceStore
import mihon.desktop.platform.browser.DesktopSourceBrowserController
import mihon.desktop.platform.browser.DesktopSourceBrowserFailure
import mihon.desktop.platform.browser.DesktopSourceBrowserSession
import mihon.desktop.settings.DesktopAppPreferences
import mihon.desktop.ui.browser.DesktopSourceBrowserWindow
import org.junit.jupiter.api.Assertions.assertAll
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.awt.Window
import java.util.concurrent.Callable
import java.util.concurrent.FutureTask
import javax.swing.JPanel
import javax.swing.SwingUtilities

/** Actual production window events; native history and clearing use separate real-engine contracts. */
@Tag("native-window")
@OptIn(ExperimentalComposeUiApi::class)
class SourceBrowserNavigationControlsNativeTest {
    @Test
    fun `browser toolbar exposes back and confirmed site cookie clearing`() = runBlocking {
        val phase = MutableStateFlow(DesktopSourceBrowserSession.State(DesktopSourceBrowserSession.Phase.Ready))
        val host = "navigation-controls-${System.nanoTime()}.invalid"
        val session = mockk<DesktopSourceBrowserSession>(relaxed = true) {
            every { state } returns phase
            every { displayHost } returns host
            every { createPanel() } answers { JPanel() }
        }
        val controller = mockk<DesktopSourceBrowserController>(relaxed = true) {
            every { clearing } returns MutableStateFlow(false)
            every { clearCanDismiss } returns MutableStateFlow(false)
            every { feedback } returns MutableStateFlow<DesktopSourceBrowserFailure?>(null)
        }
        val dependencies = mockk<DesktopUiDependencies>(relaxed = true) {
            every { appPreferences } returns DesktopAppPreferences(inMemoryDesktopPreferenceStore())
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val app = scope.launchApplication {
            CompositionLocalProvider(LocalDesktopUiDependencies provides dependencies) {
                DesktopSourceBrowserWindow(session, visible = false, controller = controller) { exitApplication() }
            }
        }
        try {
            val window = withTimeout(10_000) {
                var found: ComposeWindow? = null
                while (found == null) {
                    found = edt {
                        Window.getWindows().filterIsInstance<ComposeWindow>().singleOrNull {
                            it.isDisplayable && it.title.endsWith(host)
                        }
                    }
                    if (found == null) delay(10)
                }
                found
            }
            edt {
                val back = nodes(window).firstOrNull {
                    it.config.getOrElse(SemanticsProperties.TestTag) { "" } == "source-browser-back"
                }
                val clear = nodes(window).firstOrNull {
                    it.config.getOrElse(SemanticsProperties.TestTag) { "" } == "source-browser-clear"
                }
                assertAll(
                    {
                        assertNotNull(back, "The real browser toolbar must provide webpage history back")
                        assertTrue(checkNotNull(checkNotNull(back).config[SemanticsActions.OnClick].action).invoke())
                        verify(exactly = 1) { session.backOrReturn() }
                    },
                    { assertNotNull(clear, "Site cookie clearing must have a confirmation entry") },
                )
            }
        } finally {
            phase.value = DesktopSourceBrowserSession.State(DesktopSourceBrowserSession.Phase.Closed)
            try {
                withTimeout(10_000) { app.join() }
            } finally {
                scope.cancel()
            }
        }
    }

    private fun nodes(window: ComposeWindow): List<SemanticsNode> {
        fun flatten(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::flatten)
        return window.semanticsOwners.flatMap { flatten(it.rootSemanticsNode) }
    }

    private fun <T> edt(action: () -> T): T {
        val task = FutureTask(Callable(action))
        SwingUtilities.invokeAndWait(task)
        return task.get()
    }
}
