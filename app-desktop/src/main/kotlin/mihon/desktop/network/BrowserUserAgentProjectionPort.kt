package mihon.desktop.network

import eu.kanade.tachiyomi.network.CookieProjectionPort
import eu.kanade.tachiyomi.network.CookieProjectionResult
import eu.kanade.tachiyomi.network.CookieSnapshot

/** Native projection and its proven browser credential identity settle under the same apply gate. */
internal class BrowserUserAgentProjectionPort(
    private val delegate: DesktopCookieProjectionPort,
    private val onApplied: suspend (CookieSnapshot, () -> Boolean) -> Boolean,
    private val isCurrent: () -> Boolean = { true },
) : DesktopCookieProjectionPort {
    override val id: String get() = delegate.id
    override fun withLease(isCurrent: () -> Boolean): CookieProjectionPort =
        BrowserUserAgentProjectionPort(delegate, onApplied) { this.isCurrent() && isCurrent() }
    override suspend fun replaceScope(operationId: String, target: CookieSnapshot): CookieProjectionResult {
        if (!isCurrent()) return CookieProjectionResult.RetryableFailure
        val result = delegate.withLease(isCurrent).replaceScope(operationId, target)
        if (result != CookieProjectionResult.Applied) return result
        if (!isCurrent()) return CookieProjectionResult.RetryableFailure
        return if (onApplied(target, isCurrent) &&
            isCurrent()
        ) {
            CookieProjectionResult.Applied
        } else {
            CookieProjectionResult.Unrepresentable
        }
    }
}
