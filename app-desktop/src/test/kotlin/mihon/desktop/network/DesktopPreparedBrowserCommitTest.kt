package mihon.desktop.network

import eu.kanade.tachiyomi.source.Source
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tachiyomi.domain.source.service.AuthenticatedSession
import tachiyomi.domain.source.service.AuthenticatedSessionCommitter
import tachiyomi.domain.source.service.BrowserCommitResult
import tachiyomi.domain.source.service.BrowserFailureReason
import tachiyomi.domain.source.service.BrowserLoginResult
import tachiyomi.domain.source.service.SourceLoginRequest
import tachiyomi.domain.source.service.SourceLoginState

class DesktopPreparedBrowserCommitTest {
    @Test
    fun `external ticket completion notifies native ownership without another return`() = runTest {
        for (manual in listOf(false, true)) {
            val registered = DesktopBrowserLoginCompletion().register()
            var observed = 0
            val watch = registered.ticket.observeTerminal { observed++ }
            if (manual) {
                assertTrue(registered.ticket.complete(AuthenticatedSession(emptyList())))
            } else {
                assertTrue(registered.ticket.cancel())
            }
            assertEquals(1, observed)
            assertFalse(registered.ticket.isActive)
            watch.close()
            registered.ticket.observeTerminal { observed++ }.close()
            assertEquals(2, observed, "Late ownership registration must immediately see a terminal ticket")
        }
    }

    @Test
    fun `native rejection retains the safe typed network reason`() = runTest {
        val factory = DesktopSourceLoginSessionFactory(
            AuthenticatedSessionCommitter { _, _ -> error("No session was supplied") },
            nativeBrowserOpener = DesktopNativeBrowserLoginOpener { _, _, _ ->
                throw SourceBrowserOpenException(SourceBrowserOpenFailure.NetworkContextUnsupported)
            },
        )
        val login = factory.create({ true }, {}, DesktopSourceLoginContext(77, mockk()))
        assertEquals(
            SourceLoginState.BrowserRejected(BrowserFailureReason.NetworkContextUnsupported),
            login.login(SourceLoginRequest("https://example.com/".toHttpUrl(), timeoutMillis = 5_000)),
        )
    }

    @Test
    fun `source context selects the native provider and forwards the exact original source`() = runTest {
        val source = mockk<Source>()
        val context = DesktopSourceLoginContext(77, source)
        var received: DesktopSourceLoginContext? = null
        val factory = DesktopSourceLoginSessionFactory(
            AuthenticatedSessionCommitter { _, _ -> error("No session was supplied") },
            nativeBrowserOpener = DesktopNativeBrowserLoginOpener { selected, _, ticket ->
                received = selected
                ticket.cancel()
                true
            },
        )
        val login = factory.create({ true }, {}, sourceContext = context)
        assertEquals(
            SourceLoginState.Cancelled,
            login.login(SourceLoginRequest("https://example.com/".toHttpUrl(), timeoutMillis = 5_000)),
        )
        assertTrue(received === context)
    }

    @Test
    fun `an explicitly supplied legacy opener keeps its original semantics with source context`() = runTest {
        var legacy = 0
        var native = 0
        val factory = DesktopSourceLoginSessionFactory(
            AuthenticatedSessionCommitter { _, _ -> },
            browserOpener = DesktopBrowserOpener { _, ticket ->
                legacy++
                ticket.cancel()
                true
            },
            nativeBrowserOpener = DesktopNativeBrowserLoginOpener { _, _, _ ->
                native++
                false
            },
        )
        val login = factory.create({ true }, {}, DesktopSourceLoginContext(77, mockk()))
        assertEquals(
            SourceLoginState.Cancelled,
            login.login(SourceLoginRequest("https://example.com/".toHttpUrl(), timeoutMillis = 5_000)),
        )
        assertEquals(1, legacy)
        assertEquals(0, native)
    }

    @Test
    fun `prepared ticket waits for one real apply and acknowledges its result once`() = runTest {
        var calls = 0
        var terminals = 0
        val registered = DesktopBrowserLoginCompletion().register { terminals++ }
        val expected = BrowserCommitResult.Applied(setOf("sid"), 1)
        val commit = DesktopPreparedBrowserCommit { claim ->
            assertTrue(claim())
            calls++
            expected
        }
        assertTrue(registered.ticket.prepare(commit))
        val prepared = assertInstanceOf(BrowserLoginResult.PreparedCommit::class.java, registered.session.awaitResult())
        assertEquals(0, calls)
        assertEquals(0, terminals)
        assertEquals(expected, prepared.commit.apply { true })
        assertEquals(expected, commit.awaitResult())
        assertEquals(expected, prepared.commit.apply { true })
        assertEquals(1, calls)
        assertEquals(1, terminals)
        assertFalse(registered.ticket.cancel())
    }

    @Test
    fun `delivered prepared ticket remains cancellable before actual local claim`() = runTest {
        var writes = 0
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val registered = DesktopBrowserLoginCompletion().register()
        val commit = DesktopPreparedBrowserCommit { claim ->
            entered.complete(Unit)
            release.await()
            if (claim()) {
                writes++
                BrowserCommitResult.Applied(setOf("sid"), 1)
            } else {
                BrowserCommitResult.Cancelled
            }
        }
        assertTrue(registered.ticket.prepare(commit))
        val prepared = assertInstanceOf(BrowserLoginResult.PreparedCommit::class.java, registered.session.awaitResult())
        val execution = async { prepared.commit.apply { true } }
        runCurrent()
        assertTrue(entered.isCompleted)
        assertTrue(registered.ticket.cancel())
        assertEquals(BrowserCommitResult.Cancelled, commit.awaitResult())
        release.complete(Unit)
        assertEquals(BrowserCommitResult.Cancelled, execution.await())
        assertEquals(0, writes)
    }

    @Test
    fun `claimed prepared ticket rejects cancellation and waits for the actual result`() = runTest {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val registered = DesktopBrowserLoginCompletion().register()
        val expected = BrowserCommitResult.Applied(setOf("sid"), 1)
        val commit = DesktopPreparedBrowserCommit { claim ->
            assertTrue(claim())
            entered.complete(Unit)
            release.await()
            expected
        }
        assertTrue(registered.ticket.prepare(commit))
        val prepared = assertInstanceOf(BrowserLoginResult.PreparedCommit::class.java, registered.session.awaitResult())
        val execution = async { prepared.commit.apply { true } }
        runCurrent()
        assertTrue(entered.isCompleted)
        assertFalse(registered.ticket.cancel())
        val ack = async { commit.awaitResult() }
        runCurrent()
        assertFalse(ack.isCompleted)
        release.complete(Unit)
        assertEquals(expected, execution.await())
        assertEquals(expected, ack.await())
    }
}
