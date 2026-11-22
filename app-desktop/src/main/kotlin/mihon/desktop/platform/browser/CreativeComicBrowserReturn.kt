package mihon.desktop.platform.browser

import eu.kanade.tachiyomi.network.CookieApplyResult
import eu.kanade.tachiyomi.network.CookieRejection
import eu.kanade.tachiyomi.network.CookieSnapshot
import eu.kanade.tachiyomi.network.SourceSessionMerge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import mihon.data.sync.session.CreativeComicAccessContract
import mihon.data.sync.session.CreativeComicAccountProof
import mihon.desktop.extension.CreativeComicBrowserStorage
import mihon.desktop.extension.CreativeComicMaterialSettlement
import mihon.desktop.extension.CreativeComicSessionRuntime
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
    val cookieSnapshot: CookieSnapshot,
    private val isCurrent: () -> Boolean,
    private val stage: suspend () -> Boolean,
    private val runtime: CreativeComicSessionRuntime? = null,
) {
    suspend fun apply(applier: DesktopSourceSessionApplier, claim: () -> Boolean): CookieApplyResult {
        val authorization = runtime?.localChanges?.captureScopeAuthorization()
        suspend fun applyOwned(): CookieApplyResult {
            if (runtime?.canBeginLocalOperation() == false) {
                return CookieApplyResult.Rejected(CookieRejection.NeedsAdapter)
            }
            val result = applier.applyWithMaterial(
                operationId,
                base,
                cookieSnapshot,
                CreativeComicMaterialSettlement.PARTICIPANT_ID,
                stage = stage,
            ) { isCurrent() && claim() }
            if (result is CookieApplyResult.Applied && result.committed && authorization != null) {
                runtime.recordLocalReturn(authorization)
            }
            return result
        }
        return runtime?.withOperation { applyOwned() } ?: applyOwned()
    }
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
    runtime: CreativeComicSessionRuntime? = null,
    reject: (DesktopSourceBrowserFailure) -> Nothing,
): PreparedCreativeComicReturn {
    fun sameCookies(snapshot: CookieSnapshot): Boolean = snapshot.scope == base.scope &&
        snapshot.cookies.size == base.cookies.size && snapshot.cookies.toSet() == base.cookies.toSet() &&
        snapshot.explicitDeletes.isEmpty()
    fun admissibleBrowserCookies(snapshot: CookieSnapshot): Boolean {
        if (snapshot.scope != base.scope || snapshot.epoch != base.epoch || snapshot.revision != base.revision ||
            snapshot.explicitDeletes.isNotEmpty() || SourceSessionMerge.validate(snapshot) != null
        ) {
            return false
        }
        val original = base.cookies.filterNot(CreativeComicAccessContract::isStatisticsCookie)
        val observed = snapshot.cookies.filterNot(CreativeComicAccessContract::isStatisticsCookie)
        return original.size == observed.size && original.toSet() == observed.toSet()
    }
    if (!admissibleBrowserCookies(captured)) reject(DesktopSourceBrowserFailure.CookiesRejected)
    // Token return must preserve the complete original jar, including original expiry and statistics.
    val cookieSnapshot = base.copy(capturedAtMillis = captured.capturedAtMillis)
    val capture = captureToken() ?: reject(DesktopSourceBrowserFailure.SnapshotIncomplete)
    val before = withContext(Dispatchers.IO) { store.read(CreativeComicBrowserStorage.RECORD_KEY) }
    if (!current()) reject(DesktopSourceBrowserFailure.InvalidSource)
    val proof = verifyAccount(capture.value) as? CreativeComicAccountProof.Result.Verified
        ?: reject(DesktopSourceBrowserFailure.CommitFailed)
    fun valid() = current() && proof.expiresAtMillis > System.currentTimeMillis()
    if (!capture.revalidate(::valid)) reject(DesktopSourceBrowserFailure.SnapshotIncomplete)

    val operationId = UUID.randomUUID().toString()
    val settlement = CreativeComicMaterialSettlement(store)
    return PreparedCreativeComicReturn(operationId, base, cookieSnapshot, ::valid, stage = {
        val live = currentCookies()
        live.epoch == base.epoch && sameCookies(live) &&
            browserCookies()?.let(::admissibleBrowserCookies) == true &&
            capture.revalidate(::valid) &&
            settlement.stage(operationId, before, capture.value)
    }, runtime = runtime)
}
