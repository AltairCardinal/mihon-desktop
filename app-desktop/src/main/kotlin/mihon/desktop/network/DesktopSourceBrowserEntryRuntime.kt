package mihon.desktop.network

import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import mihon.desktop.extension.CreativeComicBrowserStorage
import mihon.desktop.platform.DesktopNetworkHelper
import mihon.desktop.platform.browser.DesktopSourceBrowserController
import mihon.desktop.platform.browser.DesktopSourceBrowserPurpose
import mihon.desktop.ui.browse.SourceBrowserEntryPort
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import tachiyomi.domain.source.service.SourceLoginRequest
import tachiyomi.domain.source.service.SourceManager

/** Both entry paths resolve one profile owner; ordinary Browse never receives retry authority. */
class DesktopSourceBrowserEntryRuntime(
    private val controller: DesktopSourceBrowserController,
    private val sourceManager: SourceManager,
    private val helper: DesktopNetworkHelper,
    private val creativeComicRegistration: (Source) -> String? = { null },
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
        controller.resumePendingCreativeComicClear(source) { sourceManager.get(sourceId) === source }.getOrThrow()
        val target = url.toHttpUrlOrNull() ?: throw SourceBrowserOpenException(SourceBrowserOpenFailure.InvalidSource)
        val network = try {
            networkContext(sourceId, source, target)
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

    internal fun networkContext(sourceId: Long, source: HttpSource, target: HttpUrl): SourceBrowserContextResult {
        val headerOrigin = source.baseUrl.toHttpUrlOrNull()
            ?: throw SourceBrowserOpenException(SourceBrowserOpenFailure.InvalidSource)
        val adapted = sourceId == CreativeComicBrowserStorage.SOURCE_ID && com.sun.jna.Platform.isWindows() &&
            creativeComicRegistration(source) != null &&
            headerOrigin == CreativeComicBrowserStorage.BROWSER_ORIGIN &&
            target.scheme == headerOrigin.scheme && target.host == headerOrigin.host && target.port == headerOrigin.port
        val actual = source.client
        val network = if (adapted) {
            val managed = helper.clientForSource(sourceId)
            if (!CreativeComicBrowserStorage.matchesManagedInterceptors(source, actual, managed)) {
                return SourceBrowserContextResult.Unsupported(SourceBrowserContextFailure.SourceClientUnsupported)
            }
            // Preserve every original transport property for the usual comparison.
            actual.newBuilder().apply {
                interceptors().apply {
                    clear()
                    addAll(managed.interceptors)
                }
                networkInterceptors().apply {
                    clear()
                    addAll(managed.networkInterceptors)
                }
            }.build()
        } else {
            actual
        }
        return helper.browserNetworkContext(
            sourceId,
            network,
            source.headers,
            target,
            headerOrigin,
        )
    }
}
