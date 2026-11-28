package mihon.desktop.network

import eu.kanade.tachiyomi.network.CookieProjectionPort
import eu.kanade.tachiyomi.network.CookieSnapshot

/** Cookie access belongs to the active native browser. The shared controller owns the merge and commit. */
interface DesktopSourceBrowserCookies {
    fun projectionPort(): DesktopCookieProjectionPort

    /** Returns null when the native snapshot cannot establish complete coverage. */
    suspend fun captureForReturn(base: CookieSnapshot): CookieSnapshot?

    suspend fun requestPolicyFailed(): Boolean
}

/** An adapter must check the lease at native admission, after any queue or monitor wait. */
interface DesktopCookieProjectionPort : CookieProjectionPort {
    /** Creates an inert lease binding without entering the engine or evaluating the predicate. */
    fun withLease(isCurrent: () -> Boolean): CookieProjectionPort
}
