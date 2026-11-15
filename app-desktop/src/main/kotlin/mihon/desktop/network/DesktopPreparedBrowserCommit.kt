package mihon.desktop.network

import kotlinx.coroutines.CompletableDeferred
import tachiyomi.domain.source.service.BrowserCommitResult
import tachiyomi.domain.source.service.BrowserPreparedCommit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Local capability handed to the shared login flow; the action claims at actual store admission. */
class DesktopPreparedBrowserCommit(
    private val action: suspend (tryClaim: () -> Boolean) -> BrowserCommitResult,
) : BrowserPreparedCommit {
    private val completion = CompletableDeferred<BrowserCommitResult>()
    private enum class Phase { Pending, Claimed, Finished, Cancelled }
    private val phase = AtomicReference(Phase.Pending)
    private val started = AtomicBoolean()

    override suspend fun apply(callerIsActive: () -> Boolean): BrowserCommitResult {
        if (!started.compareAndSet(false, true) || phase.get() == Phase.Cancelled) return completion.await()
        try {
            val result = action {
                if (!callerIsActive()) {
                    cancel()
                    false
                } else {
                    phase.compareAndSet(Phase.Pending, Phase.Claimed)
                }
            }
            return finish(result)
        } catch (_: Exception) {
            return finish(BrowserCommitResult.Failed)
        } finally {
            // Fatal failures still unblock the native cleanup owner; they continue propagating.
            if (!completion.isCompleted) finish(BrowserCommitResult.Failed)
        }
    }

    override fun cancel(): Boolean {
        if (phase.compareAndSet(Phase.Pending, Phase.Cancelled)) {
            completion.complete(BrowserCommitResult.Cancelled)
            return true
        }
        return phase.get() == Phase.Cancelled
    }

    private suspend fun finish(result: BrowserCommitResult): BrowserCommitResult {
        while (true) {
            val current = phase.get()
            if (current == Phase.Cancelled || current == Phase.Finished) return completion.await()
            val terminal = if (current == Phase.Pending && result is BrowserCommitResult.Applied) {
                BrowserCommitResult.Failed
            } else {
                result
            }
            if (phase.compareAndSet(current, Phase.Finished)) {
                completion.complete(terminal)
                return terminal
            }
        }
    }
    suspend fun awaitResult(): BrowserCommitResult = completion.await()
    override fun toString(): String = "DesktopPreparedBrowserCommit(<opaque>)"
}
