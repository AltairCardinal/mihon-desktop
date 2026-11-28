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
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import tachiyomi.i18n.session.SourceSessionMR
import java.awt.Window
import java.util.concurrent.Callable
import java.util.concurrent.FutureTask
import java.util.concurrent.atomic.AtomicInteger
import javax.swing.JPanel
import javax.swing.SwingUtilities

/** Real Compose controls with controlled ports; this does not claim native Cookie/backend coverage. */
@Tag("native-window")
@OptIn(ExperimentalComposeUiApi::class)
class SourceBrowserWindowActionsNativeTest {
    @Test
    fun `production browser window displays typed feedback and a losing cancel retains its window`() = runBlocking {
        val state = MutableStateFlow(DesktopSourceBrowserSession.State(DesktopSourceBrowserSession.Phase.Ready))
        val host = "browser-controls-${System.nanoTime()}.invalid"
        val session = mockk<DesktopSourceBrowserSession>(relaxed = true) {
            every { this@mockk.state } returns state
            every { displayHost } returns host
            every { createPanel() } answers { JPanel() }
        }
        val cancellations = AtomicInteger()
        val feedback =
            MutableStateFlow<DesktopSourceBrowserFailure?>(DesktopSourceBrowserFailure.NetworkContextUnsupported)
        val controller = mockk<DesktopSourceBrowserController>(relaxed = true) {
            every { clearing } returns MutableStateFlow(false)
            every { clearCanDismiss } returns MutableStateFlow(false)
            every { this@mockk.feedback } returns feedback
            every { cancel() } answers {
                cancellations.incrementAndGet()
                false
            }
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
                    found =
                        edt {
                            Window.getWindows().filterIsInstance<ComposeWindow>().singleOrNull {
                                it.isDisplayable &&
                                    it.title.endsWith(host)
                            }
                        }
                    if (found == null) delay(10)
                }
                found
            }
            edt {
                val nodes = nodes(window)
                val text = nodes.flatMap {
                    if (it.config.contains(
                            SemanticsProperties.Text,
                        )
                    ) {
                        it.config[SemanticsProperties.Text]
                    } else {
                        emptyList()
                    }
                }.joinToString { it.text }
                val cancel = nodes.firstOrNull {
                    it.config.getOrElse(SemanticsProperties.TestTag) { "" } ==
                        "source-browser-cancel"
                }
                assertAll(
                    { assertTrue(text.contains(SourceSessionMR.strings.desktop_source_browser_network_unsupported.localized())) },
                    {
                        assertNotNull(cancel, "The production browser toolbar must expose cancellation")
                        assertTrue(checkNotNull(checkNotNull(cancel).config[SemanticsActions.OnClick].action).invoke())
                        assertEquals(1, cancellations.get())
                        assertTrue(window.isDisplayable, "A failed cancellation cannot unmount a claimed operation")
                        verify(exactly = 0) { session.returnToApp() }
                    },
                )
            }
        } finally {
            state.value = DesktopSourceBrowserSession.State(DesktopSourceBrowserSession.Phase.Closed)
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
