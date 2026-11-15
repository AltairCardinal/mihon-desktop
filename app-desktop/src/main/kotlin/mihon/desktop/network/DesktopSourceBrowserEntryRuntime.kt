package mihon.desktop.network

import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import mihon.desktop.platform.DesktopNetworkHelper
import mihon.desktop.platform.browser.DesktopSourceBrowserController
import mihon.desktop.platform.browser.DesktopSourceBrowserPurpose
import mihon.desktop.ui.browse.SourceBrowserEntryPort
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import tachiyomi.domain.source.service.SourceLoginRequest
import tachiyomi.domain.source.service.SourceManager

/** Both entry paths resolve one profile owner; ordinary Browse never receives retry authority. */
class DesktopSourceBrowserEntryRuntime(
    private val controller: DesktopSourceBrowserController,
    private val sourceManager: SourceManager,
    private val helper: DesktopNetworkHelper,
) : SourceBrowserEntryPort, DesktopNativeBrowserLoginOpener {
    override suspend fun open(sourceId: Long, source: Source, url: String): Result<Unit> = try {
        openOwned(sourceId, source, url, DesktopSourceBrowserPurpose.Browse, null)
        Result.success(Unit)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        Result.failure(
            failure as? SourceBrowserOpenException ?: SourceBrowserOpenException(SourceBrowserOpenFailure.Unavailable),
        )
    }

    override suspend fun open(
        context: DesktopSourceLoginContext,
        request: SourceLoginRequest,
        ticket: DesktopBrowserLoginTicket,
    ): Boolean {
        openOwned(
            context.sourceId,
            context.source,
            request.url.toString(),
            DesktopSourceBrowserPurpose.LoginRecovery,
            ticket,
        )
        return true
    }

    private suspend fun openOwned(
        sourceId: Long,
        source: Source,
        url: String,
        purpose: DesktopSourceBrowserPurpose,
        ticket: DesktopBrowserLoginTicket?,
    ) = withContext(Dispatchers.IO) {
        if (sourceManager.get(sourceId) !== source || source !is HttpSource) {
            throw SourceBrowserOpenException(SourceBrowserOpenFailure.InvalidSource)
        }
        val target = url.toHttpUrlOrNull() ?: throw SourceBrowserOpenException(SourceBrowserOpenFailure.InvalidSource)
        val network = try {
            val headerOrigin = source.baseUrl.toHttpUrlOrNull()
                ?: throw SourceBrowserOpenException(SourceBrowserOpenFailure.InvalidSource)
            helper.browserNetworkContext(sourceId, source.client, source.headers, target, headerOrigin)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            throw SourceBrowserOpenException(SourceBrowserOpenFailure.NetworkContextUnsupported)
        }
        val context = (network as? SourceBrowserContextResult.Ready)?.context
            ?: throw SourceBrowserOpenException(SourceBrowserOpenFailure.NetworkContextUnsupported)
        controller.open(
            sourceId,
            source,
            target,
            context,
            purpose,
            ticket,
            isCurrentSource = { sourceManager.get(sourceId) === source && context.isCurrent() },
        ).getOrThrow()
    }
}
