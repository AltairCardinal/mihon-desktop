package mihon.data.sync

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mihon.data.sync.http.InMemorySyncMetrics
import mihon.data.sync.http.NoopSyncMetrics
import mihon.data.sync.http.SyncMetrics
import mihon.data.sync.inbox.SyncInboxStore
import mihon.data.sync.runtime.StoredSyncMaterial
import mihon.data.sync.runtime.StoredSyncSetup
import mihon.data.sync.runtime.SyncPanelAction
import mihon.data.sync.runtime.SyncPanelPage
import mihon.data.sync.runtime.SyncProgressDirection
import mihon.data.sync.runtime.SyncRunState
import mihon.data.sync.runtime.SyncRuntime
import mihon.data.sync.runtime.SyncSpaceRecoveryReason
import mihon.data.sync.transport.GitHubSyncTransport
import mihon.data.sync.transport.SyncBatchSyncService
import mihon.data.sync.transport.SyncSnapshotManifestBinding
import mihon.data.sync.transport.SyncSnapshotManifestStore
import mihon.domain.sync.SyncBatch
import mihon.domain.sync.SyncCategory
import mihon.domain.sync.SyncEffect
import mihon.domain.sync.SyncEffectKind
import mihon.domain.sync.SyncEventEnvelope
import mihon.domain.sync.SyncField
import mihon.domain.sync.SyncObjectKey
import mihon.domain.sync.SyncObjectType
import mihon.domain.sync.SyncOrigin
import mihon.domain.sync.auth.GitHubAccessToken
import mihon.domain.sync.auth.GitHubAuthEndpoints
import mihon.domain.sync.crypto.SyncRecoveryCodec
import mihon.domain.sync.runtime.SyncRunProblem
import mihon.domain.sync.runtime.SyncRunStatus
import mihon.domain.sync.runtime.SyncTrigger
import mihon.domain.sync.security.SyncSecureStore
import mihon.domain.sync.security.SyncSecureStoreException
import mihon.domain.sync.transport.SyncInitializationStage
import mihon.domain.sync.transport.SyncRepository
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.RecordedRequest
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okio.Path.Companion.toPath
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.DesktopPreferenceStore
import tachiyomi.core.common.preference.Preference
import tachiyomi.data.Database
import tachiyomi.data.DatabaseMigration
import tachiyomi.data.DateColumnAdapter
import tachiyomi.data.History
import tachiyomi.data.JvmDatabaseHandler
import tachiyomi.data.Mangas
import tachiyomi.data.StringListColumnAdapter
import tachiyomi.data.UpdateStrategyColumnAdapter
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.prefs.Preferences

class SyncRuntimeWiringTest {
    @Test
    fun `persisted authorization block automatically rechecks network and resumes original run`() = runBlocking {
        Fixture().use { f ->
            SyncOnboardingFixture(f.storage, f.preferences, f.client).use { setup ->
                setup.existing("")
                setup.authorize()
                setup.begin()
                val runtime = setup.runtime
                val stored = runtime.onboarding.storage.connection("space", 1)!!
                val run = runtime.runStore.start("space", 1, SyncTrigger.MANUAL)
                runtime.runStore.finish(run.runId, SyncRunState.BLOCKED, "AUTHORIZATION")
                runtime.onboarding.storage.setRecovery(stored, SyncSpaceRecoveryReason.AUTHORIZATION_REQUIRED)
                val original = setup.git.server.dispatcher
                var offline = true
                var userReads = 0
                setup.git.server.dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        if (request.url.encodedPath == "/user") {
                            userReads++
                            if (offline) return MockResponse(code = 503)
                        }
                        return original.dispatch(request)
                    }
                }
                assertTrue(runtime.hasResumableRun(), "persisted authorization gate must schedule a real recheck")
                assertTrue(runtime.resumeIfNeeded())
                assertTrue(userReads > 0, "recovery must use the configured GitHub HTTP route")
                assertNotNull(runtime.spaceRecovery())
                assertEquals(SyncRunState.BLOCKED, runtime.runStore.get(run.runId)?.state)
                val reads = userReads
                assertEquals(60_000L, runtime.recoveryDelayMillis(), "connection checks use a short bounded retry")
                runtime.resumeIfNeeded()
                assertEquals(reads, userReads, "repeated wakeups must respect persisted backoff")
                val reopened = setup.runtime()
                try {
                    assertTrue(reopened.hasResumableRun())
                    assertTrue(reopened.recoveryDelayMillis() > 0, "deadline must survive runtime restart")
                    reopened.resumeIfNeeded()
                    assertEquals(reads, userReads)
                    offline = false
                    setup.now += reopened.recoveryDelayMillis() + 1
                    assertTrue(reopened.resumeIfNeeded())
                    assertNull(reopened.spaceRecovery())
                    assertEquals(SyncRunState.SUCCEEDED, reopened.runStore.get(run.runId)?.state)
                    assertEquals(run.runId, reopened.runStore.latest("space", 1)?.runId)
                    val validatedSnapshots = setup.git.snapshotReads
                    val redundantCheck = reopened.recheckSpace(authorizationRestore = true)
                    assertNull(redundantCheck.problem)
                    assertNull(redundantCheck.recovery)
                    assertEquals(validatedSnapshots, setup.git.snapshotReads)
                } finally {
                    reopened.coordinator.cancelAndJoin()
                    reopened.stopPanel()
                }
            }
        }
    }

    @Test
    fun `persisted authorization check preserves pause and probes offline missing credentials`() = runBlocking {
        Fixture().use { f ->
            SyncOnboardingFixture(f.storage, f.preferences, f.client).use { setup ->
                setup.existing("")
                setup.authorize()
                setup.begin()
                val runtime = setup.runtime
                val stored = runtime.onboarding.storage.connection("space", 1)!!
                val run = runtime.runStore.start("space", 1, SyncTrigger.MANUAL)
                runtime.runStore.pause(run.runId)
                runtime.onboarding.storage.setRecovery(stored, SyncSpaceRecoveryReason.AUTHORIZATION_REQUIRED)
                runtime.credentials.clear()
                var userReads = 0
                var offline = true
                val original = setup.git.server.dispatcher
                setup.git.server.dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        if (request.url.encodedPath == "/user") {
                            userReads++
                            if (offline) return MockResponse(code = 503)
                        }
                        return original.dispatch(request)
                    }
                }
                assertTrue(runtime.hasResumableRun(), "read-only authorization health check is independent of pause")
                assertTrue(runtime.resumeIfNeeded())
                assertTrue(userReads > 0, "missing local credentials do not prove network authorization rejection")
                assertEquals(SyncRunState.PAUSED_USER, runtime.runStore.get(run.runId)?.state)
                assertEquals(SyncRunProblem.NETWORK, runtime.spaceRecovery()?.lastCheckProblem)
                assertNotNull(runtime.spaceRecovery()?.authorizationVerification)
                offline = false
                setup.authorize()
                val writes = setup.repositoryWrites
                runtime.resumeIfNeeded()
                assertNull(runtime.spaceRecovery())
                assertEquals(SyncRunState.PAUSED_USER, runtime.runStore.get(run.runId)?.state)
                assertEquals(writes, setup.repositoryWrites, "a read-only recheck preserves the paused checkpoint")
            }
        }
    }

    @Test
    fun `authorization recheck accepts valid responses and does not replay rejection`() = runBlocking {
        for (html in listOf(false, true)) {
            Fixture().use { f ->
                SyncOnboardingFixture(f.storage, f.preferences, f.client).use { setup ->
                    setup.existing("")
                    setup.authorize()
                    setup.begin()
                    val runtime = setup.runtime
                    val stored = runtime.onboarding.storage.connection("space", 1)!!
                    runtime.onboarding.storage.setRecovery(stored, SyncSpaceRecoveryReason.AUTHORIZATION_REQUIRED)
                    val original = setup.git.server.dispatcher
                    var reads = 0
                    setup.git.server.dispatcher = object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse {
                            if (request.url.encodedPath == "/user") {
                                reads++
                                return if (html) {
                                    MockResponse(body = "<html>proxy login</html>")
                                } else {
                                    MockResponse(
                                        code = 401,
                                        body = """
                                            {"message":"Bad credentials","documentation_url":"https://docs.github.com/rest"}
                                        """.trimIndent(),
                                    )
                                }
                            }
                            return original.dispatch(request)
                        }
                    }
                    assertTrue(runtime.resumeIfNeeded())
                    if (html) {
                        assertEquals(SyncRunProblem.NETWORK, runtime.spaceRecovery()?.lastCheckProblem)
                        assertNotNull(runtime.spaceRecovery()?.authorizationVerification)
                    } else {
                        assertNull(runtime.spaceRecovery()?.authorizationVerification)
                        assertFalse(runtime.hasResumableRun(), "fresh confirmed rejection stops automatic checks")
                        val completedReads = reads
                        setup.now += 3_600_000
                        runtime.resumeIfNeeded()
                        assertEquals(completedReads, reads)
                        val reopened = setup.runtime()
                        try {
                            assertNotNull(reopened.spaceRecovery()?.authorizationVerification)
                            assertTrue(reopened.hasResumableRun(), "a new process must verify before showing denial")
                        } finally {
                            reopened.stopPanel()
                        }
                    }
                }
            }
        }
    }

    @Test
    fun `rejected old access and refresh tokens open device authorization for the same space`() = runBlocking {
        for (accessRejected in listOf(false, true)) {
            Fixture().use { f ->
                SyncOnboardingFixture(f.storage, f.preferences, f.client).use { setup ->
                    setup.existing("")
                    setup.authorize()
                    setup.begin()
                    setup.panel.act(SyncPanelAction.Close)
                    val runtime = setup.runtime
                    val stored = runtime.onboarding.storage.connection("space", 1)!!
                    runtime.onboarding.storage.setRecovery(stored, SyncSpaceRecoveryReason.AUTHORIZATION_REQUIRED)
                    val expired = runtime.credentials.replace(
                        runtime.credentials.read()!!.revision,
                        GitHubAccessToken("old-access", "old-refresh", "bearer", emptySet(), 1_000, 10_000_000),
                    )
                    val blocked = runtime.runStore.start("space", 1, SyncTrigger.MANUAL)
                    runtime.runStore.finish(blocked.runId, SyncRunState.BLOCKED, "AUTHORIZATION")
                    runtime.recordRecoveryAuthorization(mihon.data.sync.runtime.SyncRecoveryAuthorization.CONFIRMED)
                    val delegate = setup.git.server.dispatcher
                    val refreshes = AtomicInteger()
                    val deviceRequests = AtomicInteger()
                    val recoveryStarted = CompletableDeferred<Unit>()
                    val releaseRecovery = CountDownLatch(1)
                    setup.git.server.dispatcher = object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse {
                            if (request.url.encodedPath == "/user" && accessRejected &&
                                request.headers["Authorization"] == "Bearer old-access"
                            ) {
                                return MockResponse(
                                    code = 401,
                                    body = """
                                        {"message":"Bad credentials","documentation_url":"https://docs.github.com/rest"}
                                    """.trimIndent(),
                                )
                            }
                            if (request.url.encodedPath == "/token" &&
                                request.body?.utf8()?.contains("grant_type=refresh_token") == true
                            ) {
                                refreshes.incrementAndGet()
                                return MockResponse(body = """{"error":"incorrect_client_credentials"}""")
                            }
                            if (request.url.encodedPath == "/device") deviceRequests.incrementAndGet()
                            if (deviceRequests.get() > 0 && "/git/blobs/" in request.url.encodedPath &&
                                recoveryStarted.complete(Unit)
                            ) {
                                check(releaseRecovery.await(10, TimeUnit.SECONDS))
                            }
                            return delegate.dispatch(request)
                        }
                    }
                    assertTrue(runtime.recheckAuthorizationIfNeeded())
                    assertEquals(expired, runtime.credentials.read())
                    if (accessRejected) {
                        assertNull(runtime.spaceRecovery()?.authorizationVerification)
                        assertNull(runtime.recoveryObservation()?.authorizationConfirmedAtMillis)
                        setup.panel.act(SyncPanelAction.Open)
                        setup.panel.act(SyncPanelAction.CheckAuthorization)
                        withTimeout(8_000) { setup.panel.state.first { it.deviceCode != null } }
                        try {
                            withTimeout(8_000) { recoveryStarted.await() }
                            setup.panel.dispatch(SyncPanelAction.Navigate(SyncPanelPage.DIAGNOSTICS))
                            withTimeout(2_000) { setup.panel.state.first { it.page == SyncPanelPage.DIAGNOSTICS } }
                            setup.panel.dispatch(SyncPanelAction.Back)
                            withTimeout(2_000) { setup.panel.state.first { it.page == SyncPanelPage.RECOVERY } }
                            setup.panel.dispatch(SyncPanelAction.Navigate(SyncPanelPage.DIAGNOSTICS))
                            assertEquals(SyncPanelPage.DIAGNOSTICS, setup.panel.state.value.page)
                        } finally {
                            releaseRecovery.countDown()
                        }
                        withTimeout(8_000) {
                            setup.panel.state.first {
                                it.recovery == null &&
                                    runtime.credentials.read()?.revision != expired.revision
                            }
                        }
                        assertEquals(SyncPanelPage.DIAGNOSTICS, setup.panel.state.value.page)
                        setup.panel.dispatch(SyncPanelAction.Back)
                        withTimeout(2_000) { setup.panel.state.first { it.page == SyncPanelPage.MAIN } }
                        assertEquals(1, deviceRequests.get())
                        assertEquals(
                            1,
                            refreshes.get(),
                            "Reconnect should use verified evidence without retrying the spent token",
                        )
                        assertEquals(
                            stored.repositoryId,
                            runtime.onboarding.storage.connection("space", 1)?.repositoryId,
                        )
                        withTimeout(5_000) {
                            while (runtime.runStore.get(blocked.runId)?.state != SyncRunState.SUCCEEDED) {
                                kotlinx.coroutines.delay(25)
                            }
                        }
                        assertEquals(SyncRunState.SUCCEEDED, runtime.runStore.get(blocked.runId)?.state)
                    } else {
                        assertNotNull(runtime.spaceRecovery()?.authorizationVerification)
                        assertEquals(0, deviceRequests.get())
                    }
                }
            }
        }
    }

    @Test
    fun `whole operation waits for final head and queued empty exchange in one flight`() = runBlocking {
        Fixture().use { f ->
            val historyEntered = CountDownLatch(1)
            val releaseHistory = CountDownLatch(1)
            val blockHistory = java.util.concurrent.atomic.AtomicBoolean(false)
            val blockedOnce = java.util.concurrent.atomic.AtomicBoolean(false)
            val preferences = object : tachiyomi.core.common.preference.PreferenceStore by f.preferences {
                override fun getString(key: String, defaultValue: String): Preference<String> {
                    val delegate = f.preferences.getString(key, defaultValue)
                    if (key != Preference.appStateKey("sync_history")) return delegate
                    return object : Preference<String> by delegate {
                        override fun set(value: String) {
                            if (blockHistory.get() && blockedOnce.compareAndSet(false, true)) {
                                historyEntered.countDown()
                                check(releaseHistory.await(10, TimeUnit.SECONDS))
                            }
                            delegate.set(value)
                        }
                    }
                }
            }
            SyncOnboardingFixture(f.storage, preferences, f.client).use { setup ->
                setup.existing("")
                setup.authorize()
                setup.begin()
                val runtime = setup.runtime
                f.storage.favorite("/whole-operation")
                val headEntered = CountDownLatch(1)
                val releaseHead = CountDownLatch(1)
                val nextEntered = CountDownLatch(1)
                val releaseNext = CountDownLatch(1)
                val previous = setup.git.server.dispatcher
                val seen = java.util.Collections.synchronizedList(
                    mutableListOf<mihon.domain.sync.runtime.SyncOperationProgress>(),
                )
                val observe = launch(Dispatchers.Unconfined) {
                    runtime.coordinator.activity.collect { it.operation?.let(seen::add) }
                }
                setup.git.server.dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        val op = runtime.coordinator.activity.value.operation
                        if (request.method == "GET" && op?.segment == 0 &&
                            op.stage == mihon.domain.sync.runtime.SyncOperationStage.HEAD &&
                            request.url.encodedPath.contains("/git/ref/heads/")
                        ) {
                            headEntered.countDown()
                            check(releaseHead.await(10, TimeUnit.SECONDS))
                        }
                        if (request.method == "GET" && op?.segment == 1 && nextEntered.count > 0) {
                            nextEntered.countDown()
                            check(releaseNext.await(10, TimeUnit.SECONDS))
                        }
                        return previous.dispatch(request)
                    }
                }
                val baselineCompletion = runtime.coordinator.activity.value.completion
                blockHistory.set(true)
                val leader = async(Dispatchers.IO) { runtime.coordinator.synchronize(SyncTrigger.MANUAL) }
                try {
                    assertTrue(headEntered.await(10, TimeUnit.SECONDS))
                    val atHead = runtime.coordinator.activity.value.operation!!
                    val run = runtime.runStore.latest("space", 1)!!
                    assertEquals(run.plannedItems, run.confirmedItems)
                    assertTrue(atHead.fraction >= 0.85 && atHead.fraction < 0.90)
                    assertTrue(atHead.running)
                    val follower = async(start = CoroutineStart.UNDISPATCHED) {
                        runtime.coordinator.synchronize(SyncTrigger.MANUAL)
                    }
                    releaseHead.countDown()
                    assertTrue(historyEntered.await(10, TimeUnit.SECONDS))
                    assertEquals(SyncRunState.SUCCEEDED, runtime.runStore.get(run.runId)!!.state)
                    assertTrue(runtime.coordinator.activity.value.running)
                    assertTrue(runtime.coordinator.activity.value.operation!!.fraction < 1.0)
                    withTimeout(5_000) {
                        setup.panel.state.first { it.run?.state == SyncRunState.SUCCEEDED && it.busy }
                    }
                    releaseHistory.countDown()
                    assertTrue(nextEntered.await(10, TimeUnit.SECONDS))
                    val queued = runtime.coordinator.activity.value.operation!!
                    assertEquals(atHead.id, queued.id)
                    assertEquals(1, queued.segment)
                    assertTrue(queued.fraction >= atHead.fraction && queued.fraction < 1.0)
                    assertTrue(queued.running)
                    releaseNext.countDown()
                    assertEquals(SyncRunStatus.SUCCESS, leader.await().status)
                    assertEquals(SyncRunStatus.SUCCESS, follower.await().status)
                    val done = runtime.coordinator.activity.value.operation!!
                    assertEquals(atHead.id, done.id)
                    assertFalse(done.running)
                    assertEquals(1.0, done.fraction)
                    assertTrue(done.durableSuccess)
                    assertEquals(SyncRunState.SUCCEEDED, runtime.runStore.get(done.runId!!)!!.state)
                    val stages = seen.filter { it.id == done.id && it.segment == 0 }.map { it.stage }.distinct()
                    assertEquals(mihon.domain.sync.runtime.SyncOperationStage.entries.toList(), stages)
                    val fractions = seen.filter { it.id == done.id }.map { it.fraction }
                    assertTrue(fractions.zipWithNext().all { (a, b) -> b >= a })
                    assertEquals(baselineCompletion + 1, runtime.coordinator.activity.value.completion)
                } finally {
                    releaseHead.countDown()
                    releaseHistory.countDown()
                    releaseNext.countDown()
                    leader.cancelAndJoin()
                    observe.cancelAndJoin()
                }
            }
        }
    }

    @Test
    fun `whole operation cannot complete when durable finish downgrades returned success`() = runBlocking {
        Fixture().use { f ->
            SyncOnboardingFixture(f.storage, f.preferences, f.client).use { setup ->
                setup.existing("")
                setup.authorize()
                setup.begin()
                f.storage.driver.execute(
                    null,
                    "CREATE TRIGGER incomplete_at_closing AFTER UPDATE OF phase ON sync_runtime_runs " +
                        "WHEN NEW.phase = 'COMPLETE' BEGIN INSERT OR IGNORE INTO sync_runtime_confirmations " +
                        "VALUES(NEW.run_id, 'UPLOAD', 'unfinished-at-closing', 1, 'PLANNED'); END",
                    0,
                )
                val runtime = setup.runtime
                assertEquals(SyncRunStatus.SUCCESS, runtime.coordinator.synchronize(SyncTrigger.MANUAL).status)
                val done = runtime.coordinator.activity.value.operation!!
                assertEquals(SyncRunState.PARTIAL, runtime.runStore.get(done.runId!!)!!.state)
                assertFalse(done.durableSuccess)
                assertFalse(done.running)
                assertTrue(done.fraction < 1.0)
            }
        }
    }

    @Test
    fun `legacy upload block automatically reconciles a published batch without remote writes`() = runBlocking {
        verifyLegacyUploadReconciliation(remotePresent = true)
    }

    @Test
    fun `legacy upload block never publishes when remote confirmation is missing`() = runBlocking {
        verifyLegacyUploadReconciliation(remotePresent = false)
    }

    @Test
    fun `legacy upload block direct manual retry preserves read only proof`() = runBlocking {
        verifyLegacyUploadReconciliation(remotePresent = false, directManual = true)
    }

    private suspend fun verifyLegacyUploadReconciliation(remotePresent: Boolean, directManual: Boolean = false) {
        Fixture().use { f ->
            SyncOnboardingFixture(f.storage, f.preferences, f.client).use { setup ->
                setup.existing("")
                setup.authorize("access-secret")
                setup.begin()
                val runtime = setup.runtime
                f.storage.favorite("/legacy-upload")
                val store = mihon.data.sync.journal.SyncOutboxStore(f.storage.handler)
                val batch = requireNotNull(store.nextBatch("space", 1))
                if (remotePresent) {
                    val connection = runtime.onboarding.storage.connection("space", 1)!!
                    val session = runtime.onboarding.session(connection.accountId)
                    val material = connection.material.material()
                    val transport = runtime.onboarding.transport(session.accessToken, material)
                    val snapshot = transport.readSnapshot(setup.repository, "space", 1).getOrThrow()
                    val result = mihon.data.sync.journal.SyncOutboxExchange(
                        store,
                        SyncBatchSyncService(transport, spaceMaterial = material),
                    ).uploadNext(snapshot)
                    assertEquals(mihon.domain.sync.transport.SyncPublishStatus.PUBLISHED, result?.publish?.status)
                    f.storage.driver.execute(
                        null,
                        "UPDATE sync_batches SET status = 'SEALED', prepared_upload = NULL WHERE batch_id = ?",
                        1,
                    ) { bindString(0, batch.batchId) }
                    f.storage.driver.execute(null, "UPDATE sync_outbox SET status = 'QUEUED' WHERE batch_id = ?", 1) {
                        bindString(0, batch.batchId)
                    }
                }
                val run = runtime.runStore.start("space", 1, SyncTrigger.MANUAL)
                assertTrue(runtime.runStore.claim(run.runId, "previous-process", 1))
                runtime.runStore.freezePlan(
                    run.runId,
                    "previous-process",
                    listOf(
                        mihon.data.sync.runtime.SyncRunPlanBatch(
                            SyncProgressDirection.UPLOAD,
                            batch.batchId,
                            batch.events.size.toLong(),
                        ),
                    ),
                )
                runtime.runStore.progress(
                    run.runId,
                    mihon.data.sync.runtime.SyncRunPhase.UPLOADING,
                    0,
                    batch.events.size.toLong(),
                    ownerSession = "previous-process",
                )
                runtime.runStore.finish(run.runId, SyncRunState.BLOCKED, "UNKNOWN", "previous-process")
                val writes = AtomicInteger()
                val delegate = setup.git.server.dispatcher
                setup.git.server.dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        if (request.method != "GET" && request.url.encodedPath.contains("/git/")) {
                            writes.incrementAndGet()
                        }
                        return delegate.dispatch(request)
                    }
                }
                if (directManual) {
                    runtime.coordinator.synchronize(SyncTrigger.MANUAL)
                    assertEquals(0, writes.get(), "initial manual retry must not bypass remote confirmation")
                    val latest = runtime.runStore.latest("space", 1)!!
                    assertEquals(SyncRunState.WAITING_RETRY, latest.state)
                    assertTrue(runtime.runStore.requiresUploadReconciliation(latest.runId))
                    return
                }
                assertTrue(runtime.resumeIfNeeded())
                val result = runtime.runStore.get(run.runId)!!
                assertEquals(run.runId, runtime.runStore.latest("space", 1)!!.runId)
                assertEquals(0, writes.get())
                if (remotePresent) {
                    assertEquals(SyncRunState.SUCCEEDED, result.state)
                    assertEquals(batch.events.size.toLong(), result.confirmedItems)
                    assertTrue(
                        f.storage.handler.await {
                            sync_journalQueries.getBatch("space", 1, batch.batchId).executeAsOne().status == "PUBLISHED"
                        },
                    )
                    assertFalse(runtime.runStore.requiresUploadReconciliation(run.runId))
                    f.storage.favorite("/after-reconciliation")
                    assertEquals(SyncRunStatus.SUCCESS, runtime.coordinator.synchronize(SyncTrigger.MANUAL).status)
                    assertTrue(writes.get() > 0, "fresh publication is allowed only after the old plan was confirmed")
                } else {
                    assertEquals(SyncRunState.WAITING_RETRY, result.state)
                    assertEquals(0L, result.confirmedItems)
                    assertTrue(result.nextRetryAt > setup.now)
                    val before = setup.git.server.requestCount
                    assertTrue(runtime.resumeIfNeeded())
                    assertEquals(before, setup.git.server.requestCount)
                    setup.now = result.nextRetryAt
                    val reopened = setup.runtime()
                    assertTrue(reopened.resumeIfNeeded())
                    assertEquals(SyncRunState.WAITING_RETRY, reopened.runStore.get(run.runId)!!.state)
                    assertTrue(reopened.runStore.requiresUploadReconciliation(run.runId))
                    assertEquals(0, writes.get())
                    reopened.coordinator.synchronize(SyncTrigger.MANUAL)
                    assertEquals(0, writes.get(), "manual retry must retain the read-only reconciliation boundary")
                    var latest = reopened.runStore.latest("space", 1)!!
                    assertTrue(reopened.runStore.requiresUploadReconciliation(latest.runId))
                    reopened.cancelSync()
                    reopened.coordinator.synchronize(SyncTrigger.MANUAL)
                    assertEquals(0, writes.get(), "cancel then retry must retain the read-only reconciliation boundary")
                    latest = reopened.runStore.latest("space", 1)!!
                    assertTrue(reopened.runStore.requiresUploadReconciliation(latest.runId))
                }
            }
        }
    }

    @Test
    fun `session authorization check accepts rotation while account verification is in flight`() = runBlocking {
        Fixture().use { f ->
            SyncOnboardingFixture(f.storage, f.preferences, f.client).use { setup ->
                setup.existing("")
                setup.authorize()
                setup.begin()
                val runtime = setup.runtime
                runtime.credentials.replace(
                    runtime.credentials.read()!!.revision,
                    GitHubAccessToken("access-secret", "refresh-secret", "bearer", emptySet(), 121_000, 10_000_000),
                )
                val delegate = setup.git.server.dispatcher
                setup.git.server.dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        if (request.url.encodedPath == "/user") {
                            setup.now = 121_001
                            runBlocking { runtime.accessToken() }
                        }
                        return delegate.dispatch(request)
                    }
                }
                val checked = runtime.checkRecoveryAuthorization()
                assertTrue(checked.confirmed)
                assertFalse(checked.required)
                assertEquals("synthetic-refreshed-token", runtime.credentials.read()!!.credential.accessToken)
            }
        }
    }

    @Test
    fun `valid session reuses its token without decrypting credentials for every request`() = runBlocking {
        Fixture().use { f ->
            SyncOnboardingFixture(f.storage, f.preferences, f.client).use { setup ->
                setup.authorize()
                val session = setup.runtime.onboarding.session(setup.accountId)
                setup.secure.readFailure = true
                try {
                    setup.runtime.onboarding.verifyRepository(session, setup.repository, 99)
                } finally {
                    setup.secure.readFailure = false
                }
                assertEquals("Bearer synthetic-token", setup.repositoryTokens.last())
            }
        }
    }

    @Test
    fun `existing session observes token rotation by another session before its own expiry`() = runBlocking {
        Fixture().use { f ->
            SyncOnboardingFixture(f.storage, f.preferences, f.client).use { setup ->
                val runtime = setup.runtime
                val saved = runtime.credentials.replace(
                    null,
                    GitHubAccessToken("access-secret", "refresh-secret", "bearer", emptySet(), 121_000, 10_000_000),
                )
                val session = runtime.onboarding.session(setup.accountId)
                val refreshed = runtime.authorization.refresh(SyncRuntime.CLIENT_ID, saved).getOrThrow()
                runtime.credentials.replaceRefreshed(saved.revision, refreshed.credential)
                runtime.onboarding.verifyRepository(session, setup.repository, 99)
                assertEquals("Bearer synthetic-refreshed-token", setup.repositoryTokens.last())
            }
        }
    }

    @Test
    fun `existing session cannot follow explicit reauthorization into another identity`() = runBlocking {
        Fixture().use { f ->
            SyncOnboardingFixture(f.storage, f.preferences, f.client).use { setup ->
                setup.authorize()
                val session = setup.runtime.onboarding.session(setup.accountId)
                setup.authorize("another-account-token")
                val calls = f.networkCalls
                val result = runCatching {
                    setup.runtime.onboarding.verifyRepository(session, setup.repository, 99)
                }
                assertTrue(result.isFailure)
                assertEquals(calls, f.networkCalls)
            }
        }
    }

    @Test
    fun `pausing sync during credential commit preserves the rotation across restart`() = runBlocking {
        Fixture().use { f ->
            SyncOnboardingFixture(f.storage, f.preferences, f.client).use { setup ->
                setup.existing("")
                setup.authorize()
                setup.begin()
                setup.runtime.credentials.replace(
                    setup.runtime.credentials.read()!!.revision,
                    GitHubAccessToken("old-access", "old-refresh", "bearer", emptySet(), 1_000, 10_000_000),
                )
                val beforeWrite = CompletableDeferred<Unit>()
                val releaseWrite = CompletableDeferred<Unit>()
                val secureStore = object : SyncSecureStore by setup.secure {
                    override suspend fun compareAndSet(key: String, expected: String?, value: String?): Boolean {
                        if (key == "github-auth") {
                            beforeWrite.complete(Unit)
                            releaseWrite.await()
                        }
                        return setup.secure.compareAndSet(key, expected, value)
                    }
                }
                val runtime = setup.runtime(secureStore = secureStore)
                val run = launch { runtime.coordinator.synchronize(SyncTrigger.MANUAL) }
                try {
                    withTimeout(5_000) { beforeWrite.await() }
                    withTimeout(5_000) { runtime.pauseSync() }
                    run.join()
                    assertEquals(SyncRunState.PAUSED_USER, runtime.runStore.active("space", 1)?.state)
                    releaseWrite.complete(Unit)
                    withTimeout(5_000) {
                        runtime.credentials.tokenRefreshEpoch.first { it > 0 }
                    }
                    assertEquals(SyncRunState.PAUSED_USER, runtime.runStore.active("space", 1)?.state)
                    val reopened = setup.runtime()
                    try {
                        assertEquals("synthetic-refreshed-token", reopened.credentials.read()?.credential?.accessToken)
                        assertEquals(SyncRunStatus.SUCCESS, reopened.coordinator.synchronize(SyncTrigger.MANUAL).status)
                    } finally {
                        reopened.stopPanel()
                    }
                } finally {
                    releaseWrite.complete(Unit)
                    run.cancelAndJoin()
                    runtime.stopPanel()
                }
            }
        }
    }

    @Test
    fun `production sync renews an expiring session before repository requests`() = assertSyncRenewsToken(false)

    @Test
    fun `production sync renews an expiring session during git exchange`() = assertSyncRenewsToken(true)

    private fun assertSyncRenewsToken(duringExchange: Boolean) = runBlocking {
        Fixture().use { f ->
            SyncOnboardingFixture(f.storage, f.preferences, f.client).use { setup ->
                setup.existing("")
                setup.authorize()
                setup.begin()
                if (duringExchange) f.storage.favorite("/expiry-during-git")
                val runtime = setup.runtime
                runtime.credentials.replace(
                    runtime.credentials.read()!!.revision,
                    GitHubAccessToken("access-secret", "refresh-secret", "bearer", emptySet(), 121_000, 10_000_000),
                )
                setup.repositoryTokens.clear()
                val rejectedTokens = AtomicInteger()
                val refreshes = AtomicInteger()
                val delegate = setup.git.server.dispatcher
                setup.git.server.dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        if (request.url.encodedPath == "/token") refreshes.incrementAndGet()
                        if (request.url.encodedPath.startsWith("/repos/") &&
                            setup.now >= 121_001 &&
                            request.headers["Authorization"] == "Bearer access-secret"
                        ) {
                            rejectedTokens.incrementAndGet()
                            return MockResponse(code = 401, body = "{\"message\":\"Bad credentials\"}")
                        }
                        val expiryBoundary = if (duringExchange) {
                            request.url.encodedPath.contains("/git/")
                        } else {
                            request.url.encodedPath == "/user"
                        }
                        if (expiryBoundary) setup.now = 121_001
                        return delegate.dispatch(request)
                    }
                }
                val result = runtime.coordinator.synchronize(SyncTrigger.MANUAL)
                assertEquals(SyncRunStatus.SUCCESS, result.status)
                assertTrue(setup.repositoryTokens.isNotEmpty())
                assertEquals("Bearer synthetic-refreshed-token", setup.repositoryTokens.last())
                if (!duringExchange) {
                    assertTrue(setup.repositoryTokens.all { it == "Bearer synthetic-refreshed-token" })
                }
                assertEquals(0, rejectedTokens.get())
                assertEquals(1, refreshes.get())
                assertEquals("synthetic-refreshed-token", runtime.credentials.read()!!.credential.accessToken)
            }
        }
    }

    @Test
    fun `production upload needs no installed source and confirms after acknowledgement`() = runBlocking {
        Fixture().use { fixture ->
            SyncOnboardingFixture(fixture.storage, fixture.preferences, fixture.client).use { setup ->
                setup.existing("")
                setup.authorize()
                setup.begin()
                setup.sourceAvailable = { false }
                val runtime = setup.runtime
                fixture.storage.favorite("/progress-boundary")
                val enteredRef = CountDownLatch(1)
                val releaseRef = CountDownLatch(1)
                val delegate = setup.git.server.dispatcher
                setup.git.server.dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        if ((request.method == "PATCH" && request.url.encodedPath.contains("/git/refs/heads/")) ||
                            (request.method == "POST" && request.url.encodedPath.endsWith("/git/refs"))
                        ) {
                            enteredRef.countDown()
                            check(releaseRef.await(10, TimeUnit.SECONDS))
                        }
                        return delegate.dispatch(request)
                    }
                }
                val exchange = async(Dispatchers.IO) { runtime.coordinator.synchronize(SyncTrigger.MANUAL) }
                try {
                    assertTrue(enteredRef.await(10, TimeUnit.SECONDS))
                    val beforeRef = requireNotNull(runtime.liveProgress.value)
                    val batchProgress = requireNotNull(beforeRef.batchProgress)
                    assertEquals(1, batchProgress.ordinal)
                    assertEquals(1, batchProgress.batchCount)
                    assertEquals(1L, batchProgress.processedItems)
                    assertEquals(1L, batchProgress.plannedRunItems)
                    assertEquals(mihon.data.sync.runtime.SyncProgressStage.CONFIRMING, beforeRef.stage)
                    assertEquals(0L, beforeRef.completedItems)
                    assertTrue(beforeRef.effectiveBytes > 0L, beforeRef.toString())
                    assertTrue(beforeRef.networkBytes >= beforeRef.effectiveBytes, beforeRef.toString())
                    val panelFact = withTimeout(5_000) {
                        setup.panel.state.first {
                            it.progress?.stage == mihon.data.sync.runtime.SyncProgressStage.CONFIRMING &&
                                it.progress.effectiveBytes > 0L
                        }.progress
                    }
                    assertEquals(beforeRef.scope, panelFact?.scope)
                    assertEquals(beforeRef.effectiveBytes, panelFact?.effectiveBytes)
                    val stored = fixture.storage.handler.await {
                        sync_journalQueries.getNextUploadBatch("space", 1).executeAsOneOrNull()
                    }
                    assertNotNull(stored)
                } finally {
                    releaseRef.countDown()
                }
                assertEquals(SyncRunStatus.SUCCESS, exchange.await().status)
                val afterAck = requireNotNull(runtime.liveProgress.value)
                assertEquals(1L, requireNotNull(runtime.runStore.latest("space", 1)).confirmedItems)
                assertEquals(1L, afterAck.confirmedThisRun)
                assertEquals(
                    null,
                    fixture.storage.handler.await {
                        sync_journalQueries.getNextUploadBatch("space", 1).executeAsOneOrNull()
                    },
                )
            }
        }
    }

    @Test
    fun `production download confirms source-free projection once`() = runBlocking {
        Fixture().use { sender ->
            Fixture().use { receiver ->
                SyncOnboardingFixture(sender.storage, sender.preferences, sender.client).use { setup ->
                    val material = setup.existing("")
                    setup.authorize()
                    setup.begin()
                    sender.storage.favorite("/source-free-download")
                    assertEquals(
                        SyncRunStatus.SUCCESS,
                        setup.runtime.coordinator.synchronize(SyncTrigger.MANUAL).status,
                    )

                    val runtime = receiver.runtime(
                        setup.git.baseUrl,
                        setup.endpoints.accessTokenUrl,
                        sourceAvailable = { false },
                    )
                    try {
                        runtime.credentials.replace(
                            null,
                            GitHubAccessToken("synthetic-token", null, "bearer", emptySet(), null, null),
                        )
                        val discovered = runtime.onboarding.discover()
                        val space = (discovered as mihon.data.sync.auth.SyncSpaceDiscovery.Found).space
                        runtime.onboarding.resume(runtime.onboarding.join(space, material))
                        val result = runtime.coordinator.synchronize(SyncTrigger.MANUAL)
                        assertEquals(SyncRunStatus.SUCCESS, result.status)
                        val run = requireNotNull(runtime.runStore.latest("space", 1))
                        assertEquals(1, result.downloaded)
                        assertEquals(1L, run.confirmedItems)
                        assertEquals(1L, run.plannedBatches)
                        assertEquals(1L, runtime.liveProgress.value?.batchProgress?.processedRunItems)
                        val projected = receiver.storage.handler.await {
                            sync_projectionQueries.getMangaByIdentity("/source-free-download", 1).executeAsOneOrNull()
                        }
                        assertEquals(true, projected?.favorite)
                    } finally {
                        runtime.stopPanel()
                    }
                }
            }
        }
    }

    @Test
    fun `same batch ref conflict resumes transfer before retry and still confirms once`() = runBlocking {
        Fixture().use { fixture ->
            SyncOnboardingFixture(fixture.storage, fixture.preferences, fixture.client).use { setup ->
                setup.existing("")
                setup.authorize()
                setup.begin()
                fixture.storage.favorite("/ref-retry-progress")
                setup.git.competingWrites = 1
                val observedAtRef = java.util.Collections.synchronizedList(
                    mutableListOf<mihon.data.sync.runtime.SyncProgressFact>(),
                )
                val delegate = setup.git.server.dispatcher
                setup.git.server.dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        if (request.method == "PATCH" && request.url.encodedPath.contains("/git/refs/heads/")) {
                            runtimeFact(setup.runtime)?.let(observedAtRef::add)
                        }
                        return delegate.dispatch(request)
                    }
                }
                assertEquals(SyncRunStatus.SUCCESS, setup.runtime.coordinator.synchronize(SyncTrigger.MANUAL).status)
                assertTrue(setup.git.conflicts.get() > 0)
                assertTrue(observedAtRef.size >= 2, observedAtRef.toString())
                assertTrue(observedAtRef.all { it.stage == mihon.data.sync.runtime.SyncProgressStage.CONFIRMING })
                assertTrue(observedAtRef[1].networkBytes > observedAtRef[0].networkBytes)
                val completed = requireNotNull(setup.runtime.runStore.latest("space", 1))
                assertEquals(1L, completed.uploaded)
                assertEquals(1L, completed.confirmedItems)
            }
        }
    }

    private fun runtimeFact(runtime: SyncRuntime) = runtime.liveProgress.value

    @Test
    fun `new exchange transport reads changed head through direct subtree objects`() = runBlocking {
        Fixture().use { fixture ->
            SyncOnboardingFixture(fixture.storage, fixture.preferences, fixture.client).use { setup ->
                val material = setup.existing("")
                setup.authorize()
                val runtime = setup.runtime()
                try {
                    val space = (runtime.onboarding.discover() as mihon.data.sync.auth.SyncSpaceDiscovery.Found).space
                    runtime.onboarding.resume(runtime.onboarding.join(space, material))
                    assertTrue(setup.git.recursiveTreeRequests >= 1)
                    assertEquals(SyncRunStatus.SUCCESS, runtime.coordinator.synchronize(SyncTrigger.MANUAL).status)
                    setup.git.replaceFile(setup.repository.branch, "unrelated-note.txt", "new head".encodeToByteArray())
                    val beforeRecursive = setup.git.recursiveTreeRequests
                    val beforeTrees = setup.git.treeRequests
                    assertEquals(SyncRunStatus.SUCCESS, runtime.coordinator.synchronize(SyncTrigger.MANUAL).status)
                    assertEquals(beforeRecursive, setup.git.recursiveTreeRequests)
                    assertTrue(setup.git.treeRequests - beforeTrees >= 1)
                } finally {
                    runtime.stopPanel()
                }
            }
        }
    }

    @Test
    fun `cold recursive truncation and oversized success fall back to bounded direct traversal`() = runBlocking {
        Fixture().use { fixture ->
            SyncOnboardingFixture(fixture.storage, fixture.preferences, fixture.client).use { setup ->
                val material = setup.existing("")
                val root = setup.git.treeSha(setup.repository.branch)
                fun transport() = GitHubSyncTransport(
                    fixture.client,
                    { "synthetic-token" },
                    setup.git.baseUrl,
                    spaceMaterial = material,
                ).also {
                    it.installSnapshotManifestStore(
                        SyncSnapshotManifestStore(fixture.storage.handler),
                        SyncSnapshotManifestBinding(1, 99, "cold-fallback-contract"),
                    )
                }
                setup.git.overrideNextTreeResponse(root, """{"sha":"$root","truncated":true,"tree":[]}""")
                val beforeTruncated = setup.git.treeRequests
                assertTrue(transport().readSnapshot(setup.repository, "space", 1).isSuccess)
                assertTrue(setup.git.treeRequests - beforeTruncated > 1)

                val delegate = setup.git.server.dispatcher
                val oversized = AtomicInteger()
                setup.git.server.dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        if (request.url.encodedPath.contains("/git/trees/") &&
                            request.url.queryParameter("recursive") == "1"
                        ) {
                            oversized.incrementAndGet()
                            return MockResponse(body = "x".repeat(2 * 1024 * 1024 + 1))
                        }
                        return delegate.dispatch(request)
                    }
                }
                val beforeOversized = setup.git.treeRequests
                assertTrue(transport().readSnapshot(setup.repository, "space", 1).isSuccess)
                assertEquals(1, oversized.get())
                assertTrue(setup.git.treeRequests - beforeOversized > 0)
            }
        }
    }

    @Test
    fun `cold recursive rate limit and server failures never fall back to direct tree reads`() = runBlocking {
        Fixture().use { fixture ->
            SyncOnboardingFixture(fixture.storage, fixture.preferences, fixture.client).use { setup ->
                val material = setup.existing("")
                val delegate = setup.git.server.dispatcher
                val recursive = AtomicInteger()
                var failureCode = 429
                setup.git.server.dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        if (request.url.encodedPath.contains("/git/trees/") &&
                            request.url.queryParameter("recursive") == "1"
                        ) {
                            recursive.incrementAndGet()
                            return MockResponse(code = failureCode, body = "failed")
                        }
                        return delegate.dispatch(request)
                    }
                }
                for (code in listOf(429, 500)) {
                    failureCode = code
                    val transport = GitHubSyncTransport(
                        fixture.client,
                        { "synthetic-token" },
                        setup.git.baseUrl,
                        spaceMaterial = material,
                    )
                    transport.installSnapshotManifestStore(
                        SyncSnapshotManifestStore(fixture.storage.handler),
                        SyncSnapshotManifestBinding(1, 99, "cold-failure-contract"),
                    )
                    val beforeDirect = setup.git.treeRequests
                    assertTrue(transport.readSnapshot(setup.repository, "space", 1).isFailure)
                    assertEquals(beforeDirect, setup.git.treeRequests)
                }
                assertEquals(2, recursive.get())
            }
        }
    }

    @Test
    fun `cold recursive tree rejects depth directory and UTF8 boundary violations`() = runBlocking {
        Fixture().use { fixture ->
            SyncOnboardingFixture(fixture.storage, fixture.preferences, fixture.client).use { setup ->
                val material = setup.existing("")
                val root = setup.git.treeSha(setup.repository.branch)
                val oid = "0".repeat(40)
                val empty = "4b825dc642cb6eb9a060e54bf8d69288fbee4904"
                fun tree(path: String, sha: String = empty) =
                    """{"path":"$path","mode":"040000","type":"tree","sha":"$sha"}"""
                val cases = listOf(
                    "tree depth" to "[${tree("d/".repeat(256) + "end")}]",
                    "directory exceeds limit" to "[${tree("a")},${tree("b")},${tree("c")}]",
                    "path is invalid" to "[${tree("\\uD800")}]",
                    "parent is missing" to "[${tree("a/b")}]",
                    "hash does not match" to "[${tree("a")},${tree("b")}]",
                    "hash does not match" to "[${tree("a", oid)}]",
                )
                for ((reason, entries) in cases) {
                    val transport = GitHubSyncTransport(
                        fixture.client,
                        { "synthetic-token" },
                        setup.git.baseUrl,
                        maxTreeEntries = 2,
                        spaceMaterial = material,
                    )
                    transport.installSnapshotManifestStore(
                        SyncSnapshotManifestStore(fixture.storage.handler),
                        SyncSnapshotManifestBinding(1, 99, "cold-parser-contract"),
                    )
                    setup.git.overrideNextTreeResponse(
                        root,
                        """{"sha":"$root","truncated":false,"tree":$entries}""",
                    )
                    val failure = transport.readSnapshot(setup.repository, "space", 1).exceptionOrNull()
                    assertTrue(failure?.message?.contains(reason) == true, "$reason: $failure")
                }
            }
        }
    }

    @Test
    fun `first production connection reads complete tree with one verified recursive request`() = runBlocking {
        Fixture().use { fixture ->
            SyncOnboardingFixture(fixture.storage, fixture.preferences, fixture.client).use { setup ->
                val material = setup.existing("")
                setup.authorize()
                val runtime = setup.runtime()
                try {
                    val space = (runtime.onboarding.discover() as mihon.data.sync.auth.SyncSpaceDiscovery.Found).space
                    val intent = runtime.onboarding.join(space, material)
                    val beforeTrees = setup.git.treeRequests
                    val beforeRecursive = setup.git.recursiveTreeRequests
                    runtime.onboarding.resume(intent)
                    assertEquals(1, setup.git.treeRequests - beforeTrees)
                    assertEquals(1, setup.git.recursiveTreeRequests - beforeRecursive)
                } finally {
                    runtime.stopPanel()
                }
            }
        }
    }

    @Test
    fun `fresh run skips totals reconciliation and recovery reconciles durable progress once`() = runBlocking {
        Fixture().use { f ->
            SyncOnboardingFixture(f.storage, f.preferences, f.client).use { setup ->
                setup.existing("")
                setup.authorize()
                setup.begin()

                val metrics = InMemorySyncMetrics()
                val runtime = setup.runtime(metrics)
                setup.git.nextReadFailure = MockResponse(code = 500, body = "temporary outage")

                val first = runtime.coordinator.synchronize(SyncTrigger.MANUAL)

                assertEquals(SyncRunStatus.FAILED, first.status)
                assertEquals(0, metrics.snapshot().totalsReconciliations)

                setup.now += 10_000
                val recovered = runtime.coordinator.synchronize(SyncTrigger.RECOVERY)

                assertEquals(SyncRunStatus.SUCCESS, recovered.status)
                assertEquals(1, metrics.snapshot().totalsReconciliations)
            }
        }
    }

    @Test
    fun `production cold snapshot rolls guard manifest and discovery back together`() = runBlocking {
        Fixture().use { f ->
            SyncOnboardingFixture(f.storage, f.preferences, f.client).use { setup ->
                val material = setup.existing("")
                val transport = GitHubSyncTransport(
                    f.client,
                    { "synthetic-token" },
                    setup.git.baseUrl,
                    spaceMaterial = material,
                )
                val service = SyncBatchSyncService(transport, spaceMaterial = material)
                val before = transport.readSnapshot(setup.repository, "space", 1).getOrThrow()
                val batch = remoteBatch()
                service.upload(
                    setup.repository,
                    before,
                    batch,
                    ".mihon-sync/batches/sender/1/${batch.batchId}.json",
                    persist = {},
                )
                setup.authorize()
                val storedSetup = StoredSyncSetup(
                    accountId = setup.accountId,
                    accountLogin = setup.accountLogin,
                    attemptId = "manifest-atomicity-check",
                    attemptNonce = "manifest-atomicity-check",
                    newSpace = false,
                    material = StoredSyncMaterial.from(material),
                    stage = SyncInitializationStage.CONNECTED,
                    repositoryId = 99,
                    owner = setup.repository.owner,
                    repository = setup.repository.name,
                    branch = setup.repository.branch,
                )
                setup.runtime.bindSetup(storedSetup)
                f.storage.driver.execute(
                    null,
                    """
                    CREATE TRIGGER reject_snapshot_manifest BEFORE INSERT ON sync_snapshot_manifests
                    BEGIN SELECT RAISE(ABORT, 'injected manifest commit failure'); END
                    """.trimIndent(),
                    0,
                )

                val failed = setup.runtime.coordinator.synchronize(SyncTrigger.MANUAL)

                assertEquals(SyncRunStatus.FAILED, failed.status)
                assertNull(
                    f.storage.handler.await {
                        sync_remote_guardQueries.getGuard("space", 1).executeAsOneOrNull()
                    },
                )
                assertNull(
                    f.storage.handler.await {
                        sync_remote_guardQueries.getSnapshotManifest("space", 1).executeAsOneOrNull()
                    },
                )
                assertTrue(
                    f.storage.handler.await {
                        sync_inboxQueries.getDiscoveredBatches("space", 1, 128).executeAsList().isEmpty()
                    },
                )

                f.storage.driver.execute(null, "DROP TRIGGER reject_snapshot_manifest", 0)
                assertEquals(SyncRunStatus.PARTIAL, setup.runtime.coordinator.synchronize(SyncTrigger.MANUAL).status)
                assertNotNull(
                    f.storage.handler.await {
                        sync_remote_guardQueries.getSnapshotManifest("space", 1).executeAsOneOrNull()
                    },
                )
                assertEquals(
                    1L,
                    f.storage.handler.await {
                        sync_inboxQueries.countInboxBatches("space", 1)
                            .executeAsList().single { it.status == "RECEIVED" }.count
                    },
                )
            }
        }
    }

    @Test
    fun `production runtime rejects snapshot from a run whose owner expired during ref read`() = runBlocking {
        Fixture().use { f ->
            SyncOnboardingFixture(f.storage, f.preferences, f.client).use { setup ->
                setup.existing("")
                setup.authorize()
                setup.begin()
                val runtime = setup.runtime
                val connection = requireNotNull(runtime.connection())
                val guardBeforeRead = f.storage.handler.await {
                    sync_remote_guardQueries.getGuard(connection.spaceId, connection.generation).executeAsOneOrNull()
                }
                val manifestBeforeRead = f.storage.handler.await {
                    sync_remote_guardQueries.getSnapshotManifest(connection.spaceId, connection.generation)
                        .executeAsOneOrNull()
                }
                val discoveryBeforeRead = f.storage.handler.await {
                    sync_inboxQueries.getDiscoveredBatches(connection.spaceId, connection.generation, 128)
                        .executeAsList()
                }
                val run = runtime.runStore.start(connection.spaceId, connection.generation, SyncTrigger.MANUAL)
                val refReadStarted = CountDownLatch(1)
                val releaseRefRead = CountDownLatch(1)
                setup.git.nextRefReadBarrier = refReadStarted to releaseRefRead

                val expiredOwnerAttempt = async(Dispatchers.IO) {
                    runtime.coordinator.synchronize(SyncTrigger.MANUAL)
                }
                try {
                    assertTrue(refReadStarted.await(5, TimeUnit.SECONDS), "snapshot ref read did not reach the barrier")
                    val ownerBeforeRecovery = requireNotNull(runtime.runStore.get(run.runId)?.ownerSession)
                    assertTrue(runtime.runStore.releaseForRecovery(run.runId))
                    releaseRefRead.countDown()

                    val staleResult = expiredOwnerAttempt.await()

                    assertEquals(SyncRunProblem.REMOTE_CHANGED, staleResult.problem)
                    val afterStaleRead = requireNotNull(runtime.runStore.get(run.runId))
                    assertEquals(SyncRunState.WAITING_SYSTEM, afterStaleRead.state)
                    assertEquals(null, afterStaleRead.ownerSession)
                    assertTrue(ownerBeforeRecovery.isNotBlank())
                    assertEquals(
                        guardBeforeRead,
                        f.storage.handler.await {
                            sync_remote_guardQueries.getGuard(
                                connection.spaceId,
                                connection.generation,
                            ).executeAsOneOrNull()
                        },
                    )
                    assertEquals(
                        manifestBeforeRead,
                        f.storage.handler.await {
                            sync_remote_guardQueries.getSnapshotManifest(connection.spaceId, connection.generation)
                                .executeAsOneOrNull()
                        },
                    )
                    assertEquals(
                        discoveryBeforeRead,
                        f.storage.handler.await {
                            sync_inboxQueries.getDiscoveredBatches(connection.spaceId, connection.generation, 128)
                                .executeAsList()
                        },
                    )

                    val recovered = setup.runtime()
                    try {
                        assertEquals(
                            SyncRunStatus.SUCCESS,
                            recovered.coordinator.synchronize(SyncTrigger.RECOVERY).status,
                        )
                        assertNotNull(
                            f.storage.handler.await {
                                sync_remote_guardQueries.getGuard(
                                    connection.spaceId,
                                    connection.generation,
                                ).executeAsOneOrNull()
                            },
                        )
                        assertNotNull(
                            f.storage.handler.await {
                                sync_remote_guardQueries.getSnapshotManifest(connection.spaceId, connection.generation)
                                    .executeAsOneOrNull()
                            },
                        )
                    } finally {
                        recovered.stopPanel()
                    }
                } finally {
                    releaseRefRead.countDown()
                    if (!expiredOwnerAttempt.isCompleted) expiredOwnerAttempt.cancel()
                }
            }
        }
    }

    @Test
    fun `production runtime reopens a validated snapshot and falls back after cache context damage`() = runBlocking {
        Fixture().use { f ->
            SyncOnboardingFixture(f.storage, f.preferences, f.client).use { setup ->
                setup.existing("")
                setup.authorize()
                setup.begin()
                val firstRuntime = setup.runtime

                assertEquals(SyncRunStatus.SUCCESS, firstRuntime.coordinator.synchronize(SyncTrigger.MANUAL).status)
                assertNotNull(
                    f.storage.handler.await {
                        sync_remote_guardQueries.getSnapshotManifest("space", 1).executeAsOneOrNull()
                    },
                )
                firstRuntime.stopPanel()
                val refsBeforeWarm = setup.git.snapshotReads
                val commitsBeforeWarm = setup.git.commitReads
                val treesBeforeWarm = setup.git.treeRequests
                val blobsBeforeWarm = setup.git.blobReads
                val reopened = setup.runtime()
                try {
                    assertEquals(SyncRunStatus.SUCCESS, reopened.coordinator.synchronize(SyncTrigger.MANUAL).status)
                    assertEquals(refsBeforeWarm + 1, setup.git.snapshotReads)
                    assertEquals(commitsBeforeWarm, setup.git.commitReads)
                    assertEquals(treesBeforeWarm, setup.git.treeRequests)
                    assertEquals(blobsBeforeWarm, setup.git.blobReads)

                    f.storage.driver.execute(
                        null,
                        "UPDATE sync_snapshot_manifests SET checksum = 'damaged' WHERE space_id = 'space' AND generation = 1",
                        0,
                    )
                    val commitsBeforeFallback = setup.git.commitReads
                    val treesBeforeFallback = setup.git.treeRequests
                    val fallback = setup.runtime()
                    try {
                        assertEquals(SyncRunStatus.SUCCESS, fallback.coordinator.synchronize(SyncTrigger.MANUAL).status)
                    } finally {
                        fallback.stopPanel()
                    }
                    assertTrue(setup.git.commitReads > commitsBeforeFallback)
                    assertTrue(setup.git.treeRequests > treesBeforeFallback)
                    assertFalse(
                        f.storage.handler.await {
                            sync_remote_guardQueries.getGuard("space", 1).executeAsOne().blocked
                        },
                    )

                    for ((column, value) in listOf(
                        "api_origin" to "'https://other.example'",
                        "validator_version" to "'other-validator'",
                        "validation_scope" to "'other-scope'",
                        "connection_revision" to "'other-connection'",
                        "account_id" to "2",
                        "repository_id" to "100",
                    )) {
                        f.storage.driver.execute(
                            null,
                            "UPDATE sync_snapshot_manifests SET $column = $value " +
                                "WHERE space_id = 'space' AND generation = 1",
                            0,
                        )
                        val treesBeforeContextMiss = setup.git.treeRequests
                        val isolated = setup.runtime()
                        try {
                            assertEquals(
                                SyncRunStatus.SUCCESS,
                                isolated.coordinator.synchronize(SyncTrigger.MANUAL).status,
                            )
                        } finally {
                            isolated.stopPanel()
                        }
                        assertTrue(setup.git.treeRequests > treesBeforeContextMiss, "context mismatch: $column")
                    }
                } finally {
                    reopened.stopPanel()
                }
            }
        }
    }

    @Test
    fun `temporary token refresh failures retain credentials and report retryable network failure`() = runBlocking {
        Fixture().use { f ->
            mockwebserver3.MockWebServer().use { auth ->
                auth.start()
                SyncOnboardingFixture(f.storage, f.preferences, f.client, auth.url("/token").toString()).use { setup ->
                    setup.existing("")
                    setup.authorize()
                    setup.begin()
                    val runtime = setup.runtime
                    val expiring = runtime.credentials.replace(
                        runtime.credentials.read()!!.revision,
                        GitHubAccessToken("access-secret", "refresh-secret", "bearer", emptySet(), 1000, 86_400_000),
                    )
                    for (code in listOf(500, 429)) {
                        auth.enqueue(mockwebserver3.MockResponse(code = code, body = "private diagnostic"))
                        val result = runtime.coordinator.synchronize(SyncTrigger.PERIODIC)
                        assertEquals(SyncRunProblem.NETWORK, result.problem)
                        assertEquals(expiring, runtime.credentials.read())
                        assertFalse(runtime.preferences.history.get().contains("private diagnostic"))
                        assertEquals(SyncRunState.WAITING_RETRY, runtime.runStore.active("space", 1)?.state)
                        assertEquals(
                            if (code == 500) 1L else 2L,
                            runtime.runStore.active("space", 1)?.networkFailureCount,
                        )
                        if (code == 500) {
                            assertEquals(
                                SyncRunStatus.SKIPPED,
                                runtime.coordinator.synchronize(SyncTrigger.PERIODIC).status,
                            )
                            assertEquals(1L, runtime.runStore.active("space", 1)?.networkFailureCount)
                        }
                        setup.now = maxOf(
                            requireNotNull(runtime.runStore.active("space", 1)).nextRetryAt,
                            runtime.authorizationNotBeforeMillis(),
                        )
                    }
                    auth.enqueue(mockwebserver3.MockResponse(body = """{"error":"temporarily_unavailable"}"""))
                    assertEquals(SyncRunProblem.NETWORK, runtime.coordinator.synchronize(SyncTrigger.PERIODIC).problem)
                    assertEquals(3L, runtime.runStore.active("space", 1)?.networkFailureCount)
                    assertNull(runtime.spaceRecovery())
                    assertEquals(expiring, runtime.credentials.read())
                    setup.now = maxOf(
                        requireNotNull(runtime.runStore.active("space", 1)).nextRetryAt,
                        runtime.authorizationNotBeforeMillis(),
                    )
                    auth.enqueue(mockwebserver3.MockResponse(body = "<html>Temporary gateway response</html>"))
                    assertEquals(SyncRunProblem.NETWORK, runtime.coordinator.synchronize(SyncTrigger.PERIODIC).problem)
                    assertEquals(SyncRunState.WAITING_RETRY, runtime.runStore.latest("space", 1)?.state)
                    assertEquals("NETWORK", runtime.runStore.latest("space", 1)?.stopReason)
                    assertEquals(4L, runtime.runStore.latest("space", 1)?.networkFailureCount)
                    assertNull(runtime.spaceRecovery())
                    assertTrue(runtime.recoveryDelayMillis() >= 900_000L)
                    setup.now =
                        maxOf(runtime.runStore.active("space", 1)!!.nextRetryAt, runtime.authorizationNotBeforeMillis())
                    auth.enqueue(mockwebserver3.MockResponse(code = 500, body = "private diagnostic"))
                    assertEquals(SyncRunProblem.NETWORK, runtime.coordinator.synchronize(SyncTrigger.PERIODIC).problem)
                    assertEquals(SyncRunState.WAITING_RETRY, runtime.runStore.latest("space", 1)?.state)
                    assertEquals(5L, runtime.runStore.latest("space", 1)?.networkFailureCount)
                    assertTrue(runtime.recoveryDelayMillis() >= 900_000L)
                    auth.enqueue(mockwebserver3.MockResponse(body = """{"error":"temporarily_unavailable"}"""))
                    val authorization = runtime.checkRecoveryAuthorization()
                    assertFalse(authorization.required)
                    assertEquals(SyncRunProblem.NETWORK, authorization.problem)
                    auth.enqueue(mockwebserver3.MockResponse(body = """{"error":"temporarily_unavailable"}"""))
                    assertEquals(SyncRunProblem.NETWORK, runtime.recheckSpace().problem)
                    assertNull(runtime.spaceRecovery())
                    assertEquals(expiring, runtime.credentials.read())

                    auth.enqueue(mockwebserver3.MockResponse(body = """{"error":"bad_refresh_token"}"""))
                    val rejected = runtime.checkRecoveryAuthorization()
                    assertTrue(rejected.required)
                    assertEquals(SyncRunProblem.AUTHORIZATION, rejected.problem)
                    auth.enqueue(mockwebserver3.MockResponse(body = """{"error":"bad_refresh_token"}"""))
                    assertEquals(
                        SyncSpaceRecoveryReason.AUTHORIZATION_REQUIRED,
                        runtime.recheckSpace().recovery?.reason,
                    )
                }
            }
        }
    }

    @Test
    fun `configured graph uses credentials production client database exchange and local history`() = runBlocking {
        Fixture().use { f ->
            SyncOnboardingFixture(f.storage, f.preferences, f.client).use { setup ->
                setup.existing("")
                setup.authorize("access-secret")
                setup.begin()
                val runtime = setup.runtime
                setup.now = 2_000L
                f.storage.favorite("/runtime")
                val result = runtime.coordinator.synchronize(SyncTrigger.MANUAL)
                assertEquals(SyncRunStatus.SUCCESS, result.status)
                assertEquals(1, result.uploaded)
                val live = requireNotNull(runtime.liveProgress.value)
                assertEquals(mihon.data.sync.runtime.SyncProgressStage.CONFIRMING, live.stage)
                val completedRun = requireNotNull(runtime.runStore.latest("space", 1))
                assertEquals(SyncRunState.SUCCEEDED, completedRun.state)
                assertEquals(1L, completedRun.confirmedItems)
                val completedLogs = runtime.runStore.logs(completedRun.runId)
                assertTrue(
                    completedLogs.any {
                        it.title == "/runtime" && it.detail.contains("收藏") && it.detail.contains("已确认上传")
                    },
                    completedLogs.toString(),
                )
                assertFalse(completedLogs.any { it.detail.contains("已接收") }, completedLogs.toString())
                assertTrue(f.networkCalls > 0)
                assertEquals(2_000L, runtime.preferences.lastSuccess.get())
                assertTrue(runtime.preferences.history.get().contains("SUCCESS"))
                assertTrue(f.preferences.getAll().keys.all { Preference.isAppState(it) })
                assertFalse(f.preferences.getAll().toString().contains("access-secret"))
                val reopened = setup.runtime()
                try {
                    assertEquals("access-secret", reopened.accessToken())
                    val reopenedPanel = reopened.panel as mihon.data.sync.runtime.SyncPanelController
                    reopenedPanel.dispatch(SyncPanelAction.Open)
                    reopenedPanel.awaitIdle()
                    assertEquals(SyncRunState.SUCCEEDED, reopenedPanel.state.value.run?.state)
                    assertEquals(1L, reopenedPanel.state.value.run?.confirmedItems)
                    assertEquals(0, reopened.coordinator.synchronize(SyncTrigger.STARTUP).uploaded)
                    f.storage.favorite("/runtime-next")
                    assertEquals(1, reopened.coordinator.synchronize(SyncTrigger.MANUAL).uploaded)
                    runtime.disconnect()
                    f.storage.favorite("/after-disconnect")
                    val before = f.networkCalls
                    assertEquals(SyncRunStatus.SKIPPED, reopened.coordinator.synchronize(SyncTrigger.MANUAL).status)
                    assertEquals(before, f.networkCalls)
                    assertNull(runtime.credentials.read())
                } finally {
                    reopened.stopPanel()
                }
            }
        }
    }

    @Test
    fun `reopened recovery panel preserves durable confirmations without trusting downloaded receipts`() = runBlocking {
        Fixture().use { fixture ->
            SyncOnboardingFixture(fixture.storage, fixture.preferences, fixture.client).use { setup ->
                setup.existing("")
                setup.authorize()
                setup.begin()
                setup.now = 2_000L
                fixture.storage.favorite("/durable-confirmed")
                val exchange = setup.runtime.coordinator.synchronize(SyncTrigger.MANUAL)
                assertEquals(SyncRunStatus.SUCCESS, exchange.status)
                assertEquals(1, exchange.uploaded, exchange.toString())
                val run = requireNotNull(setup.runtime.runStore.latest("space", 1))
                assertEquals(1L, run.confirmedItems, run.toString())
                setup.runtime.runStore.finish(run.runId, SyncRunState.WAITING_SYSTEM, "process_restart")
                val reopened = setup.runtime()
                try {
                    val panel = reopened.panel as mihon.data.sync.runtime.SyncPanelController
                    panel.dispatch(SyncPanelAction.Open)
                    panel.awaitIdle()
                    assertEquals(SyncRunState.WAITING_SYSTEM, panel.state.value.run?.state)
                    assertEquals(1L, panel.state.value.progress?.confirmedThisRun)
                    assertEquals(0L, panel.state.value.progress?.completedItems)
                } finally {
                    reopened.stopPanel()
                }
            }
        }
    }

    @Test
    fun `partial panel reloads only its pending receipt and related source blockers`() = runBlocking {
        Fixture().use { fixture ->
            SyncOnboardingFixture(fixture.storage, fixture.preferences, fixture.client).use { setup ->
                setup.existing("")
                setup.authorize()
                setup.begin()
                val runStore = setup.runtime.runStore
                val run = runStore.start("space", 1, SyncTrigger.MANUAL)
                assertTrue(runStore.claim(run.runId, "terminal-owner", 1))
                runStore.expectDownload(run.runId, "terminal-owner", "pending-a", 2)
                runStore.expectDownload(run.runId, "terminal-owner", "pending-b", 3)
                runStore.confirmed(run.runId, "terminal-owner", SyncProgressDirection.UPLOAD, "published", 7)
                val other = runStore.start("space", 1, SyncTrigger.MANUAL)
                assertTrue(runStore.claim(other.runId, "other-owner", 1))
                runStore.expectDownload(other.runId, "other-owner", "other-batch", 9)
                listOf("pending-a" to "source-a", "other-batch" to "source-other").forEach { (batch, key) ->
                    fixture.storage.driver.execute(
                        null,
                        "INSERT INTO sync_events(space_id, generation, actor_id, epoch, seq, category, origin, " +
                            "batch_id, event_json, occurred_at, event_key, sync_indexed) VALUES " +
                            "('space', 1, 'actor', 1, ${if (batch == "pending-a") 1 else 2}, " +
                            "'FAVORITE', 'REMOTE', '$batch', '{}', 1, '$key', 1)",
                        0,
                    )
                    fixture.storage.driver.execute(
                        null,
                        "INSERT INTO sync_event_fields(space_id, generation, event_key, " +
                            "object_key, field, object_json) " +
                            "VALUES ('space', 1, '$key', '$key', 'FAVORITE', '{}')",
                        0,
                    )
                    fixture.storage.driver.execute(
                        null,
                        "INSERT INTO sync_field_state(space_id, generation, object_key, field, " +
                            "object_json, status, dirty) " +
                            "VALUES ('space', 1, '$key', 'FAVORITE', '{}', 'SOURCE', 0)",
                        0,
                    )
                }
                fixture.storage.driver.execute(
                    null,
                    "INSERT INTO sync_events(space_id, generation, actor_id, epoch, seq, category, origin, " +
                        "batch_id, event_json, occurred_at, event_key, sync_indexed) VALUES " +
                        "('space', 1, 'actor', 1, 3, 'FAVORITE', 'REMOTE', 'pending-a', '{}', 1, 'source-a-repeat', 1)",
                    0,
                )
                fixture.storage.driver.execute(
                    null,
                    "INSERT INTO sync_event_fields(space_id, generation, event_key, object_key, field, object_json) " +
                        "VALUES ('space', 1, 'source-a-repeat', 'source-a', 'FAVORITE', '{}')",
                    0,
                )
                runStore.finish(run.runId, SyncRunState.PARTIAL, "projection_pending", "terminal-owner")
                runStore.finish(other.runId, SyncRunState.PARTIAL, "projection_pending", "other-owner")
                val firstSummary = requireNotNull(runStore.terminalSummary(run.runId))
                assertEquals(2L, firstSummary.pendingDownloadBatches)
                assertEquals(5L, firstSummary.pendingDownloadEvents)
                assertEquals(1L, firstSummary.sourceUnavailableFields)
                setup.panel.act(SyncPanelAction.Close)
                setup.panel.act(SyncPanelAction.Open)
                val selected = setup.panel.state.value
                assertEquals(other.runId, selected.run?.runId)
                assertEquals(9L, selected.terminalSummary?.pendingDownloadEvents)
                assertEquals(1L, selected.terminalSummary?.sourceUnavailableFields)

                val reopened = setup.runtime()
                try {
                    val panel = reopened.panel as mihon.data.sync.runtime.SyncPanelController
                    panel.dispatch(SyncPanelAction.Open)
                    panel.awaitIdle()
                    assertEquals(other.runId, panel.state.value.run?.runId)
                    assertEquals(1L, panel.state.value.terminalSummary?.pendingDownloadBatches)
                    assertEquals(9L, panel.state.value.terminalSummary?.pendingDownloadEvents)
                    assertEquals(1L, panel.state.value.terminalSummary?.sourceUnavailableFields)

                    panel.act(SyncPanelAction.RetrySync)
                    withTimeout(5_000) { panel.state.first { it.run?.runId == other.runId && it.run.attemptId > 1 } }
                    assertEquals(other.runId, panel.state.value.run?.runId)
                    assertEquals(0L, runStore.get(other.runId)?.confirmedItems)
                    assertEquals(1L, runStore.terminalSummary(other.runId)?.pendingDownloadBatches)
                } finally {
                    reopened.stopPanel()
                }
            }
        }
    }

    @Test
    fun `partial runtime writes failure report and cold panel regenerates missing file`() = runBlocking {
        Fixture().use { fixture ->
            SyncOnboardingFixture(fixture.storage, fixture.preferences, fixture.client).use { setup ->
                setup.existing("")
                setup.authorize()
                setup.begin()
                val directory = Files.createTempDirectory("mihon-runtime-failures-")
                val runtime = setup.runtime(failureLogDirectory = directory.toString().toPath())
                var reopened: SyncRuntime? = null
                try {
                    val run = runtime.runStore.start("space", 1, SyncTrigger.MANUAL)
                    assertTrue(runtime.runStore.claim(run.runId, "failure-owner", 1))
                    runtime.runStore.expectDownload(run.runId, "failure-owner", "missing-description", 1)
                    val key = mihon.domain.sync.SyncObjectKey(
                        mihon.domain.sync.SyncObjectType.MANGA,
                        sourceId = "1",
                        originalUrl = "/missing-description",
                    )
                    val event = SyncEventEnvelope(
                        1,
                        "space",
                        1,
                        "remote",
                        1,
                        1,
                        SyncCategory.FAVORITE,
                        listOf(SyncEffect("favorite", key, SyncField.FAVORITE, SyncEffectKind.ADD)),
                        SyncOrigin.USER,
                        batchId = "missing-description",
                    )
                    val reception = SyncInboxStore(fixture.storage.handler).ingest(
                        SyncBatch(1, "space", 1, "missing-description", listOf(event)),
                    )
                    assertTrue(reception.accepted)
                    runtime.projector.project("space", 1)
                    val unresolved = fixture.storage.handler.await {
                        sync_inboxQueries.getFieldState("space", 1, key.stableKey, "FAVORITE").executeAsOne()
                    }
                    assertEquals("DESCRIPTION", unresolved.status)
                    runtime.runStore.finish(run.runId, SyncRunState.PARTIAL, "projection_pending", "failure-owner")
                    assertEquals(SyncRunStatus.PARTIAL, runtime.coordinator.synchronize(SyncTrigger.MANUAL).status)
                    val files = Files.list(directory).use { it.toList() }
                    assertEquals(1, files.size)
                    assertTrue(Files.readString(files.single()).contains("DESCRIPTION"))

                    val coldRuntime = setup.runtime(failureLogDirectory = directory.toString().toPath())
                    reopened = coldRuntime
                    val panel = coldRuntime.panel as mihon.data.sync.runtime.SyncPanelController
                    panel.dispatch(SyncPanelAction.Open)
                    panel.awaitIdle()
                    val ready = panel.state.value.failureLog as mihon.data.sync.runtime.SyncFailureLogStatus.Ready
                    assertEquals(files.single().toString(), ready.path)
                    Files.delete(files.single())
                    panel.dispatch(SyncPanelAction.Close)
                    panel.awaitIdle()
                    panel.dispatch(SyncPanelAction.Open)
                    panel.awaitIdle()
                    val regenerated = panel.state.value.failureLog as mihon.data.sync.runtime.SyncFailureLogStatus.Ready
                    assertTrue(Files.exists(java.nio.file.Path.of(regenerated.path)))
                } finally {
                    reopened?.stopPanel()
                    runtime.stopPanel()
                    directory.toFile().deleteRecursively()
                }
            }
        }
    }

    @Test
    fun `manual continuation reuses the resumed run instead of creating a second run`() = runBlocking {
        Fixture().use { f ->
            SyncOnboardingFixture(f.storage, f.preferences, f.client).use { setup ->
                setup.existing("")
                setup.authorize("access-secret")
                setup.begin()
                val runtime = setup.runtime
                val connection = requireNotNull(runtime.connection())
                val run = runtime.runStore.start(connection.spaceId, connection.generation, SyncTrigger.MANUAL)
                runtime.runStore.pause(run.runId)
                runtime.runStore.resumeIfAllowed(run.runId)

                assertEquals(SyncRunStatus.SUCCESS, runtime.coordinator.synchronize(SyncTrigger.MANUAL).status)
                assertEquals(SyncRunState.SUCCEEDED, runtime.runStore.get(run.runId)?.state)
            }
        }
    }

    @Test
    fun `schema 49 missing favorite date table resumes the blocked sync after migration`() = runBlocking {
        Fixture().use { f ->
            SyncOnboardingFixture(f.storage, f.preferences, f.client).use { setup ->
                setup.existing("")
                setup.authorize()
                setup.begin()
                val runtime = setup.runtime
                val driver = f.storage.driver
                val runs = runtime.runStore
                runtime.stopPanel()
                listOf("sync_auth_scopes", "sync_auth_outbox", "sync_auth_inbox").forEach { table ->
                    driver.execute(null, "DROP TABLE $table", 0)
                }
                driver.execute(null, "DROP TABLE sync_favorite_date_imports", 0)
                driver.execute(null, "PRAGMA user_version = 49", 0)
                val broken = runtime.coordinator.synchronize(SyncTrigger.PERIODIC)
                assertEquals(SyncRunProblem.UNKNOWN, broken.problem)
                val run = requireNotNull(runs.active("space", 1))
                assertEquals(SyncRunState.BLOCKED, run.state)
                assertEquals("CHECKING", run.phase.name)

                DatabaseMigration.migrateAtomically(driver, 49, Database.Schema.version)

                val reopened = setup.runtime()
                try {
                    assertTrue(reopened.hasResumableRun())
                    assertTrue(reopened.resumeIfNeeded())
                    assertEquals(SyncRunState.SUCCEEDED, runs.get(run.runId)?.state)
                    assertEquals(2L, runs.get(run.runId)?.attemptId)
                    assertNull(runs.active("space", 1))
                } finally {
                    reopened.stopPanel()
                }
            }
        }
    }

    @Test
    fun `unknown outside merging never permits automatic remote recovery`() = runBlocking {
        Fixture().use { f ->
            SyncOnboardingFixture(f.storage, f.preferences, f.client).use { setup ->
                setup.existing("")
                setup.authorize("access-secret")
                setup.begin()
                val runtime = setup.runtime
                val run = runtime.runStore.start("space", 1, SyncTrigger.MANUAL)
                assertTrue(runtime.runStore.claim(run.runId, "test-owner", 1))
                runtime.runStore.finish(run.runId, SyncRunState.BLOCKED, "UNKNOWN", "test-owner")
                DatabaseMigration.migrateAtomically(f.storage.driver, 49, Database.Schema.version)
                val requests = setup.git.server.requestCount
                assertFalse(runtime.resumeIfNeeded())
                assertEquals(SyncRunState.BLOCKED, runtime.runStore.get(run.runId)!!.state)
                assertEquals(requests, setup.git.server.requestCount)
            }
        }
    }

    @Test
    fun `system recovery reclaims an orphaned run while user pause stays paused`() = runBlocking {
        Fixture().use { f ->
            SyncOnboardingFixture(f.storage, f.preferences, f.client).use { setup ->
                setup.existing("")
                setup.authorize("access-secret")
                setup.begin()
                val runtime = setup.runtime
                val connection = requireNotNull(runtime.connection())
                val orphan = runtime.runStore.start(connection.spaceId, connection.generation, SyncTrigger.RECOVERY)
                assertTrue(runtime.runStore.claim(orphan.runId, "dead-process", 1))
                assertTrue(runtime.resumeIfNeeded())
                assertEquals(SyncRunState.SUCCEEDED, runtime.runStore.get(orphan.runId)?.state)

                val paused = runtime.runStore.start(connection.spaceId, connection.generation, SyncTrigger.MANUAL)
                runtime.runStore.pause(paused.runId)
                assertFalse(runtime.resumeIfNeeded())
                assertEquals(SyncRunState.PAUSED_USER, runtime.runStore.get(paused.runId)?.state)
            }
        }
    }

    @Test
    fun `system recovery reclaims an owner left in waiting retry`() = runBlocking {
        Fixture().use { f ->
            SyncOnboardingFixture(f.storage, f.preferences, f.client).use { setup ->
                setup.existing("")
                setup.authorize("access-secret")
                setup.begin()
                val runtime = setup.runtime
                val connection = requireNotNull(runtime.connection())
                val orphan = runtime.runStore.start(connection.spaceId, connection.generation, SyncTrigger.RECOVERY)
                assertTrue(runtime.runStore.claim(orphan.runId, "dead-process", 1))
                runtime.runStore.progress(
                    orphan.runId,
                    mihon.data.sync.runtime.SyncRunPhase.UPLOADING,
                    processed = 1,
                    total = 2,
                    state = SyncRunState.WAITING_RETRY,
                    ownerSession = "dead-process",
                )

                assertTrue(runtime.resumeIfNeeded())
                assertEquals(SyncRunState.SUCCEEDED, runtime.runStore.get(orphan.runId)?.state)
            }
        }
    }

    @Test
    fun `startup never replaces a user paused run`() = runBlocking {
        Fixture().use { f ->
            SyncOnboardingFixture(f.storage, f.preferences, f.client).use { setup ->
                setup.existing("")
                setup.authorize("access-secret")
                setup.begin()
                val runtime = setup.runtime
                val connection = requireNotNull(runtime.connection())
                val paused = runtime.runStore.start(connection.spaceId, connection.generation, SyncTrigger.MANUAL)
                runtime.runStore.pause(paused.runId)

                assertEquals(SyncRunStatus.SKIPPED, runtime.coordinator.synchronize(SyncTrigger.STARTUP).status)
                assertEquals(
                    SyncRunState.PAUSED_USER,
                    runtime.runStore.active(connection.spaceId, connection.generation)?.state,
                )
                assertEquals(paused.runId, runtime.runStore.latest(connection.spaceId, connection.generation)?.runId)
            }
        }
    }

    @Test
    fun `startup recovers a legacy exhausted automatic run`() = runBlocking {
        Fixture().use { f ->
            SyncOnboardingFixture(f.storage, f.preferences, f.client).use { setup ->
                setup.existing("")
                setup.authorize("access-secret")
                setup.begin()
                val runtime = setup.runtime
                val connection = requireNotNull(runtime.connection())
                val exhausted = runtime.runStore.start(connection.spaceId, connection.generation, SyncTrigger.RECOVERY)
                runtime.runStore.finish(exhausted.runId, SyncRunState.FAILED, "retry_exhausted")

                assertEquals(SyncRunStatus.SUCCESS, runtime.coordinator.synchronize(SyncTrigger.STARTUP).status)
                assertEquals(SyncRunState.FAILED, runtime.runStore.get(exhausted.runId)!!.state)
                assertEquals(
                    SyncRunState.SUCCEEDED,
                    runtime.runStore.latest(connection.spaceId, connection.generation)!!.state,
                )
            }
        }
    }

    @Test
    fun `reopened panel restores retry exhausted and blocked runs`() = runBlocking {
        Fixture().use { f ->
            SyncOnboardingFixture(f.storage, f.preferences, f.client).use { setup ->
                setup.existing("")
                setup.authorize("access-secret")
                setup.begin()
                val runtime = setup.runtime
                val connection = requireNotNull(runtime.connection())

                setup.panel.act(SyncPanelAction.Close)
                val exhausted = runtime.runStore.start(connection.spaceId, connection.generation, SyncTrigger.RECOVERY)
                runtime.runStore.finish(exhausted.runId, SyncRunState.FAILED, "retry_exhausted")
                setup.panel.act(SyncPanelAction.Open)
                assertEquals(SyncRunState.FAILED, setup.panel.state.value.run?.state)
                assertEquals(SyncRunProblem.NETWORK, setup.panel.state.value.problem)

                setup.panel.act(SyncPanelAction.Close)
                val blocked = runtime.runStore.start(connection.spaceId, connection.generation, SyncTrigger.MANUAL)
                runtime.runStore.finish(blocked.runId, SyncRunState.BLOCKED, "AUTHORIZATION")
                setup.panel.act(SyncPanelAction.Open)
                assertEquals(SyncRunState.BLOCKED, setup.panel.state.value.run?.state)
                assertEquals(SyncRunProblem.AUTHORIZATION, setup.panel.state.value.problem)
            }
        }
    }

    @Test
    fun `reopened panel keeps the latest successful run available for review`() = runBlocking {
        Fixture().use { f ->
            SyncOnboardingFixture(f.storage, f.preferences, f.client).use { setup ->
                setup.existing("")
                setup.authorize("access-secret")
                setup.begin()
                val runtime = setup.runtime

                setup.panel.act(SyncPanelAction.Close)
                assertEquals(SyncRunStatus.SUCCESS, runtime.coordinator.synchronize(SyncTrigger.MANUAL).status)
                assertEquals(0L, runtime.liveProgress.value?.totalItems)
                assertEquals(0L, runtime.liveProgress.value?.completedItems)
                setup.panel.act(SyncPanelAction.Open)

                assertEquals(SyncRunState.SUCCEEDED, setup.panel.state.value.run?.state)
            }
        }
    }

    @Test
    fun `manual retry supersedes blocked run so periodic sync can continue`() = runBlocking {
        Fixture().use { f ->
            SyncOnboardingFixture(f.storage, f.preferences, f.client).use { setup ->
                setup.existing("")
                setup.authorize("access-secret")
                setup.begin()
                val runtime = setup.runtime
                val connection = requireNotNull(runtime.connection())
                val blocked = runtime.runStore.start(connection.spaceId, connection.generation, SyncTrigger.MANUAL)
                runtime.runStore.finish(blocked.runId, SyncRunState.BLOCKED, "AUTHORIZATION")

                assertEquals(SyncRunStatus.SUCCESS, runtime.coordinator.synchronize(SyncTrigger.MANUAL).status)
                assertEquals(SyncRunState.CANCELLED, runtime.runStore.get(blocked.runId)?.state)
                assertEquals(SyncRunStatus.SUCCESS, runtime.coordinator.synchronize(SyncTrigger.PERIODIC).status)
            }
        }
    }

    @Test
    fun `missing authorization and unavailable secure storage are distinct safe failures`() = runBlocking {
        Fixture().use { f ->
            SyncOnboardingFixture(f.storage).use { setup ->
                setup.existing("")
                setup.authorize()
                setup.begin()
                val runtime = setup.runtime
                runtime.credentials.clear()
                assertEquals(SyncRunProblem.AUTHORIZATION, runtime.coordinator.synchronize(SyncTrigger.MANUAL).problem)
                assertEquals(SyncRunState.BLOCKED, runtime.runStore.active("space", 1)?.state)
                val blocked = requireNotNull(runtime.runStore.active("space", 1))
                val requests = setup.git.server.requestCount
                setup.secure.fail = true
                val failedStorage = runtime.coordinator.synchronize(SyncTrigger.MANUAL)
                assertEquals(SyncRunProblem.STORAGE, failedStorage.problem)
                assertEquals(SyncRunStatus.FAILED, failedStorage.status)
                assertEquals(blocked, runtime.runStore.active("space", 1))
                assertEquals(requests, setup.git.server.requestCount)
            }
        }
    }

    @Test
    fun `unconfigured runtime does not access credentials or network and invalid periods are rejected`() = runBlocking {
        Fixture().use { f ->
            val runtime = f.runtime("https://example.invalid")
            f.secure.fail = true
            assertEquals(SyncRunStatus.SKIPPED, runtime.coordinator.synchronize(SyncTrigger.STARTUP).status)
            assertEquals(0, f.networkCalls)
            assertEquals(60, runtime.preferences.intervalMinutes())
            assertThrows(IllegalArgumentException::class.java) { runtime.preferences.setInterval(7) }
            runtime.preferences.setInterval(0)
            assertEquals(0, runtime.preferences.intervalMinutes())
        }
    }

    @Test
    fun `restoring a database without this devices secure binding renews actor before reconnecting`() = runBlocking {
        Fixture().use { f ->
            SyncOnboardingFixture(f.storage).use { setup ->
                setup.existing("")
                setup.authorize()
                f.storage.connect("old-device", setup.repository)
                setup.begin()
                val first = f.storage.handler.await { sync_journalQueries.getActiveActor().executeAsOne() }
                assertNotEquals("old-device", first.actor_id)
                assertEquals(2L, first.epoch)
                setup.begin()
                assertEquals(first, f.storage.handler.await { sync_journalQueries.getActiveActor().executeAsOne() })
            }
        }
    }

    private fun token() = GitHubAccessToken("access-secret", null, "bearer", emptySet(), null, null)

    private fun remoteBatch() = SyncBatch(
        protocolVersion = 1,
        spaceId = "space",
        generation = 1,
        batchId = "manifest-remote-batch",
        events = listOf(
            SyncEventEnvelope(
                protocolVersion = 1,
                spaceId = "space",
                generation = 1,
                actorId = "sender",
                epoch = 1,
                seq = 1,
                category = SyncCategory.FAVORITE,
                effects = listOf(
                    SyncEffect(
                        effectId = "favorite",
                        objectKey = SyncObjectKey(SyncObjectType.MANGA, sourceId = "1", originalUrl = "/remote"),
                        field = SyncField.FAVORITE,
                        kind = SyncEffectKind.ADD,
                    ),
                ),
                origin = SyncOrigin.USER,
                batchId = "manifest-remote-batch",
            ),
        ),
    )

    private class MemorySecureStore : SyncSecureStore {
        val values = mutableMapOf<String, String>()
        var fail = false
        override suspend fun read(key: String): String? {
            if (fail) throw SyncSecureStoreException()
            return values[key]
        }
        override suspend fun compareAndSet(key: String, expected: String?, value: String?): Boolean {
            if (read(key) != expected) return false
            if (value == null) values.remove(key) else values[key] = value
            return true
        }
    }

    private class Fixture : AutoCloseable {
        private val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        private val database = run {
            Database.Schema.create(driver)
            Database(
                driver,
                History.Adapter(DateColumnAdapter),
                Mangas.Adapter(StringListColumnAdapter, UpdateStrategyColumnAdapter),
            )
        }
        val storage = SyncRuntimeStorageContract.Storage(driver, JvmDatabaseHandler(database, driver))
        val secure = MemorySecureStore()
        var now = 1_000L
        private val node = Preferences.userRoot().node("mihon-sync-runtime-test-" + UUID.randomUUID())
        val preferences = DesktopPreferenceStore(node)
        var networkCalls = 0
        val client = OkHttpClient.Builder().eventListener(object : EventListener() {
            override fun callStart(call: Call) {
                networkCalls++
            }
        }).build()
        fun runtime(
            baseUrl: String,
            tokenUrl: String = "https://github.com/login/oauth/access_token",
            metrics: SyncMetrics = NoopSyncMetrics,
            sourceAvailable: (Long) -> Boolean = { true },
        ) = SyncRuntime(
            storage.handler, storage.bootstrap, storage.creators, storage.creators, sourceAvailable, secure,
            preferences, client, GitHubAuthEndpoints(accessTokenUrl = tokenUrl, apiBaseUrl = baseUrl), { now },
            syncMetrics = metrics,
        )
        override fun close() {
            storage.close()
            node.removeNode()
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdown()
        }
    }
}
