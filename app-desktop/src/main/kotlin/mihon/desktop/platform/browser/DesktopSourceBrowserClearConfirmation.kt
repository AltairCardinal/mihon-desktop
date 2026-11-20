package mihon.desktop.platform.browser

import eu.kanade.tachiyomi.network.CookieScope
import java.util.concurrent.atomic.AtomicBoolean

data class DesktopSourceBrowserRelatedSource(val id: Long, val name: String)

/** Display metadata and an instance-bound, one-use authorization; never carries Cookie values. */
class DesktopSourceBrowserClearConfirmation internal constructor(
    val displayHost: String,
    val domains: Set<String>,
    val relatedSources: List<DesktopSourceBrowserRelatedSource>,
    internal val owner: Any,
    internal val scope: CookieScope,
    internal val revision: Long,
    internal val epoch: String,
    internal val phase: DesktopSourceBrowserSession.Phase,
    internal val actionToken: Any? = null,
    internal val includesCreativeComicAccount: Boolean = false,
) {
    internal val consumed = AtomicBoolean()
    override fun toString(): String = "DesktopSourceBrowserClearConfirmation(<redacted>)"
}
