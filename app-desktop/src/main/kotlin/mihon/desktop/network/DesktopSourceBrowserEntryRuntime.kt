package mihon.desktop.network

import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import mihon.desktop.extension.CreativeComicBrowserStorage
import mihon.desktop.extension.InstalledSourceBrowserCompatibility
import mihon.desktop.extension.ZerobywBrowserCompatibility
import mihon.desktop.platform.DesktopNetworkHelper
import mihon.desktop.platform.browser.DesktopSourceBrowserController
import mihon.desktop.platform.browser.DesktopSourceBrowserPurpose
import mihon.desktop.ui.browse.SourceBrowserEntryPort
import okhttp3.Headers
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

    internal suspend fun openVerificationPage(challenge: CloudflareChallenge): Result<Unit> =
        withContext(Dispatchers.IO) {
            val target = challenge.verificationSite
            val unavailable = Result.failure<Unit>(SourceBrowserOpenException(SourceBrowserOpenFailure.Unavailable))
            if (!com.sun.jna.Platform.isWindows()) return@withContext unavailable
            val registered = sourceManager.getOnlineSources()
            val candidates = challenge.requestingExtension?.let { requestingExtension ->
                registered.filter { helper.ownsSource(requestingExtension, it.id) }
            } ?: registered
            val sameSite = candidates.filter { source ->
                source.baseUrl.toHttpUrlOrNull()?.let {
                    it.scheme == target.scheme && it.host == target.host && it.port == target.port
                } == true
            }
            // A query can disambiguate languages on the same site, never authorize another extension or mirror.
            val owner = challenge.requestingSource
            val source = if (owner != null && challenge.requestingExtension != null && sameSite.isNotEmpty()) {
                sameSite.singleOrNull { it === owner.get() }
            } else {
                sameSite.singleOrNull() ?: candidates.singleOrNull()?.takeIf { challenge.requestingExtension != null }
            } ?: return@withContext unavailable
            if (owner != null && owner.get() !== source) return@withContext unavailable
            val network = helper.browserNetworkContext(
                source.id,
                source.client,
                Headers.headersOf(),
                target,
                clientMode = SourceBrowserClientMode.IsolatedBrowse,
            ) as? SourceBrowserContextResult.Ready ?: return@withContext unavailable
            controller.open(
                source.id,
                source,
                target,
                network.context,
                DesktopSourceBrowserPurpose.Verification,
                verificationCookieNames = challenge.request.requiredCookieNames,
                isCurrentSource = { sourceManager.get(source.id) === source },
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
        if (sourceId == CreativeComicBrowserStorage.SOURCE_ID) {
            controller.resumePendingCreativeComicClear(source) { sourceManager.get(sourceId) === source }.getOrThrow()
        }
        val target = url.toHttpUrlOrNull() ?: throw SourceBrowserOpenException(SourceBrowserOpenFailure.InvalidSource)
        val network = try {
            networkContext(sourceId, source, target, purpose)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            throw SourceBrowserOpenException(SourceBrowserOpenFailure.NetworkContextUnsupported)
        }
        val context = (network as? SourceBrowserContextResult.Ready)?.context
            ?: throw SourceBrowserOpenException(SourceBrowserOpenFailure.NetworkContextUnsupported)
        if (!context.isolatedBrowse && sourceId != CreativeComicBrowserStorage.SOURCE_ID) {
            controller.resumePendingCreativeComicClear(source) { sourceManager.get(sourceId) === source }.getOrThrow()
        }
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

    internal fun networkContext(
        sourceId: Long,
        source: HttpSource,
        target: HttpUrl,
        purpose: DesktopSourceBrowserPurpose = DesktopSourceBrowserPurpose.Browse,
    ): SourceBrowserContextResult {
        val headerOrigin = source.baseUrl.toHttpUrlOrNull()
            ?: throw SourceBrowserOpenException(SourceBrowserOpenFailure.InvalidSource)
        val sameOrigin =
            target.scheme == headerOrigin.scheme && target.host == headerOrigin.host && target.port == headerOrigin.port
        val adaptCreativeComic = com.sun.jna.Platform.isWindows() && sameOrigin &&
            sourceId == CreativeComicBrowserStorage.SOURCE_ID &&
            creativeComicRegistration(source) != null && headerOrigin == CreativeComicBrowserStorage.BROWSER_ORIGIN
        val adaptZerobyw = com.sun.jna.Platform.isWindows() && sameOrigin &&
            purpose == DesktopSourceBrowserPurpose.Browse && sourceId == ZerobywBrowserCompatibility.SOURCE_ID &&
            ZerobywBrowserCompatibility.matchesSource(source)
        val actual = source.client
        val network = if (adaptCreativeComic || adaptZerobyw) {
            val managed = helper.clientForSource(sourceId)
            val matches = if (adaptCreativeComic) {
                CreativeComicBrowserStorage.matchesManagedInterceptors(source, actual, managed)
            } else {
                ZerobywBrowserCompatibility.matchesManagedInterceptors(source, actual, managed)
            }
            if (!matches) {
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
        val headers = source.headers
        val result = helper.browserNetworkContext(
            sourceId,
            network,
            headers,
            target,
            headerOrigin,
        )
        val clientUnsupported = SourceBrowserContextResult.Unsupported(
            SourceBrowserContextFailure.SourceClientUnsupported,
        )
        if (result == clientUnsupported &&
            com.sun.jna.Platform.isWindows() &&
            purpose == DesktopSourceBrowserPurpose.Browse &&
            sourceId != ZerobywBrowserCompatibility.SOURCE_ID &&
            sourceId != CreativeComicBrowserStorage.SOURCE_ID
        ) {
            val website = InstalledSourceBrowserCompatibility.website(source, actual, headerOrigin, target)
            if (website != null || sameOrigin) {
                val shared = helper.browserNetworkContext(
                    sourceId,
                    actual,
                    headers,
                    target,
                    headerOrigin,
                    website?.mode ?: SourceBrowserClientMode.BrowseWithManagedCookies,
                    website?.cookieHosts ?: setOf(headerOrigin.host),
                )
                if (shared != clientUnsupported) return shared
            }
            return helper.browserNetworkContext(
                sourceId,
                actual,
                headers,
                target,
                target,
                SourceBrowserClientMode.IsolatedBrowse,
            )
        }
        return result
    }
}
