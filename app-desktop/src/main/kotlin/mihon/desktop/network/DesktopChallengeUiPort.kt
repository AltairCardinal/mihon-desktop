package mihon.desktop.network

import kotlinx.coroutines.flow.SharedFlow

fun interface DesktopChallengeRecoveryPort {
    suspend fun recover(
        challenge: CloudflareChallenge,
        intent: ChallengeRecoveryIntent,
    ): ChallengeRecoveryState
}

interface DesktopChallengeUiPort : DesktopChallengeRecoveryPort {
    val challenges: SharedFlow<CloudflareChallenge>
}
