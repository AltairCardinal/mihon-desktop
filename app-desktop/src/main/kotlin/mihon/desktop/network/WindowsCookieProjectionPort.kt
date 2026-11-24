package mihon.desktop.network

import eu.kanade.tachiyomi.network.CookiePartitionKnowledge
import eu.kanade.tachiyomi.network.CookieProjectionPort
import eu.kanade.tachiyomi.network.CookieProjectionResult
import eu.kanade.tachiyomi.network.CookieScope
import eu.kanade.tachiyomi.network.CookieSnapshot
import eu.kanade.tachiyomi.network.SessionCookie
import eu.kanade.tachiyomi.network.SessionCookieSameSite
import eu.kanade.tachiyomi.network.SourceSessionMerge
import kotlinx.coroutines.CancellationException

/** Narrow projection binding to this already opened native profile. */
class WindowsCookieProjectionPort(
    private val host: WindowsSourceBrowserHost,
    private val isCurrent: () -> Boolean = { true },
) : DesktopCookieProjectionPort {
    override val id: String = windowsCookieProjectionId(host.profileDirectory)
    override fun withLease(
        isCurrent: () -> Boolean,
    ): CookieProjectionPort = WindowsCookieProjectionPort(host, isCurrent)
    override suspend fun replaceScope(operationId: String, target: CookieSnapshot): CookieProjectionResult {
        if (SourceSessionMerge.validate(target) != null) return CookieProjectionResult.Unrepresentable
        val records = if (target.scope.isWindowsSiteBrowse()) {
            target.cookies.filterNot { it.isUnseededLegacyCookie() }
        } else {
            target.cookies
        }
        if (records.any {
                it.partitionKey != null || it.partitionKnowledge != CookiePartitionKnowledge.UNPARTITIONED ||
                    it.sameSite == SessionCookieSameSite.UNKNOWN
            }
        ) {
            return CookieProjectionResult.Unrepresentable
        }
        val cookies = records.map { cookie ->
            val domain = checkNotNull(SourceSessionMerge.canonicalCookieDomain(cookie.canonicalDomain))
            WindowsSourceBrowserHost.Cookie(
                cookie.name,
                cookie.value,
                if (cookie.hostOnly) domain else ".$domain",
                cookie.path,
                cookie.expiresAt,
                cookie.secure,
                cookie.httpOnly,
                when (cookie.sameSite) {
                    SessionCookieSameSite.UNSPECIFIED -> -1
                    SessionCookieSameSite.NONE -> 0
                    SessionCookieSameSite.LAX -> 1
                    SessionCookieSameSite.STRICT -> 2
                    else -> return CookieProjectionResult.Unrepresentable
                },
                WindowsSourceBrowserHost.CookiePartitionState.Unpartitioned,
            )
        }
        return try {
            host.replaceCookies(target.scope, cookies, isCurrent)
            CookieProjectionResult.Applied
        } catch (_: WindowsSourceBrowserHost.CookieAttributesUnavailableException) {
            CookieProjectionResult.Unrepresentable
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            CookieProjectionResult.RetryableFailure
        }
    }
}

// The operation journal retains this scope ID when a different source reopens the same native profile.
internal fun windowsSiteBrowseId(sourceId: Long) = "windows-site-browse:$sourceId"

internal fun CookieScope.isWindowsSiteBrowse(): Boolean {
    val sourceId = id.substringAfter(':', "").toLongOrNull() ?: return false
    return sourceId >= 0 && id == windowsSiteBrowseId(sourceId)
}

/** Old HTTP records can stay in the jar even when their browser attributes cannot be reconstructed. */
internal fun SessionCookie.isUnseededLegacyCookie(): Boolean =
    partitionKey == null && partitionKnowledge != CookiePartitionKnowledge.PARTITIONED &&
        (sameSite == SessionCookieSameSite.UNKNOWN || partitionKnowledge == CookiePartitionKnowledge.UNKNOWN)
