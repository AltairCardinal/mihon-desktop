package mihon.desktop.ui.browser

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.rememberWindowState
import mihon.desktop.platform.browser.DesktopSourceBrowserController
import mihon.desktop.platform.browser.DesktopSourceBrowserFailure
import mihon.desktop.platform.browser.SourceBrowserCanvas
import mihon.desktop.platform.browser.WindowsSourceBrowserSession
import mihon.desktop.ui.theme.DesktopTheme
import tachiyomi.i18n.MR

/** The owner keeps this composition mounted until Closed, and awaits closeAndJoin before external unmount. */
@Composable
fun DesktopSourceBrowserWindow(
    session: WindowsSourceBrowserSession,
    visible: Boolean = true,
    controller: DesktopSourceBrowserController? = null,
    windowBinding: @Composable (java.awt.Window) -> Unit = {},
    onClosed: () -> Unit,
) {
    val state by session.state.collectAsState()
    val controllerFailure = controller?.feedback?.collectAsState()?.value
    val toolbarFocus = remember { FocusRequester() }
    val contentFocus = remember { FocusRequester() }
    if (state.phase == WindowsSourceBrowserSession.Phase.Closed) {
        LaunchedEffect(session) { onClosed() }
        return
    }
    Window(
        onCloseRequest = session::returnToApp,
        title = "${MR.strings.desktop_source_browser_title.localized()} — ${session.displayHost}",
        visible = visible,
        state = rememberWindowState(width = 960.dp, height = 720.dp),
        onPreviewKeyEvent = { event ->
            if (event.key == Key.Escape && event.type == KeyEventType.KeyDown) {
                session.returnToApp()
                true
            } else {
                false
            }
        },
    ) {
        windowBinding(window)
        LaunchedEffect(state.focusExitSerial) {
            if (state.focusExitSerial > 0) {
                session.focusToolbar(state.focusExitDirection) {
                    if (state.focusExitDirection == 1) contentFocus.requestFocus() else toolbarFocus.requestFocus()
                }
            }
        }
        DesktopTheme {
            Surface(Modifier.fillMaxSize()) {
                Column {
                    val busy = state.phase == WindowsSourceBrowserSession.Phase.Returning
                    Row(Modifier.fillMaxWidth().padding(8.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(
                            session.displayHost,
                            modifier = Modifier.weight(1f),
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        TextButton(
                            onClick = session::focusPage,
                            enabled = state.phase == WindowsSourceBrowserSession.Phase.Ready,
                            modifier = Modifier.focusRequester(contentFocus).testTag("source-browser-content"),
                        ) { Text(MR.strings.desktop_source_browser_focus_content.localized()) }
                        TextButton(
                            onClick = session::returnToApp,
                            enabled = !busy,
                            modifier = Modifier.focusRequester(toolbarFocus).testTag("source-browser-return"),
                        ) { Text(MR.strings.desktop_source_browser_return.localized()) }
                        if (controller != null) {
                            TextButton(
                                onClick = { controller.cancel() },
                                modifier = Modifier.testTag("source-browser-cancel"),
                            ) { Text(MR.strings.action_cancel.localized()) }
                        }
                    }
                    if (state.phase == WindowsSourceBrowserSession.Phase.Opening || busy) {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                        Text(MR.strings.loading.localized(), Modifier.padding(8.dp))
                    }
                    if (state.failure != null || controllerFailure != null) {
                        Text(
                            when (controllerFailure) {
                                DesktopSourceBrowserFailure.NetworkContextUnsupported ->
                                    MR.strings.desktop_source_browser_network_unsupported.localized()
                                DesktopSourceBrowserFailure.RuntimeMissing ->
                                    MR.strings.desktop_source_browser_runtime_missing.localized()
                                else -> when (state.failure) {
                                    WindowsSourceBrowserSession.Failure.Open -> MR.strings.unknown_error.localized()
                                    WindowsSourceBrowserSession.Failure.Return ->
                                        MR.strings.desktop_source_browser_return_failed.localized()
                                    WindowsSourceBrowserSession.Failure.Cleanup ->
                                        MR.strings.desktop_source_browser_cleanup_failed.localized()
                                    null -> MR.strings.unknown_error.localized()
                                }
                            },
                            Modifier.padding(8.dp),
                            color = MaterialTheme.colorScheme.error,
                        )
                        if (state.phase != WindowsSourceBrowserSession.Phase.Ready || controllerFailure != null) {
                            TextButton(onClick = {
                                if (controller !=
                                    null
                                ) {
                                    controller.retry()
                                } else {
                                    session.retry()
                                }
                            }, modifier = Modifier.testTag("source-browser-retry")) {
                                Text(MR.strings.action_retry.localized())
                            }
                        }
                    }
                    SourceBrowserCanvas(session, Modifier.fillMaxWidth().weight(1f))
                }
            }
        }
    }
}
