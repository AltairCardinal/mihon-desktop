package mihon.desktop.network

import eu.kanade.tachiyomi.network.CookiePartitionKnowledge
import eu.kanade.tachiyomi.network.CookieProjectionPort
import eu.kanade.tachiyomi.network.CookieProjectionResult
import eu.kanade.tachiyomi.network.CookieSnapshot
import eu.kanade.tachiyomi.network.SessionCookieSameSite
import eu.kanade.tachiyomi.network.SourceSessionMerge
import kotlinx.coroutines.CancellationException

/** An adapter must check the lease at its actual native execution admission, after any queue/monitor wait. */
interface DesktopCookieProjectionPort : CookieProjectionPort {
    /** Creates an inert lease binding; it must not start an engine or evaluate the predicate during construction. */
    fun withLease(isCurrent: () -> Boolean): CookieProjectionPort
}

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
        if (SourceSessionMerge.validate(target) != null || target.cookies.any {
                it.partitionKey != null || it.partitionKnowledge != CookiePartitionKnowledge.UNPARTITIONED ||
                    it.sameSite == SessionCookieSameSite.UNKNOWN
            }
        ) {
            return CookieProjectionResult.Unrepresentable
        }
        val cookies = target.cookies.map { cookie ->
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
