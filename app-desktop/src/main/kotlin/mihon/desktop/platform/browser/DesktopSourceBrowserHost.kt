package mihon.desktop.platform.browser

import mihon.desktop.network.DesktopSourceBrowserCookies
import mihon.desktop.network.SourceBrowserOpenFailure
import okhttp3.HttpUrl
import java.awt.Canvas

/** Presentation and network operations on the native engine owned by one desktop browser session. */
internal interface DesktopSourceBrowserHost : DesktopSourceBrowserCookies {
    fun interface Factory {
        suspend fun open(canvas: Canvas): OpenResult
    }

    sealed interface OpenResult {
        data class Opened(val host: DesktopSourceBrowserHost) : OpenResult
        data class CleanupPending(val host: DesktopSourceBrowserHost) : OpenResult
        data class Unavailable(val reason: SourceBrowserOpenFailure) : OpenResult
    }

    class CleanupPendingException(val host: DesktopSourceBrowserHost, cause: Throwable) :
        IllegalStateException("Browser initialization cancelled; native shutdown requires retry", cause)

    enum class FocusReason { PROGRAMMATIC, NEXT, PREVIOUS }

    interface FocusAttachment {
        fun grant(): Long

        fun revoke()

        suspend fun request(token: Long, reason: FocusReason)
    }

    data class State(
        val navigations: Int,
        val policyFailed: Boolean,
        val returnRequested: Boolean,
        val backRequestedSerial: Long,
        val historyChangedSerial: Long,
        val focusExitSerial: Long,
        val focusExitDirection: Int,
        val navigationFailed: Boolean = false,
        val documentReady: Boolean = false,
    )

    data class HistoryStep(val wentBack: Boolean, val historySerial: Long, val navigations: Int)

    suspend fun attachTo(canvas: Canvas): FocusAttachment

    suspend fun navigate(url: HttpUrl, isCurrent: () -> Boolean)

    suspend fun state(): State

    suspend fun goBackStep(isCurrent: () -> Boolean): HistoryStep

    suspend fun hasVerificationCookies(origin: HttpUrl, names: Set<String>): Boolean = false

    suspend fun close()
}
