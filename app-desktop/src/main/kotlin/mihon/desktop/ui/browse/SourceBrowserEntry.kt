package mihon.desktop.ui.browse

import eu.kanade.tachiyomi.network.SourceOperationPhase
import eu.kanade.tachiyomi.network.guardSourceOperation
import eu.kanade.tachiyomi.network.rethrowSourceControlFailure
import eu.kanade.tachiyomi.source.Source
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import mihon.desktop.network.SourceBrowserOpenException
import mihon.desktop.network.SourceBrowserOpenFailure
import tachiyomi.i18n.MR
import tachiyomi.i18n.session.SourceSessionMR

/** Ordinary browsing has no authority to retry a failed source request. */
fun interface SourceBrowserEntryPort {
    suspend fun open(sourceId: Long, source: Source, url: String): Result<Unit>
}

internal suspend fun openSourceBrowserEntry(
    entry: SourceBrowserEntryPort?,
    sourceId: Long,
    source: Source,
    url: () -> String,
): Result<Unit> = withContext(Dispatchers.IO) {
    if (entry == null) return@withContext Result.failure(IllegalStateException("Internal browser unavailable"))
    try {
        entry.open(sourceId, source, guardSourceOperation(SourceOperationPhase.METADATA, url))
    } catch (error: Exception) {
        error.rethrowSourceControlFailure()
        Result.failure(error)
    }
}

internal fun sourceBrowserEntryFailureMessage(error: Throwable?): String =
    when ((error as? SourceBrowserOpenException)?.reason) {
        SourceBrowserOpenFailure.NetworkContextUnsupported ->
            SourceSessionMR.strings.desktop_source_browser_network_unsupported.localized()
        SourceBrowserOpenFailure.RuntimeMissing -> SourceSessionMR.strings.desktop_source_browser_runtime_missing.localized()
        else -> MR.strings.desktop_source_login_browser_unavailable.localized()
    }
