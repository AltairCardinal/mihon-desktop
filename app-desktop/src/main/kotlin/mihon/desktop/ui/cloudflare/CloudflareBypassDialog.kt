package mihon.desktop.ui.cloudflare

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import mihon.desktop.network.ChallengeRecoveryIntent
import mihon.desktop.network.ChallengeRecoveryState
import mihon.desktop.network.CloudflareChallenge
import mihon.desktop.network.DesktopChallengeRecoveryPort
import tachiyomi.i18n.MR
import java.util.Locale

data class DesktopChallengeLoginUiState(
    val targetHost: String,
    val feedback: String?,
    val opening: Boolean,
    val canOpenExternal: Boolean,
    val timedOut: Boolean,
)

enum class DesktopChallengeHomeAction { OpenInApp, OpenExternal, Dismiss }

data class DesktopChallengeHomeResult(
    val dismiss: Boolean = false,
    val feedback: String? = null,
)

class DesktopChallengeLoginController(
    private val recoveryPort: DesktopChallengeRecoveryPort,
    private val locale: Locale = Locale.getDefault(),
) {
    fun uiState(
        challenge: CloudflareChallenge,
        state: ChallengeRecoveryState = challenge.state.value,
    ): DesktopChallengeLoginUiState = DesktopChallengeLoginUiState(
        targetHost = challenge.verificationSite.host,
        feedback = when (state) {
            is ChallengeRecoveryState.Running -> MR.strings.desktop_challenge_browser_running.localized(locale)
            is ChallengeRecoveryState.RecoverableFailure ->
                MR.strings.desktop_challenge_verification_open_failed.localized(locale)
            ChallengeRecoveryState.TimedOut -> MR.strings.desktop_challenge_timed_out.localized(locale)
            else -> null
        },
        opening = state is ChallengeRecoveryState.Running,
        canOpenExternal = challenge.verificationSite.isHttps,
        timedOut = state == ChallengeRecoveryState.TimedOut,
    )

    suspend fun execute(
        activeChallenge: () -> CloudflareChallenge?,
        challenge: CloudflareChallenge,
        action: DesktopChallengeHomeAction,
    ): DesktopChallengeHomeResult {
        if (activeChallenge() !== challenge) return DesktopChallengeHomeResult()
        val current = challenge.state.value
        if (action == DesktopChallengeHomeAction.Dismiss && current == ChallengeRecoveryState.TimedOut) {
            return DesktopChallengeHomeResult(dismiss = true)
        }
        if (action != DesktopChallengeHomeAction.Dismiss && current is ChallengeRecoveryState.Running) {
            return DesktopChallengeHomeResult()
        }
        val intent = when (action) {
            DesktopChallengeHomeAction.OpenInApp -> ChallengeRecoveryIntent.OpenVerificationPage()
            DesktopChallengeHomeAction.OpenExternal -> {
                if (!challenge.verificationSite.isHttps) return DesktopChallengeHomeResult()
                ChallengeRecoveryIntent.OpenVerificationPage(external = true)
            }
            DesktopChallengeHomeAction.Dismiss -> ChallengeRecoveryIntent.Cancel
        }
        val outcome = recoveryPort.recover(challenge, intent)
        if (activeChallenge() !== challenge) return DesktopChallengeHomeResult()
        return when (outcome) {
            is ChallengeRecoveryState.BrowserOpened -> DesktopChallengeHomeResult(
                dismiss = true,
                feedback = if (outcome.external) {
                    MR.strings.desktop_challenge_verification_opened_external.localized(locale)
                } else {
                    MR.strings.desktop_challenge_verification_opened_internal.localized(locale)
                },
            )
            ChallengeRecoveryState.Cancelled -> DesktopChallengeHomeResult(dismiss = true)
            else -> DesktopChallengeHomeResult()
        }
    }
}

@Composable
fun CloudflareBypassDialog(
    state: DesktopChallengeLoginUiState,
    onAction: (DesktopChallengeHomeAction) -> Unit,
) {
    val locale = Locale.getDefault()
    val text: (dev.icerock.moko.resources.StringResource) -> String = { it.localized(locale) }

    AlertDialog(
        onDismissRequest = { onAction(DesktopChallengeHomeAction.Dismiss) },
        title = { Text(text(MR.strings.desktop_challenge_title)) },
        text = {
            Column {
                Text(state.targetHost)
                Text(text(MR.strings.desktop_challenge_description))
                state.feedback?.let { Text(it) }
            }
        },
        confirmButton = {
            FlowRow(horizontalArrangement = Arrangement.End) {
                TextButton(onClick = { onAction(DesktopChallengeHomeAction.Dismiss) }) {
                    val label = if (state.timedOut) {
                        MR.strings.desktop_challenge_close
                    } else {
                        MR.strings.desktop_challenge_cancel
                    }
                    Text(text(label))
                }
                if (!state.timedOut) {
                    if (state.canOpenExternal) {
                        TextButton(
                            onClick = { onAction(DesktopChallengeHomeAction.OpenExternal) },
                            enabled = !state.opening,
                            modifier = Modifier.testTag("challenge-open-external-browser"),
                        ) { Text(text(MR.strings.desktop_challenge_verification_open_external)) }
                    }
                    TextButton(
                        onClick = { onAction(DesktopChallengeHomeAction.OpenInApp) },
                        enabled = !state.opening,
                        modifier = Modifier.testTag("challenge-open-in-app"),
                    ) { Text(text(MR.strings.desktop_challenge_open_browser)) }
                }
            }
        },
    )
}
