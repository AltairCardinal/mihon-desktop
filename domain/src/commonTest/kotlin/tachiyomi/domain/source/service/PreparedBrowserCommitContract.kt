package tachiyomi.domain.source.service

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue

class PreparedBrowserCommitContract {
    fun defaultConsumerCannotBypassItsGuardedCommitter() = runTest {
        var applied = 0
        var cancelled = 0
        val capability = object : BrowserPreparedCommit {
            override suspend fun apply(callerIsActive: () -> Boolean): BrowserCommitResult {
                applied++
                return BrowserCommitResult.Applied(setOf("sid"), 1)
            }
            override fun cancel(): Boolean {
                cancelled++
                return true
            }
        }
        val login = SourceLoginSession(
            BrowserLoginAdapter {
                BrowserOpenResult.Opened(object : BrowserLoginSession {
                    override suspend fun awaitResult() = BrowserLoginResult.PreparedCommit(capability)
                    override fun cancel() {
                        capability.cancel()
                    }
                })
            },
            AuthenticatedSessionCommitter { _, _ -> error("This guarded consumer did not authorize prepared commits") },
        )
        assertEquals(SourceLoginState.CommitFailed, login.login(request()))
        assertEquals(0, applied)
        assertEquals(1, cancelled)
    }

    fun browserRejectionKeepsItsSafeFailureReason() = runTest {
        val login = SourceLoginSession(
            BrowserLoginAdapter { BrowserOpenResult.Rejected(BrowserFailureReason.NetworkContextUnsupported) },
            AuthenticatedSessionCommitter { _, _ -> error("Rejected browser cannot commit") },
        )
        assertEquals(
            SourceLoginState.BrowserRejected(BrowserFailureReason.NetworkContextUnsupported),
            login.login(request()),
        )
    }

    fun appliedCommitDoesNotReplaceTheSessionAgain() = runTest {
        var applied = 0
        var legacy = 0
        val prepared = object : BrowserPreparedCommit {
            override suspend fun apply(callerIsActive: () -> Boolean): BrowserCommitResult {
                assertTrue(callerIsActive())
                applied++
                return BrowserCommitResult.Applied(setOf("sid"), 2)
            }
            override fun cancel() = true
        }
        val login = login(prepared) { legacy++ }
        assertEquals(SourceLoginState.Authenticated(setOf("sid"), 2), login.login(request()))
        assertEquals(1, applied)
        assertEquals(0, legacy)
    }

    fun preparedCancellationAndFailureRemainTruthful() = runTest {
        for ((result, expected) in listOf(
            BrowserCommitResult.Cancelled to SourceLoginState.Cancelled,
            BrowserCommitResult.Failed to SourceLoginState.CommitFailed,
        )) {
            var calls = 0
            val prepared = object : BrowserPreparedCommit {
                override suspend fun apply(callerIsActive: () -> Boolean): BrowserCommitResult {
                    calls++
                    return result
                }
                override fun cancel() = true
            }
            assertEquals(expected, login(prepared) { error("Legacy replacement is forbidden") }.login(request()))
            assertEquals(1, calls)
        }
    }

    fun originalCallerCancellationIsVisibleAtDelayedClaim() = runTest {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var claimed = false
        val prepared = object : BrowserPreparedCommit {
            override suspend fun apply(callerIsActive: () -> Boolean): BrowserCommitResult {
                entered.complete(Unit)
                release.await()
                claimed = callerIsActive()
                return if (claimed) BrowserCommitResult.Applied(setOf("sid"), 1) else BrowserCommitResult.Cancelled
            }
            override fun cancel() = true
        }
        val job = async { login(prepared) { error("Legacy replacement is forbidden") }.login(request()) }
        runCurrent()
        assertTrue(entered.isCompleted)
        job.cancel()
        release.complete(Unit)
        runCurrent()
        job.join()
        assertFalse(claimed)
    }

    private fun request() = SourceLoginRequest("https://example.com/".toHttpUrl(), timeoutMillis = 5_000)

    private fun login(commit: BrowserPreparedCommit, legacy: () -> Unit) = SourceLoginSession(
        BrowserLoginAdapter {
            BrowserOpenResult.Opened(object : BrowserLoginSession {
                override suspend fun awaitResult() = BrowserLoginResult.PreparedCommit(commit)
                override fun cancel() {
                    commit.cancel()
                }
            })
        },
        AuthenticatedSessionCommitter { _, _ -> legacy() },
        allowPreparedCommits = true,
    )
}
