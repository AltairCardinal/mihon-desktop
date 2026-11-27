package mihon.desktop.platform.browser

import com.sun.jna.Native
import mihon.desktop.network.DesktopSourceBrowserCookies
import mihon.desktop.network.SourceBrowserNetworkContext
import mihon.desktop.network.SourceBrowserOpenFailure
import mihon.desktop.network.WindowsSourceBrowserHost
import mihon.desktop.platform.DesktopPlatformPaths
import okhttp3.HttpUrl
import java.awt.Canvas
import java.io.File
import javax.swing.SwingUtilities
import mihon.desktop.network.WindowsSourceBrowserHost.FocusReason as WindowsFocusReason

internal class WindowsSourceBrowserPlatformHost(val native: WindowsSourceBrowserHost) :
    DesktopSourceBrowserHost,
    DesktopSourceBrowserCookies by native {
    override suspend fun attachTo(canvas: Canvas): DesktopSourceBrowserHost.FocusAttachment {
        val parent = browserEdt {
            check(canvas.isDisplayable) { "Browser Canvas peer is no longer displayable" }
            Native.getComponentPointer(canvas)
        }
        native.attachTo(parent)
        return object : DesktopSourceBrowserHost.FocusAttachment {
            override fun grant(): Long = native.grantFocusIntent(parent)

            override fun revoke() = native.revokeFocusIntent(parent)

            override suspend fun request(token: Long, reason: DesktopSourceBrowserHost.FocusReason) {
                val windowsReason = when (reason) {
                    DesktopSourceBrowserHost.FocusReason.PROGRAMMATIC -> WindowsFocusReason.PROGRAMMATIC
                    DesktopSourceBrowserHost.FocusReason.NEXT -> WindowsFocusReason.NEXT
                    DesktopSourceBrowserHost.FocusReason.PREVIOUS -> WindowsFocusReason.PREVIOUS
                }
                native.requestFocusIntent(parent, token, windowsReason)
            }
        }
    }

    override suspend fun navigate(url: HttpUrl, isCurrent: () -> Boolean) = native.navigate(url, isCurrent = isCurrent)

    override suspend fun state(): DesktopSourceBrowserHost.State = native.state().let {
        DesktopSourceBrowserHost.State(
            it.navigations,
            it.policyFailed,
            it.returnRequested,
            it.backRequestedSerial,
            it.historyChangedSerial,
            it.focusExitSerial,
            it.focusExitDirection,
            it.navigationFailed,
            it.documentReady,
        )
    }

    override suspend fun goBackStep(isCurrent: () -> Boolean): DesktopSourceBrowserHost.HistoryStep =
        native.goBackStep(isCurrent).let {
            DesktopSourceBrowserHost.HistoryStep(it.wentBack, it.historySerial, it.navigations)
        }

    override suspend fun hasVerificationCookies(origin: HttpUrl, names: Set<String>): Boolean =
        native.hasVerificationCookies(origin, names)

    override suspend fun close() = native.close()

    companion object {
        fun factory(
            paths: DesktopPlatformPaths,
            resources: File?,
            context: SourceBrowserNetworkContext?,
        ) = DesktopSourceBrowserHost.Factory { canvas ->
            val owner = browserEdt { Native.getComponentPointer(SwingUtilities.getWindowAncestor(canvas)) }
            val opened = try {
                if (resources == null) {
                    WindowsSourceBrowserHost.open(paths, owner, visible = false, networkContext = context)
                } else {
                    WindowsSourceBrowserHost.open(paths, owner, false, resources, context)
                }
            } catch (pending: WindowsSourceBrowserHost.CleanupPendingException) {
                throw DesktopSourceBrowserHost.CleanupPendingException(
                    WindowsSourceBrowserPlatformHost(pending.host),
                    pending,
                )
            }
            when (opened) {
                is WindowsSourceBrowserHost.OpenResult.Opened -> DesktopSourceBrowserHost.OpenResult.Opened(
                    WindowsSourceBrowserPlatformHost(opened.host),
                )
                is WindowsSourceBrowserHost.OpenResult.CleanupPending ->
                    DesktopSourceBrowserHost.OpenResult.CleanupPending(WindowsSourceBrowserPlatformHost(opened.host))
                is WindowsSourceBrowserHost.OpenResult.Unavailable -> DesktopSourceBrowserHost.OpenResult.Unavailable(
                    when (opened.reason) {
                        WindowsSourceBrowserHost.Reason.RuntimeMissing -> SourceBrowserOpenFailure.RuntimeMissing
                        WindowsSourceBrowserHost.Reason.NetworkContextUnsupported ->
                            SourceBrowserOpenFailure.NetworkContextUnsupported
                        else -> SourceBrowserOpenFailure.Unavailable
                    },
                )
            }
        }
    }
}
