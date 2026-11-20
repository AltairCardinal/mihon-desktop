package eu.kanade.tachiyomi.network

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.coroutines.CoroutineContext

class CookieApplyTransactionTest {
    @Test
    fun `material participant settles after native projection with the inspected commit proof`() = runTest {
        for (committed in listOf(false, true)) {
            val store = ControlledStore().also {
                it.pending(committed)
                it.active = it.active!!.copy(materialParticipantId = "material-owner")
            }
            val port = ControlledProjection()
            val calls = mutableListOf<Pair<String, Boolean>>()
            val participant = CookieApplyMaterialParticipant { operationId, proof ->
                assertEquals(1, port.targets.size)
                assertEquals(0, store.finishes)
                assertInstanceOf(CookieApplyStatus.Blocked::class.java, store.status.value)
                calls += operationId to proof
                true
            }
            val transaction = CookieApplyTransaction(
                store,
                { port },
                StandardTestDispatcher(testScheduler),
                materialParticipantResolver = { participant },
            )
            val result = assertInstanceOf(CookieApplyResult.Applied::class.java, transaction.recover())
            assertEquals(committed, result.committed)
            assertEquals(listOf("attempt" to committed), calls)
            assertEquals(1, store.finishes)
        }
    }

    @Test
    fun `missing and failing material participants preserve the pending gate`() = runTest {
        val failures = listOf<CookieApplyMaterialParticipant?>(
            null,
            CookieApplyMaterialParticipant { _, _ -> false },
            CookieApplyMaterialParticipant { _, _ -> error("Fixture settlement failure") },
        )
        for (participant in failures) {
            val store = ControlledStore().also {
                it.pending(committed = true)
                it.active = it.active!!.copy(materialParticipantId = "material-owner")
            }
            val port = ControlledProjection()
            val transaction = CookieApplyTransaction(
                store,
                { port },
                StandardTestDispatcher(testScheduler),
                materialParticipantResolver = { participant },
            )
            assertInstanceOf(CookieApplyResult.Pending::class.java, transaction.recover())
            assertInstanceOf(CookieApplyStatus.Blocked::class.java, store.status.value)
            assertEquals(0, store.finishes)
        }
    }

    @Test
    fun `replaced material participant cannot release the pending gate`() = runTest {
        val store = ControlledStore().also {
            it.pending(committed = true)
            it.active = it.active!!.copy(materialParticipantId = "material-owner")
        }
        val replacement = CookieApplyMaterialParticipant { _, _ -> true }
        lateinit var binding: CookieApplyMaterialParticipant
        binding = CookieApplyMaterialParticipant { _, _ ->
            binding = replacement
            true
        }
        val port = ControlledProjection()
        val transaction = CookieApplyTransaction(
            store,
            { port },
            StandardTestDispatcher(testScheduler),
            materialParticipantResolver = { binding },
        )
        assertInstanceOf(CookieApplyResult.Pending::class.java, transaction.recover())
        assertEquals(0, store.finishes)
    }

    @Test
    fun `attempt claim is checked only after queued IO and rejects before preparation`() = runTest {
        val store = ControlledStore()
        val port = ControlledProjection()
        val io = QueuedDispatcher()
        var permitted = true
        var claims = 0
        val transaction = CookieApplyTransaction(store, { port }, io)
        val result = async {
            transaction.apply("attempt", port.id, oldSnapshot(), newSnapshot()) {
                claims++
                permitted
            }
        }
        runCurrent()
        assertEquals(0, claims)
        assertEquals(1, io.tasks.size)
        permitted = false
        io.runNext()
        runCurrent()
        assertEquals(CookieApplyResult.Cancelled, result.await())
        assertEquals(1, claims)
        assertEquals(0, store.prepares)
        assertEquals(0, store.commits)
    }

    @Test
    fun `attempt cancellation after actual preparation cannot undo the claimed result`() = runTest {
        val store = ControlledStore()
        val port = ControlledProjection()
        var permitted = true
        var claims = 0
        store.onPrepared = { permitted = false }
        val transaction = CookieApplyTransaction(store, { port }, StandardTestDispatcher(testScheduler))
        assertInstanceOf(
            CookieApplyResult.Applied::class.java,
            transaction.apply("attempt", port.id, oldSnapshot(), newSnapshot()) {
                claims++
                permitted
            },
        )
        assertEquals(1, claims)
        assertEquals(1, store.prepares)
        assertEquals(1, store.commits)
    }

    @Test
    fun `failed native projection keeps the committed authority gated and retries without committing twice`() =
        runTest {
            val store = ControlledStore()
            val port = ControlledProjection()
            port.next = CookieProjectionResult.RetryableFailure
            val transaction = CookieApplyTransaction(store, { port }, StandardTestDispatcher(testScheduler))
            val first = transaction.apply("attempt", port.id, oldSnapshot(), newSnapshot())
            assertInstanceOf(CookieApplyResult.Pending::class.java, first)
            assertEquals("new", store.authority.cookies.single().value)
            assertTrue(store.status.value.blocks("https://reader.example.com/".toHttpUrl()))
            assertEquals(0, store.finishes)
            port.next = CookieProjectionResult.Applied
            assertInstanceOf(CookieApplyResult.Applied::class.java, transaction.retry())
            assertEquals(1, store.prepares)
            assertEquals(1, store.commits)
            assertEquals(2, port.targets.size)
            assertEquals(port.targets.first(), port.targets.last())
            assertEquals(CookieApplyStatus.Ready, store.status.value)
        }

    @Test
    fun `scope gate covers shared parent siblings and uncertain profile repair but not another site`() {
        val record = record().copy(domains = setOf(CookieApplyDomain("example.com", true)))
        val blocked = CookieApplyStatus.Blocked(record)
        assertTrue(blocked.blocks("https://reader.example.com/".toHttpUrl()))
        assertTrue(blocked.blocks("https://api.example.com/".toHttpUrl()))
        assertFalse(blocked.blocks("https://example.com.evil.test/".toHttpUrl()))
        assertFalse(blocked.blocks("https://other.test/".toHttpUrl()))
        assertTrue(CookieApplyStatus.RepairRequired(null).blocks("https://other.test/".toHttpUrl()))
        assertFalse(CookieApplyStatus.Ready.blocks("https://reader.example.com/".toHttpUrl()))
    }

    @Test
    fun `preclaim cancellation performs zero preparation mutation or projection`() = runTest {
        val store = ControlledStore()
        val port = ControlledProjection()
        val transaction = CookieApplyTransaction(store, { port }, StandardTestDispatcher(testScheduler))
        val job =
            launch(start = CoroutineStart.LAZY) { transaction.apply("attempt", port.id, oldSnapshot(), newSnapshot()) }
        job.cancel()
        job.start()
        job.join()
        assertEquals(0, store.prepares)
        assertEquals(0, store.commits)
        assertTrue(port.targets.isEmpty())
    }

    @Test
    fun `cancellation after preparation claim waits for real projection and preserves its completed result`() =
        runTest {
            val store = ControlledStore()
            val port = ControlledProjection()
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            port.action = {
                started.complete(Unit)
                release.await()
                CookieProjectionResult.Applied
            }
            val transaction = CookieApplyTransaction(store, { port }, StandardTestDispatcher(testScheduler))
            var result: CookieApplyResult? = null
            lateinit var job: Job
            store.onPrepared = { job.cancel() }
            job =
                launch(start = CoroutineStart.LAZY) {
                    result =
                        transaction.apply("attempt", port.id, oldSnapshot(), newSnapshot())
                }
            job.start()
            runCurrent()
            assertTrue(started.isCompleted, "claimed application must reach the actual projection port")
            started.await()
            assertFalse(job.isCompleted)
            assertEquals(1, store.commits)
            release.complete(Unit)
            job.join()
            assertInstanceOf(CookieApplyResult.Applied::class.java, result)
            assertEquals(CookieApplyStatus.Ready, store.status.value)
        }

    @Test
    fun `missing mismatched or detached adapter never releases native ownership`() = runTest {
        val store = ControlledStore().also { it.pending(committed = true) }
        val original = ControlledProjection()
        var registered: CookieProjectionPort? = null
        val transaction = CookieApplyTransaction(store, { registered }, StandardTestDispatcher(testScheduler))
        val missing = transaction.retry() as CookieApplyResult.Pending
        assertEquals(CookieApplyPendingReason.AdapterUnavailable, missing.reason)
        registered = ControlledProjection("another-profile")
        assertInstanceOf(CookieApplyResult.Pending::class.java, transaction.retry())
        assertTrue(original.targets.isEmpty())
        registered = original
        original.action = {
            registered = ControlledProjection()
            CookieProjectionResult.Applied
        }
        val detached = transaction.retry() as CookieApplyResult.Pending
        assertEquals(CookieApplyPendingReason.AdapterUnavailable, detached.reason)
        assertEquals(0, store.finishes)
        assertInstanceOf(CookieApplyStatus.Blocked::class.java, store.status.value)
    }

    @Test
    fun `in flight HTTP mutation prevents completion and retry projects the current authority`() = runTest {
        val store = ControlledStore()
        val port = ControlledProjection()
        store.finishResults += false
        port.action = {
            store.authority = store.authority.copy(revision = 3, cookies = listOf(cookie("in-flight-http")))
            CookieProjectionResult.Applied
        }
        val transaction = CookieApplyTransaction(store, { port }, StandardTestDispatcher(testScheduler))
        val changed = transaction.apply("attempt", port.id, oldSnapshot(), newSnapshot()) as CookieApplyResult.Pending
        assertEquals(CookieApplyPendingReason.AuthorityChanged, changed.reason)
        port.action = null
        val retry = transaction.retry() as CookieApplyResult.Applied
        assertEquals("in-flight-http", retry.snapshot.cookies.single().value)
        assertEquals("in-flight-http", port.targets.last().cookies.single().value)
        assertEquals(1, store.commits)
    }

    @Test
    fun `restart recovery uses strict current durable authority and does not replay original commit`() = runTest {
        val store = ControlledStore().also {
            it.pending(committed = true)
            it.authority = newSnapshot().copy(epoch = "new-process", cookies = emptyList())
        }
        val port = ControlledProjection()
        val transaction = CookieApplyTransaction(store, { port }, StandardTestDispatcher(testScheduler))
        val recovered = transaction.recover() as CookieApplyResult.Applied
        assertEquals("new-process", recovered.snapshot.epoch)
        assertTrue(port.targets.single().cookies.isEmpty())
        assertEquals(0, store.prepares)
        assertEquals(0, store.commits)
    }

    @Test
    fun `prepared marker without master receipt cleans native state but never claims the import committed`() = runTest {
        val store = ControlledStore().also { it.pending(committed = false) }
        val port = ControlledProjection()
        val transaction = CookieApplyTransaction(store, { port }, StandardTestDispatcher(testScheduler))
        val recovered = transaction.recover() as CookieApplyResult.Applied
        assertFalse(recovered.committed)
        assertEquals("old", port.targets.single().cookies.single().value)
        assertEquals(0, store.commits)
    }

    @Test
    fun `unrepresentable projection and damaged master remain fail closed`() = runTest {
        val store = ControlledStore()
        val port = ControlledProjection().also { it.next = CookieProjectionResult.Unrepresentable }
        val transaction = CookieApplyTransaction(store, { port }, StandardTestDispatcher(testScheduler))
        val result = transaction.apply("attempt", port.id, oldSnapshot(), newSnapshot()) as CookieApplyResult.Pending
        assertEquals(CookieApplyPendingReason.Unrepresentable, result.reason)
        assertEquals(0, store.finishes)
        store.broken = true
        assertInstanceOf(CookieApplyResult.RepairRequired::class.java, transaction.recover())
        assertEquals(1, port.targets.size)
    }

    @Test
    fun `only explicit master only records can finish without a native adapter`() = runTest {
        val store = ControlledStore()
        val port = ControlledProjection()
        val transaction = CookieApplyTransaction(store, { port }, StandardTestDispatcher(testScheduler))
        val result = transaction.apply("attempt", null, oldSnapshot(), newSnapshot()) as CookieApplyResult.Applied
        assertTrue(result.committed)
        assertTrue(port.targets.isEmpty())
        assertEquals(1, store.finishes)
    }

    @Test
    fun `one workflow owns projection while a cancelled queued retry does no work`() = runTest {
        val store = ControlledStore()
        val port = ControlledProjection()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        port.action = {
            entered.complete(Unit)
            release.await()
            CookieProjectionResult.Applied
        }
        val transaction = CookieApplyTransaction(store, { port }, StandardTestDispatcher(testScheduler))
        val first = async { transaction.apply("attempt", port.id, oldSnapshot(), newSnapshot()) }
        runCurrent()
        assertTrue(entered.isCompleted, "application must start its first projection")
        entered.await()
        val queued = launch { transaction.retry() }
        runCurrent()
        queued.cancel()
        queued.join()
        assertEquals(1, port.targets.size)
        release.complete(Unit)
        assertInstanceOf(CookieApplyResult.Applied::class.java, first.await())
    }

    @Test
    fun `retired owner cannot claim preparation or inspect recovery`() = runTest {
        val store = ControlledStore()
        val port = ControlledProjection()
        val transaction = CookieApplyTransaction(store, { port }, StandardTestDispatcher(testScheduler), { false })
        assertEquals(CookieApplyResult.OwnerClosed, transaction.apply("attempt", port.id, oldSnapshot(), newSnapshot()))
        assertEquals(CookieApplyResult.OwnerClosed, transaction.recover())
        assertEquals(0, store.prepares)
        assertEquals(0, store.inspections)
        assertTrue(port.targets.isEmpty())
    }

    @Test
    fun `queued unclaimed retry rechecks owner retirement after taking workflow ownership`() = runTest {
        val store = ControlledStore()
        val port = ControlledProjection()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var active = true
        port.action = {
            entered.complete(Unit)
            release.await()
            CookieProjectionResult.Applied
        }
        val transaction = CookieApplyTransaction(store, { port }, StandardTestDispatcher(testScheduler), { active })
        val first = async { transaction.apply("attempt", port.id, oldSnapshot(), newSnapshot()) }
        runCurrent()
        assertTrue(entered.isCompleted)
        val queued = async { transaction.retry() }
        runCurrent()
        active = false
        release.complete(Unit)
        first.await()
        assertEquals(CookieApplyResult.OwnerClosed, queued.await())
        assertEquals(1, store.prepares)
        assertEquals(1, port.targets.size)
    }

    @Test
    fun `retirement while local IO is queued cannot claim a later prepared write`() = runTest {
        val store = ControlledStore()
        val port = ControlledProjection()
        val io = QueuedDispatcher()
        var active = true
        val transaction = CookieApplyTransaction(store, { port }, io, { active })
        val result = async { transaction.apply("attempt", port.id, oldSnapshot(), newSnapshot()) }
        runCurrent()
        assertEquals(1, io.tasks.size)
        assertEquals(0, store.prepares)
        active = false
        io.runNext()
        runCurrent()
        assertEquals(CookieApplyResult.OwnerClosed, result.await())
        assertEquals(0, store.prepares)
        assertTrue(io.tasks.isEmpty())
    }

    @Test
    fun `caller cancellation while local IO is queued performs zero prepared writes`() = runTest {
        val store = ControlledStore()
        val port = ControlledProjection()
        val io = QueuedDispatcher()
        val transaction = CookieApplyTransaction(store, { port }, io)
        val job = launch { transaction.apply("attempt", port.id, oldSnapshot(), newSnapshot()) }
        runCurrent()
        assertEquals(1, io.tasks.size)
        job.cancel()
        io.runNext()
        runCurrent()
        job.join()
        assertEquals(0, store.prepares)
        assertTrue(port.targets.isEmpty())
        assertTrue(io.tasks.isEmpty())
    }

    private class QueuedDispatcher : CoroutineDispatcher() {
        val tasks = ArrayDeque<Runnable>()
        override fun dispatch(context: CoroutineContext, block: Runnable) {
            tasks.addLast(block)
        }
        fun runNext() {
            tasks.removeFirst().run()
        }
    }

    private class ControlledProjection(override val id: String = "native-profile") : CookieProjectionPort {
        val targets = mutableListOf<CookieSnapshot>()
        var next = CookieProjectionResult.Applied
        var action: (suspend (CookieSnapshot) -> CookieProjectionResult)? = null
        override suspend fun replaceScope(operationId: String, target: CookieSnapshot): CookieProjectionResult {
            targets += target
            return action?.invoke(target) ?: next
        }
    }

    private class ControlledStore : CookieApplyStore {
        private val mutableStatus = MutableStateFlow<CookieApplyStatus>(CookieApplyStatus.Ready)
        override val status = mutableStatus.asStateFlow()
        var authority = oldSnapshot()
        var active: CookieApplyRecord? = null
        var committed = false
        var broken = false
        var prepares = 0
        var commits = 0
        var finishes = 0
        var inspections = 0
        var onPrepared: (() -> Unit)? = null
        val finishResults = ArrayDeque<Boolean>()
        private var proposed = newSnapshot()

        override fun prepare(
            operationId: String,
            projectionId: String?,
            base: CookieSnapshot,
            web: CookieSnapshot,
        ): CookieApplyPrepareResult {
            prepares++
            proposed = web
            active = record().copy(operationId = operationId, projectionId = projectionId)
            mutableStatus.value = CookieApplyStatus.Blocked(checkNotNull(active))
            onPrepared?.invoke()
            return CookieApplyPrepareResult.Prepared(checkNotNull(active))
        }

        override fun commit(record: CookieApplyRecord): CookieApplyCommitResult {
            commits++
            authority = proposed.copy(revision = 2)
            committed = true
            active = record.copy(phase = CookieApplyPhase.NativeApplyPending, committedRevision = 2)
            mutableStatus.value = CookieApplyStatus.Blocked(checkNotNull(active))
            return CookieApplyCommitResult.Committed(checkNotNull(active))
        }

        override fun inspect(operationId: String?): CookieApplyInspection {
            inspections++
            return when {
                broken -> CookieApplyInspection.RepairRequired(null)
                active == null -> CookieApplyInspection.Empty
                else -> CookieApplyInspection.Target(checkNotNull(active), authority, committed)
            }
        }

        override fun finish(record: CookieApplyRecord, target: CookieSnapshot): Boolean {
            finishes++
            val result = if (finishResults.isEmpty()) true else finishResults.removeFirst()
            if (result) {
                active = null
                mutableStatus.value = CookieApplyStatus.Ready
            }
            return result
        }

        override fun repair(record: CookieApplyRecord?) {
            mutableStatus.value = CookieApplyStatus.RepairRequired(record)
        }

        fun pending(committed: Boolean) {
            this.committed = committed
            active =
                record().copy(phase = if (committed) CookieApplyPhase.NativeApplyPending else CookieApplyPhase.Prepared)
            mutableStatus.value = CookieApplyStatus.Blocked(checkNotNull(active))
            if (committed) authority = newSnapshot()
        }
    }

    companion object {
        private val scope = CookieScope("scope", setOf("reader.example.com"))
        private fun record() = CookieApplyRecord(
            "attempt",
            scope,
            setOf(CookieApplyDomain("reader.example.com", false)),
            CookieApplyPhase.Prepared,
            "native-profile",
        )
        private fun cookie(
            value: String,
        ) = SessionCookie("sid", value, "reader.example.com", true, "/", null, true, true, SessionCookieSameSite.LAX)
        private fun oldSnapshot() = CookieSnapshot(
            scope,
            1,
            "epoch",
            1,
            listOf(cookie("old")),
            CookieCoverage.FullDomains(scope.allowedHosts),
        )
        private fun newSnapshot() = oldSnapshot().copy(cookies = listOf(cookie("new")))
    }
}
