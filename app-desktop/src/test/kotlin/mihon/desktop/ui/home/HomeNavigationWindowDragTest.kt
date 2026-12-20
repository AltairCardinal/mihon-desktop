package mihon.desktop.ui.home

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.awt.ComposeWindow
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mihon.desktop.DesktopUiDependencies
import mihon.desktop.LocalDesktopUiDependencies
import mihon.desktop.di.inMemoryDesktopPreferenceStore
import mihon.desktop.di.initDesktopDIForTest
import mihon.desktop.ui.library.LibraryTab
import mihon.desktop.ui.more.MoreTab
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.awt.Point
import java.awt.event.MouseEvent
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.FutureTask
import javax.swing.SwingUtilities
import kotlin.math.roundToInt

@Tag("native-window")
@OptIn(ExperimentalComposeUiApi::class)
class HomeNavigationWindowDragTest {
    @Test
    fun compactBar(@TempDir root: File) = checkNavigation(root, 420, "desktop-root-bar")

    @Test
    fun expandedRail(@TempDir root: File) = checkNavigation(root, 1000, "desktop-root-rail")

    private fun checkNavigation(root: File, width: Int, container: String) = runBlocking {
        val context = initDesktopDIForTest(root, inMemoryDesktopPreferenceStore(), startDownloadWorker = false)
        val selections = mutableListOf<String>()
        val window = edt { ComposeWindow() }
        try {
            edt {
                window.focusableWindowState = false
                window.isAutoRequestFocus = false
                window.setBounds(-20_000, -20_000, width, 800)
                window.setContent {
                    CompositionLocalProvider(LocalDesktopUiDependencies provides DesktopUiDependencies.fromInjekt()) {
                        MaterialTheme {
                            HomeNavigationHost(LibraryTab, { selections.add(it.key) }, true, 0) {}
                        }
                    }
                }
                window.isVisible = true
            }
            withTimeout(10_000) {
                while (!edt { window.node(container) != null }) delay(20)
            }
            edt {
                val center = requireNotNull(window.node("desktop-root-${MoreTab.key}")).boundsInRoot.center
                val scale = window.graphicsConfiguration.defaultTransform.scaleX
                val x = (center.x / scale).roundToInt()
                val y = (center.y / scale).roundToInt()
                val origin = window.location
                fun send(id: Int, dx: Int = 0, dy: Int = 0, at: Point = Point(x, y)) {
                    val target = SwingUtilities.getDeepestComponentAt(window.contentPane, at.x, at.y)
                    val screen = Point(at).also { SwingUtilities.convertPointToScreen(it, window.contentPane) }
                    screen.translate(origin.x - window.x, origin.y - window.y)
                    val point = Point(screen.x + dx, screen.y + dy)
                    val local = Point(point).also { SwingUtilities.convertPointFromScreen(it, target) }
                    val mask = if (id == MouseEvent.MOUSE_RELEASED) 0 else MouseEvent.BUTTON1_DOWN_MASK
                    val button = if (id == MouseEvent.MOUSE_DRAGGED) MouseEvent.NOBUTTON else MouseEvent.BUTTON1
                    target.dispatchEvent(
                        MouseEvent(
                            target, id, System.currentTimeMillis(), mask, local.x, local.y,
                            point.x, point.y, 1, false, button,
                        ),
                    )
                }
                send(MouseEvent.MOUSE_PRESSED)
                send(MouseEvent.MOUSE_RELEASED)
                assertEquals(listOf(MoreTab.key), selections)
                assertEquals(origin, window.location)
                val content = Point(width / 2, 200)
                send(MouseEvent.MOUSE_PRESSED, at = content)
                send(MouseEvent.MOUSE_DRAGGED, 30, 40, content)
                send(MouseEvent.MOUSE_RELEASED, 30, 40, content)
                assertEquals(origin, window.location)
                send(MouseEvent.MOUSE_PRESSED)
                send(MouseEvent.MOUSE_DRAGGED, 20, 20)
                send(MouseEvent.MOUSE_DRAGGED, 30, 40)
                send(MouseEvent.MOUSE_RELEASED, 30, 40)
                assertEquals(Point(origin.x + 30, origin.y + 40), window.location)
                assertEquals(listOf(MoreTab.key), selections)
                if (container == "desktop-root-rail") {
                    val blank = Point(x, 50)
                    send(MouseEvent.MOUSE_PRESSED, 30, 40, blank)
                    send(MouseEvent.MOUSE_DRAGGED, 0, 0, blank)
                    send(MouseEvent.MOUSE_RELEASED, 0, 0, blank)
                    assertEquals(origin, window.location)
                }
            }
        } finally {
            edt { window.dispose() }
            context.closeAndJoin()
        }
    }

    private fun ComposeWindow.node(tag: String): SemanticsNode? {
        fun flatten(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::flatten)
        return semanticsOwners.flatMap { flatten(it.rootSemanticsNode) }.singleOrNull {
            it.config.getOrNull(SemanticsProperties.TestTag) == tag
        }
    }

    private fun <T> edt(action: () -> T): T {
        val task = FutureTask(Callable(action))
        SwingUtilities.invokeAndWait(task)
        return task.get()
    }
}
