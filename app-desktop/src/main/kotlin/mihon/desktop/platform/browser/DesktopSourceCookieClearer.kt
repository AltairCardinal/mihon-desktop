package mihon.desktop.platform.browser

import com.sun.jna.Platform
import eu.kanade.tachiyomi.network.CookieApplyDomain
import eu.kanade.tachiyomi.network.CookieApplyResult
import eu.kanade.tachiyomi.network.CookieApplyStatus
import eu.kanade.tachiyomi.network.CookieRejection
import eu.kanade.tachiyomi.network.SourceSessionMerge
import mihon.desktop.extension.CreativeComicSessionRuntime
import mihon.desktop.network.DesktopCookieProjectionPort
import mihon.desktop.network.WindowsCookieProjectionPort
import mihon.desktop.network.WindowsSourceBrowserHost
import mihon.desktop.platform.DesktopNetworkHelper
import mihon.desktop.platform.DesktopPlatformPaths
import java.util.UUID

/** A fresh, navigation-free projection owner, opened only after the original engine fully exits. */
internal class DesktopSourceCookieClearer(
    private val paths: DesktopPlatformPaths,
    private val helper: DesktopNetworkHelper,
    private val creativeComic: CreativeComicSessionRuntime? = null,
    val operationId: String = UUID.randomUUID().toString(),
    private val openCreativeComicHost: suspend () -> WindowsSourceBrowserHost.OpenResult =
        { WindowsSourceBrowserHost.openCreativeComicClear(paths) },
) {
    private class ProjectionOwner(
        val projection: DesktopCookieProjectionPort,
        val affectedDomains: suspend (Set<String>) -> Set<CookieApplyDomain>?,
        val close: suspend () -> Unit,
        val clearAccountStorage: (suspend (() -> Boolean) -> Boolean)? = null,
    )

    private var host: ProjectionOwner? = null
    var result: CookieApplyResult? = null
        private set
    val cleanupPending: Boolean get() = host != null

    suspend fun execute(
        confirmation: DesktopSourceBrowserClearConfirmation,
        retry: Boolean,
        tryClaim: () -> Boolean,
    ): CookieApplyResult = executeAttempt(confirmation, retry, tryClaim)

    suspend fun resumeCreativeComic(tryClaim: () -> Boolean): CookieApplyResult {
        if (creativeComic == null) return CookieApplyResult.Rejected(CookieRejection.NeedsAdapter)
        return executeAttempt(null, retry = true, tryClaim)
    }

    private suspend fun executeAttempt(
        confirmation: DesktopSourceBrowserClearConfirmation?,
        retry: Boolean,
        tryClaim: () -> Boolean,
    ): CookieApplyResult = if (creativeComic == null) {
        executeOwnedAttempt(confirmation, retry, tryClaim)
    } else {
        creativeComic.withOperation {
            if (!creativeComic.canBeginLocalOperation()) {
                CookieApplyResult.Rejected(CookieRejection.NeedsAdapter)
            } else {
                executeOwnedAttempt(confirmation, retry, tryClaim)
            }
        }
    }

    private suspend fun executeOwnedAttempt(
        confirmation: DesktopSourceBrowserClearConfirmation?,
        retry: Boolean,
        tryClaim: () -> Boolean,
    ): CookieApplyResult {
        // Closing a previously completed attempt never starts a second Cookie clear.
        if (host != null) {
            close()
            return result ?: CookieApplyResult.StorageFailure
        }
        if (creativeComic != null &&
            (if (retry) !ownsPendingClear() else confirmation?.scope != CreativeComicSessionRuntime.CLEAR_SCOPE)
        ) {
            return CookieApplyResult.Stale
        }
        val native = openProjectionOwner()
        if (native == null) {
            result = CookieApplyResult.Rejected(CookieRejection.NeedsAdapter)
            return checkNotNull(result)
        }
        host = native
        var lease: AutoCloseable? = null
        var materialLease: AutoCloseable? = null
        try {
            lease = helper.sourceSessionApplier.bindProjection(native.projection)
            if (creativeComic != null) {
                val clearStorage = native.clearAccountStorage
                    ?: return CookieApplyResult.Rejected(CookieRejection.NeedsAdapter)
                materialLease = helper.sourceSessionApplier.bindMaterialParticipant(
                    CreativeComicSessionRuntime.CLEAR_PARTICIPANT_ID,
                ) { id, committed ->
                    id == operationId && ownsPendingClear() && creativeComic.finishClear(id, committed) {
                        clearStorage { host === native && ownsPendingClear() }
                    }
                }
            }
            result = if (retry) {
                if (creativeComic == null || tryClaim()) {
                    helper.sourceSessionApplier.retry(operationId)
                } else {
                    CookieApplyResult.Cancelled
                }
            } else {
                val target = checkNotNull(confirmation)
                val domains = native.affectedDomains(target.scope.allowedHosts)
                if (domains == null) {
                    CookieApplyResult.Rejected(CookieRejection.NeedsAdapter)
                } else if (creativeComic != null) {
                    helper.sourceSessionApplier.clearWithMaterial(
                        operationId,
                        target.scope,
                        target.revision,
                        target.epoch,
                        domains,
                        CreativeComicSessionRuntime.CLEAR_PARTICIPANT_ID,
                        stage = { creativeComic.stageClear(operationId) },
                        tryClaim,
                    )
                } else {
                    helper.sourceSessionApplier.clear(
                        target.scope,
                        target.revision,
                        target.epoch,
                        domains,
                        tryClaim,
                        operationId,
                    )
                }
            }
            return checkNotNull(result)
        } finally {
            materialLease?.close()
            lease?.close()
            close()
        }
    }

    private fun ownsPendingClear(): Boolean {
        val pending = (helper.cookieJar.status.value as? CookieApplyStatus.Blocked)?.record ?: return false
        return pending.operationId == operationId && pending.scope == CreativeComicSessionRuntime.CLEAR_SCOPE &&
            pending.materialParticipantId == CreativeComicSessionRuntime.CLEAR_PARTICIPANT_ID
    }

    private suspend fun openProjectionOwner(): ProjectionOwner? {
        if (creativeComic != null && !Platform.isWindows()) return null
        if (Platform.isMac()) {
            val native = MacSourceBrowserPlatformHost.openCookieProjection(paths.configDir) ?: return null
            // The closed browser had its own non-persistent store. The new owner must start empty.
            return ProjectionOwner(
                native.projectionPort(),
                affectedDomains = { if (native.isEmptyCookieProjection()) emptySet() else null },
                close = native::close,
            )
        }
        val opened = if (creativeComic == null) {
            WindowsSourceBrowserHost.open(paths, visible = false)
        } else {
            openCreativeComicHost()
        }
        return when (opened) {
            is WindowsSourceBrowserHost.OpenResult.Opened -> windowsProjectionOwner(opened.host)
            is WindowsSourceBrowserHost.OpenResult.CleanupPending -> {
                host = windowsProjectionOwner(opened.host)
                throw ClearCleanupPending()
            }
            is WindowsSourceBrowserHost.OpenResult.Unavailable -> null
        }
    }

    private fun windowsProjectionOwner(native: WindowsSourceBrowserHost) = ProjectionOwner(
        WindowsCookieProjectionPort(native),
        affectedDomains = { hosts -> windowsAffectedDomains(native, hosts) },
        close = native::close,
        clearAccountStorage = native::clearCreativeComicAccountStorage,
    )

    private suspend fun windowsAffectedDomains(
        native: WindowsSourceBrowserHost,
        hosts: Set<String>,
    ): Set<CookieApplyDomain>? {
        val selected = native.cookies().filter { cookie ->
            val domain = SourceSessionMerge.canonicalCookieDomain(cookie.domain) ?: return@filter false
            hosts.any { host ->
                domain == host || domain.endsWith(".$host") || (!cookie.hostOnly && host.endsWith(".$domain"))
            }
        }
        if (selected.any { it.partitionState != WindowsSourceBrowserHost.CookiePartitionState.Unpartitioned }) {
            return null
        }
        return selected.mapTo(linkedSetOf()) {
            CookieApplyDomain(checkNotNull(SourceSessionMerge.canonicalCookieDomain(it.domain)), !it.hostOnly)
        }
    }

    suspend fun close() {
        val owned = host ?: return
        owned.close()
        host = null
    }

    class ClearCleanupPending : IllegalStateException("Cookie clear cleanup is pending")
}
