package mihon.desktop.ui.home

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.NavigationBarDefaults
import androidx.compose.material3.NavigationRailDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.contentColorFor
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import java.awt.Frame
import java.awt.dnd.DragSource
import java.awt.event.MouseEvent
import javax.swing.SwingUtilities
import kotlin.math.abs

/** Desktop adapter of presentation-core's Android-only navigation containers. */
@Composable
internal fun DesktopNavigationBar(modifier: Modifier, content: @Composable RowScope.() -> Unit) {
    val color = NavigationBarDefaults.containerColor
    Surface(
        modifier = modifier.dragNavigationWindow(),
        color = color,
        contentColor = contentColorFor(color),
        tonalElevation = NavigationBarDefaults.Elevation,
    ) {
        Row(
            Modifier.fillMaxWidth().windowInsetsPadding(NavigationBarDefaults.windowInsets).height(80.dp).selectableGroup(),
            content = content,
        )
    }
}

@Composable
internal fun DesktopNavigationRail(modifier: Modifier, content: @Composable ColumnScope.() -> Unit) {
    val color = NavigationRailDefaults.ContainerColor
    Surface(
        modifier = modifier.dragNavigationWindow(),
        color = color,
        contentColor = contentColorFor(color),
        tonalElevation = 3.dp,
    ) {
        Column(
            Modifier.fillMaxHeight().windowInsetsPadding(NavigationRailDefaults.windowInsets).widthIn(min = 80.dp)
                .padding(vertical = 4.dp).selectableGroup(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterVertically),
            content = content,
        )
    }
}

@OptIn(ExperimentalComposeUiApi::class)
private fun Modifier.dragNavigationWindow(): Modifier = pointerInput(Unit) {
    awaitPointerEventScope {
        while (true) {
            val press = awaitPointerEvent(PointerEventPass.Initial).nativeEvent as? MouseEvent ?: continue
            if (press.id != MouseEvent.MOUSE_PRESSED || press.button != MouseEvent.BUTTON1) continue
            val frame = SwingUtilities.getWindowAncestor(press.component) as? Frame ?: continue
            if (frame.extendedState != Frame.NORMAL || frame.graphicsConfiguration.device.fullScreenWindow === frame) {
                continue
            }

            // Local coordinates move with the frame. Keep both origins in AWT screen coordinates.
            val origin = frame.location
            val start = press.locationOnScreen
            val threshold = DragSource.getDragThreshold()
            var dragging = false
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val mouse = event.nativeEvent as? MouseEvent ?: break
                if (mouse.id == MouseEvent.MOUSE_RELEASED && mouse.button == MouseEvent.BUTTON1) {
                    if (dragging) event.changes.forEach { it.consume() }
                    break
                }
                if (mouse.modifiersEx and MouseEvent.BUTTON1_DOWN_MASK == 0) break
                if (mouse.id != MouseEvent.MOUSE_DRAGGED) continue
                val dx = mouse.xOnScreen - start.x
                val dy = mouse.yOnScreen - start.y
                if (!dragging && maxOf(abs(dx), abs(dy)) < threshold) continue
                dragging = true
                event.changes.forEach { it.consume() }
                frame.setLocation(origin.x + dx, origin.y + dy)
            }
        }
    }
}
