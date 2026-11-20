package mihon.desktop.extension

import eu.kanade.tachiyomi.network.CookieScope
import mihon.domain.sync.security.SyncSecureStore

/** Shares credential ownership and request draining between return and confirmed local clear. */
class CreativeComicSessionRuntime internal constructor(
    private val store: SyncSecureStore,
    private val gate: CreativeComicRequestGate,
    private val extensions: DesktopExtensionManager,
) {
    private val settlement = CreativeComicMaterialSettlement(store)

    internal suspend fun stageClear(operationId: String): Boolean =
        settlement.stage(operationId, store.read(CreativeComicBrowserStorage.RECORD_KEY), null)

    internal suspend fun finishReturn(operationId: String, committed: Boolean): Boolean =
        finish(operationId, committed)

    internal suspend fun finishClear(
        operationId: String,
        committed: Boolean,
        clearNative: suspend () -> Boolean,
    ): Boolean = finish(operationId, committed) {
        settlement.canContinueClear(operationId) && clearNative()
    }

    private suspend fun finish(
        operationId: String,
        committed: Boolean,
        beforeApplying: suspend () -> Boolean = { true },
    ): Boolean {
        if (!gate.closeAndAwait()) return false
        return try {
            if (committed) {
                extensions.replaceCreativeComicSession {
                    beforeApplying() && settlement.settle(operationId, committed = true)
                }
            } else {
                settlement.settle(operationId, committed = false)
            }
        } finally {
            // The durable Cookie status protects the profile until transaction finish.
            gate.reopen()
        }
    }

    internal companion object {
        const val CLEAR_PARTICIPANT_ID = "creativecomic.clear.v1"
        val CLEAR_SCOPE = CookieScope(
            "source-browser-${CreativeComicBrowserStorage.SOURCE_ID}",
            setOf(CreativeComicBrowserStorage.BROWSER_ORIGIN.host),
        )
    }
}
