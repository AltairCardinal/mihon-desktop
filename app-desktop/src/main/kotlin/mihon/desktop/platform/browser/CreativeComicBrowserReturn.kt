package mihon.desktop.platform.browser

import eu.kanade.tachiyomi.network.CookieApplyResult
import eu.kanade.tachiyomi.network.CookieSnapshot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import mihon.data.sync.session.CreativeComicAccountProof
import mihon.desktop.extension.CreativeComicBrowserStorage
import mihon.desktop.extension.CreativeComicMaterialSettlement
import mihon.desktop.network.DesktopSourceSessionApplier
import mihon.domain.sync.security.SyncSecureStore
import java.util.UUID

/** A captured value and revalidation against its original native document. */
internal class CreativeComicBrowserCapture(
    val value: String,
    val revalidate: suspend (() -> Boolean) -> Boolean,
) {
    override fun toString() = "CreativeComicBrowserCapture(<redacted>)"
}

internal class PreparedCreativeComicReturn(
    val operationId: String,
    private val base: CookieSnapshot,
    private val captured: CookieSnapshot,
    private val isCurrent: () -> Boolean,
    private val stage: suspend () -> Boolean,
) {
    suspend fun apply(applier: DesktopSourceSessionApplier, claim: () -> Boolean): CookieApplyResult =
        applier.applyWithMaterial(
            operationId,
            base,
            captured,
            CreativeComicMaterialSettlement.PARTICIPANT_ID,
            stage = stage,
        ) { isCurrent() && claim() }
}

internal suspend fun prepareCreativeComicMaterial(
    store: SyncSecureStore,
    base: CookieSnapshot,
    captured: CookieSnapshot,
    current: () -> Boolean,
    currentCookies: () -> CookieSnapshot,
    browserCookies: suspend () -> CookieSnapshot?,
    captureToken: suspend () -> CreativeComicBrowserCapture?,
    verifyAccount: suspend (String) -> CreativeComicAccountProof.Result,
    reject: (DesktopSourceBrowserFailure) -> Nothing,
): PreparedCreativeComicReturn {
    fun sameCookies(snapshot: CookieSnapshot): Boolean = snapshot.scope == base.scope &&
        snapshot.cookies.size == base.cookies.size && snapshot.cookies.toSet() == base.cookies.toSet() &&
        snapshot.explicitDeletes.isEmpty()
    if (!sameCookies(captured)) reject(DesktopSourceBrowserFailure.CookiesRejected)
    val capture = captureToken() ?: reject(DesktopSourceBrowserFailure.SnapshotIncomplete)
    val before = withContext(Dispatchers.IO) { store.read(CreativeComicBrowserStorage.RECORD_KEY) }
    if (!current()) reject(DesktopSourceBrowserFailure.InvalidSource)
    val proof = verifyAccount(capture.value) as? CreativeComicAccountProof.Result.Verified
        ?: reject(DesktopSourceBrowserFailure.CommitFailed)
    fun valid() = current() && proof.expiresAtMillis > System.currentTimeMillis()
    if (!capture.revalidate(::valid)) reject(DesktopSourceBrowserFailure.SnapshotIncomplete)

    val operationId = UUID.randomUUID().toString()
    val settlement = CreativeComicMaterialSettlement(store)
    return PreparedCreativeComicReturn(operationId, base, captured, ::valid) {
        val live = currentCookies()
        live.epoch == base.epoch && sameCookies(live) &&
            browserCookies()?.let(::sameCookies) == true &&
            capture.revalidate(::valid) &&
            settlement.stage(operationId, before, capture.value)
    }
}
