package mihon.desktop.ui.browser

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.rememberWindowState
import kotlinx.coroutines.launch
import mihon.desktop.platform.browser.DesktopSourceBrowserClearConfirmation
import mihon.desktop.platform.browser.DesktopSourceBrowserController
import mihon.desktop.platform.browser.DesktopSourceBrowserFailure
import mihon.desktop.platform.browser.DesktopSourceBrowserSession
import mihon.desktop.platform.browser.SourceBrowserCanvas
import mihon.desktop.ui.theme.DesktopTheme
import tachiyomi.i18n.MR
import tachiyomi.i18n.session.SourceSessionMR

/** The owner keeps this composition mounted until Closed, and awaits closeAndJoin before external unmount. */
@Composable
fun DesktopSourceBrowserWindow(
    session: DesktopSourceBrowserSession,
    visible: Boolean = true,
    controller: DesktopSourceBrowserController? = null,
    windowBinding: @Composable (java.awt.Window) -> Unit = {},
    onClosed: () -> Unit,
) {
    val state by session.state.collectAsState()
    val foregroundRequest = if (session.isolatedBrowse) session.foregroundRequest.collectAsState().value else 0L
    val clearing = controller?.clearing?.collectAsState()?.value ?: false
    val failure = controller?.feedback?.collectAsState()?.value
    var clearAttempt by remember(session) { mutableStateOf(false) }
    val shortcuts = remember(session) {
        java.util.concurrent.atomic.AtomicReference<(androidx.compose.ui.input.key.KeyEvent) -> Boolean>()
    }
    if (state.phase == DesktopSourceBrowserSession.Phase.Closed &&
        (!clearAttempt || (!clearing && failure == null))
    ) {
        LaunchedEffect(session) { onClosed() }
        return
    }
    Window(
        onCloseRequest = { if (!clearAttempt && !clearing) session.returnToApp() },
        title = "${SourceSessionMR.strings.desktop_source_browser_title.localized()} — ${session.displayHost}",
        visible = visible,
        state = rememberWindowState(width = 960.dp, height = 720.dp),
        onPreviewKeyEvent = { shortcuts.get()?.invoke(it) ?: false },
    ) {
        windowBinding(window)
        LaunchedEffect(foregroundRequest) {
            if (foregroundRequest > 0 && visible) {
                window.extendedState = window.extendedState and java.awt.Frame.ICONIFIED.inv()
                window.toFront()
                window.requestFocus()
            }
        }
        SourceBrowserWindowBody(
            session,
            controller,
            onClearAttemptChanged = { clearAttempt = it },
            bindShortcuts = { shortcuts.set(it) },
            showVerificationGuide = session.verificationPage || foregroundRequest > 0,
        )
    }
}

/** Shared production content permits scene-level keyboard and confirmation contract tests. */
@Composable
internal fun SourceBrowserWindowBody(
    session: DesktopSourceBrowserSession,
    controller: DesktopSourceBrowserController?,
    onClearAttemptChanged: (Boolean) -> Unit = {},
    bindShortcuts: ((androidx.compose.ui.input.key.KeyEvent) -> Boolean) -> Unit = {},
    showVerificationGuide: Boolean = false,
    page: @Composable ColumnScope.(Boolean) -> Unit = { obscured ->
        SourceBrowserCanvas(session, Modifier.fillMaxWidth().weight(1f), obscured = obscured)
    },
) {
    val state by session.state.collectAsState()
    val controllerFailure = controller?.feedback?.collectAsState()?.value
    val clearCanDismiss = controller?.clearCanDismiss?.collectAsState()?.value ?: false
    val clearing = controller?.clearing?.collectAsState()?.value ?: false
    var clearAttempt by remember(session) { mutableStateOf(false) }
    var confirmation by remember(session) { mutableStateOf<DesktopSourceBrowserClearConfirmation?>(null) }
    var preparing by remember(session) { mutableStateOf(false) }
    var preparationFailed by remember(session) { mutableStateOf(false) }
    var altBackDown by remember(session) { mutableStateOf(false) }
    val actions = rememberCoroutineScope()
    val blocked = clearing || clearAttempt || state.historyNavigating
    val toolbarFocus = remember { FocusRequester() }
    val contentFocus = remember { FocusRequester() }
    LaunchedEffect(state.focusExitSerial) {
        if (state.focusExitSerial > 0) {
            session.focusToolbar(state.focusExitDirection) {
                if (state.focusExitDirection == 1) contentFocus.requestFocus() else toolbarFocus.requestFocus()
            }
        }
    }
    val shortcut: (androidx.compose.ui.input.key.KeyEvent) -> Boolean = { event ->
        if (event.key == Key.DirectionLeft && event.type == KeyEventType.KeyUp) {
            altBackDown = false
            false
        } else if (event.key == Key.DirectionLeft && event.type == KeyEventType.KeyDown &&
            event.isAltPressed && !event.isCtrlPressed && !event.isMetaPressed && !event.isShiftPressed
        ) {
            if (!altBackDown && !blocked && !preparing && confirmation == null) session.backOrReturn()
            altBackDown = true
            true
        } else if (event.key == Key.Escape && event.type == KeyEventType.KeyDown) {
            if (confirmation != null) {
                confirmation = null
            } else if (!blocked) {
                session.returnToApp()
            }
            true
        } else {
            false
        }
    }
    SideEffect { bindShortcuts(shortcut) }
    DesktopTheme {
        Surface(Modifier.fillMaxSize().onPreviewKeyEvent(shortcut)) {
            Column {
                val busy =
                    state.phase == DesktopSourceBrowserSession.Phase.Returning || clearing || state.historyNavigating
                FlowRow(Modifier.fillMaxWidth().padding(8.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(
                        session.displayHost,
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    TextButton(
                        onClick = { if (!blocked) session.backOrReturn() },
                        enabled = state.phase == DesktopSourceBrowserSession.Phase.Ready && !blocked && !preparing,
                        modifier = Modifier.testTag("source-browser-back"),
                    ) { Text(MR.strings.action_webview_back.localized()) }
                    TextButton(
                        onClick = session::focusPage,
                        enabled = state.phase == DesktopSourceBrowserSession.Phase.Ready && !blocked,
                        modifier = Modifier.focusRequester(contentFocus).testTag("source-browser-content"),
                    ) { Text(SourceSessionMR.strings.desktop_source_browser_focus_content.localized()) }
                    TextButton(
                        onClick = { if (!blocked) session.returnToApp() },
                        enabled = !busy && !blocked,
                        modifier = Modifier.focusRequester(toolbarFocus).testTag("source-browser-return"),
                    ) { Text(SourceSessionMR.strings.desktop_source_browser_return.localized()) }
                    if (controller != null) {
                        TextButton(
                            onClick = {
                                if (!preparing && !blocked) {
                                    preparing = true
                                    preparationFailed = false
                                    actions.launch {
                                        try {
                                            controller.prepareClear(session).fold(
                                                onSuccess = { confirmation = it },
                                                onFailure = { preparationFailed = true },
                                            )
                                        } finally {
                                            preparing = false
                                        }
                                    }
                                }
                            },
                            enabled = !session.isolatedBrowse &&
                                state.phase == DesktopSourceBrowserSession.Phase.Ready && !blocked && !preparing,
                            modifier = Modifier.testTag("source-browser-clear"),
                        ) { Text(SourceSessionMR.strings.desktop_source_browser_clear_cookies.localized()) }
                        TextButton(
                            onClick = { if (!blocked) controller.cancel() },
                            enabled = !blocked,
                            modifier = Modifier.testTag("source-browser-cancel"),
                        ) { Text(MR.strings.action_cancel.localized()) }
                    }
                }
                if (showVerificationGuide) {
                    val cookiePresent =
                        state.phase == DesktopSourceBrowserSession.Phase.Ready && state.verificationCookiesPresent
                    val message = if (cookiePresent) {
                        SourceSessionMR.strings.desktop_challenge_verification_cookie_present
                    } else {
                        SourceSessionMR.strings.desktop_challenge_verification_return_to_source
                    }
                    Text(message.localized(), Modifier.padding(8.dp))
                } else if (session.isolatedBrowse) {
                    Text(SourceSessionMR.strings.desktop_source_browser_isolated.localized(), Modifier.padding(8.dp))
                }
                if (state.phase == DesktopSourceBrowserSession.Phase.Opening || busy) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    Text(
                        if (clearing) {
                            SourceSessionMR.strings.desktop_source_browser_clear_cookies_progress.localized()
                        } else {
                            MR.strings.loading.localized()
                        },
                        Modifier.padding(8.dp),
                    )
                }
                if (preparationFailed) {
                    Text(
                        SourceSessionMR.strings.desktop_source_browser_clear_cookies_prepare_failed.localized(),
                        Modifier.padding(8.dp),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                if (state.failure != null || controllerFailure != null) {
                    Text(
                        if (clearAttempt) {
                            if (clearCanDismiss) {
                                SourceSessionMR.strings.desktop_source_browser_clear_cookies_failed_kept.localized()
                            } else {
                                SourceSessionMR.strings.desktop_source_browser_clear_cookies_pending.localized()
                            }
                        } else {
                            when (controllerFailure) {
                                DesktopSourceBrowserFailure.NetworkContextUnsupported ->
                                    SourceSessionMR.strings.desktop_source_browser_network_unsupported.localized()
                                DesktopSourceBrowserFailure.RuntimeMissing ->
                                    SourceSessionMR.strings.desktop_source_browser_runtime_missing.localized()
                                else -> when (state.failure) {
                                    DesktopSourceBrowserSession.Failure.Open -> MR.strings.unknown_error.localized()
                                    DesktopSourceBrowserSession.Failure.Return ->
                                        SourceSessionMR.strings.desktop_source_browser_return_failed.localized()
                                    DesktopSourceBrowserSession.Failure.Cleanup ->
                                        SourceSessionMR.strings.desktop_source_browser_cleanup_failed.localized()
                                    null -> MR.strings.unknown_error.localized()
                                }
                            }
                        },
                        Modifier.padding(8.dp),
                        color = MaterialTheme.colorScheme.error,
                    )
                    if (!clearCanDismiss &&
                        (state.phase != DesktopSourceBrowserSession.Phase.Ready || controllerFailure != null)
                    ) {
                        TextButton(onClick = {
                            if (controller !=
                                null
                            ) {
                                controller.retry()
                            } else {
                                session.retry()
                            }
                        }, enabled = !clearing, modifier = Modifier.testTag("source-browser-retry")) {
                            Text(MR.strings.action_retry.localized())
                        }
                    }
                }
                if (clearCanDismiss && controller != null) {
                    TextButton(onClick = {
                        if (controller.dismissClearFailure(session)) {
                            clearAttempt = false
                            onClearAttemptChanged(false)
                        }
                    }, modifier = Modifier.testTag("source-browser-clear-dismiss-failure")) {
                        Text(SourceSessionMR.strings.desktop_source_browser_clear_cookies_close_failed.localized())
                    }
                }
                if (state.phase != DesktopSourceBrowserSession.Phase.Closed) page(confirmation != null)
            }
        }
        confirmation?.let { fixed ->
            AlertDialog(
                onDismissRequest = { confirmation = null },
                title = { Text(SourceSessionMR.strings.desktop_source_browser_clear_cookies.localized()) },
                text = {
                    Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState())) {
                        val warning = if (fixed.includesCreativeComicAccount) {
                            SourceSessionMR.strings.desktop_source_browser_clear_ccc_warning
                        } else {
                            SourceSessionMR.strings.desktop_source_browser_clear_cookies_warning
                        }
                        Text(warning.localized())
                        Text(fixed.displayHost)
                        Text(fixed.domains.sorted().joinToString("\n"))
                        fixed.relatedSources.forEach { Text("${it.name} (${it.id})") }
                    }
                },
                confirmButton = {
                    TextButton(onClick = {
                        if (confirmation === fixed && !blocked) {
                            confirmation = null
                            clearAttempt = true
                            onClearAttemptChanged(true)
                            actions.launch {
                                val result = controller?.confirmClear(fixed)
                                if (result?.isFailure == true &&
                                    session.state.value.phase == DesktopSourceBrowserSession.Phase.Ready &&
                                    controller.clearing.value == false
                                ) {
                                    // Rejected before native close/claim: keep the page usable for a new confirmation.
                                    clearAttempt = false
                                    onClearAttemptChanged(false)
                                }
                            }
                        }
                    }, modifier = Modifier.testTag("source-browser-clear-confirm")) {
                        Text(SourceSessionMR.strings.desktop_source_browser_clear_cookies.localized())
                    }
                },
                dismissButton = {
                    TextButton(
                        onClick = { confirmation = null },
                        modifier = Modifier.testTag("source-browser-clear-dismiss"),
                    ) {
                        Text(MR.strings.action_cancel.localized())
                    }
                },
            )
        }
    }
}
