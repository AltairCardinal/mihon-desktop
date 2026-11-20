package mihon.desktop.platform.browser

import com.sun.jna.Platform
import eu.kanade.tachiyomi.network.CookieApplyDomain
import eu.kanade.tachiyomi.network.CookieApplyResult
import eu.kanade.tachiyomi.network.CookieRejection
import eu.kanade.tachiyomi.network.SourceSessionMerge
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
) {
    val operationId = UUID.randomUUID().toString()
    private class ProjectionOwner(
        val projection: DesktopCookieProjectionPort,
        val affectedDomains: suspend (Set<String>) -> Set<CookieApplyDomain>?,
        val close: suspend () -> Unit,
    )

    private var host: ProjectionOwner? = null
    var result: CookieApplyResult? = null
        private set
    val cleanupPending: Boolean get() = host != null

    suspend fun execute(
        confirmation: DesktopSourceBrowserClearConfirmation,
        retry: Boolean,
        tryClaim: () -> Boolean,
    ): CookieApplyResult {
        // Closing a previously completed attempt never starts a second Cookie clear.
        if (host != null) {
            close()
            return result ?: CookieApplyResult.StorageFailure
        }
        val native = openProjectionOwner()
        if (native == null) {
            result = CookieApplyResult.Rejected(CookieRejection.NeedsAdapter)
            return checkNotNull(result)
        }
        host = native
        var lease: AutoCloseable? = null
        try {
            lease = helper.sourceSessionApplier.bindProjection(native.projection)
            result = if (retry) {
                helper.sourceSessionApplier.retry(operationId)
            } else {
                val domains = native.affectedDomains(confirmation.scope.allowedHosts)
                if (domains == null) {
                    CookieApplyResult.Rejected(CookieRejection.NeedsAdapter)
                } else {
                    helper.sourceSessionApplier.clear(
                        confirmation.scope,
                        confirmation.revision,
                        confirmation.epoch,
                        domains,
                        tryClaim,
                        operationId,
                    )
                }
            }
            return checkNotNull(result)
        } finally {
            lease?.close()
            close()
        }
    }

    private suspend fun openProjectionOwner(): ProjectionOwner? {
        if (Platform.isMac()) {
            val native = MacSourceBrowserPlatformHost.openCookieProjection(paths.configDir) ?: return null
            // The closed browser had its own non-persistent store. The new owner must start empty.
            return ProjectionOwner(
                native.projectionPort(),
                affectedDomains = { if (native.isEmptyCookieProjection()) emptySet() else null },
                close = native::close,
            )
        }
        return when (val opened = WindowsSourceBrowserHost.open(paths, visible = false)) {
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
