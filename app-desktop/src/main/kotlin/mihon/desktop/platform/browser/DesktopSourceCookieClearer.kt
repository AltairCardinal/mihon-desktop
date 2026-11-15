package mihon.desktop.platform.browser

import eu.kanade.tachiyomi.network.CookieApplyDomain
import eu.kanade.tachiyomi.network.CookieApplyResult
import eu.kanade.tachiyomi.network.CookieRejection
import eu.kanade.tachiyomi.network.SourceSessionMerge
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
    private var host: WindowsSourceBrowserHost? = null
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
        val opened = WindowsSourceBrowserHost.open(paths, visible = false)
        val native = when (opened) {
            is WindowsSourceBrowserHost.OpenResult.Opened -> opened.host
            is WindowsSourceBrowserHost.OpenResult.CleanupPending -> {
                host = opened.host
                throw ClearCleanupPending()
            }
            is WindowsSourceBrowserHost.OpenResult.Unavailable -> {
                result = CookieApplyResult.Rejected(CookieRejection.NeedsAdapter)
                return checkNotNull(result)
            }
        }
        host = native
        var lease: AutoCloseable? = null
        try {
            lease = helper.sourceSessionApplier.bindProjection(WindowsCookieProjectionPort(native))
            result = if (retry) {
                helper.sourceSessionApplier.retry(operationId)
            } else {
                val selected = native.cookies().filter { cookie ->
                    val domain = SourceSessionMerge.canonicalCookieDomain(cookie.domain) ?: return@filter false
                    confirmation.scope.allowedHosts.any { target ->
                        domain == target || domain.endsWith(".$target") ||
                            (!cookie.hostOnly && target.endsWith(".$domain"))
                    }
                }
                if (selected.any { it.partitionState != WindowsSourceBrowserHost.CookiePartitionState.Unpartitioned }) {
                    CookieApplyResult.Rejected(CookieRejection.NeedsAdapter)
                } else {
                    val domains = selected.mapTo(linkedSetOf()) {
                        CookieApplyDomain(
                            checkNotNull(SourceSessionMerge.canonicalCookieDomain(it.domain)),
                            !it.hostOnly,
                        )
                    }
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

    suspend fun close() {
        val owned = host ?: return
        owned.close()
        host = null
    }

    class ClearCleanupPending : IllegalStateException("Cookie clear cleanup is pending")
}
