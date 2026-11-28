package eu.kanade.tachiyomi.data.sync

import android.app.Application
import android.content.Context
import androidx.work.Configuration
import androidx.work.ExistingWorkPolicy
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import androidx.work.workDataOf
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import eu.kanade.domain.DomainModule
import eu.kanade.tachiyomi.App
import eu.kanade.tachiyomi.crash.GlobalExceptionHandler
import eu.kanade.tachiyomi.data.library.CreatorDiscoveryJob
import eu.kanade.tachiyomi.data.notification.Notifications
import eu.kanade.tachiyomi.di.AppModule
import eu.kanade.tachiyomi.di.PreferenceModule
import eu.kanade.tachiyomi.extension.ExtensionManager
import eu.kanade.tachiyomi.network.AndroidCookieSessions
import eu.kanade.tachiyomi.network.AndroidCookieWebViewReleases
import eu.kanade.tachiyomi.network.NetworkHelper
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.spyk
import io.mockk.unmockkConstructor
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import mihon.data.sync.runtime.SyncRuntime
import mihon.domain.sync.runtime.SyncCoordinator
import mihon.domain.sync.runtime.SyncPreferences
import mihon.domain.sync.runtime.SyncRunPort
import mihon.domain.sync.runtime.SyncRunProblem
import mihon.domain.sync.runtime.SyncRunResult
import mihon.domain.sync.runtime.SyncRunStatus
import mihon.domain.sync.runtime.SyncTrigger
import mihon.domain.sync.security.SyncSecureStore
import okhttp3.OkHttp
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter
import tachiyomi.core.common.feedback.DiagnosticEvents
import tachiyomi.core.common.feedback.DiagnosticStore
import tachiyomi.core.common.preference.AndroidPreferenceStore
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.data.AndroidDatabaseHandler
import tachiyomi.data.Database
import tachiyomi.data.DatabaseHandler
import tachiyomi.data.DateColumnAdapter
import tachiyomi.data.History
import tachiyomi.data.Mangas
import tachiyomi.data.StringListColumnAdapter
import tachiyomi.data.UpdateStrategyColumnAdapter
import tachiyomi.domain.source.service.SourceManager
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.InjektRegistrar
import uy.kohesive.injekt.api.InjektScope
import uy.kohesive.injekt.api.addSingleton
import uy.kohesive.injekt.api.get
import uy.kohesive.injekt.registry.default.DefaultRegistrar
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
class AndroidSyncRuntimeWiringTest {
    private lateinit var previous: InjektScope
    private lateinit var context: Application
    private lateinit var preferences: PreferenceStore
    private lateinit var manager: WorkManager
    private val executor = Executors.newFixedThreadPool(2)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Before
    fun setup() {
        previous = Injekt
        Injekt = InjektScope(DefaultRegistrar())
        context = RuntimeEnvironment.getApplication()
        val shared = context.getSharedPreferences("sync-runtime-test", 0)
        shared.edit().clear().commit()
        preferences = AndroidPreferenceStore(context, shared)
        WorkManagerTestInitHelper.initializeTestWorkManager(
            context,
            Configuration.Builder().setExecutor(executor).build(),
        )
        manager = WorkManager.getInstance(context)
    }

    @After
    fun teardown() {
        scope.cancel()
        manager.cancelAllWork().result.get(5, TimeUnit.SECONDS)
        WorkManagerTestInitHelper.closeWorkDatabase()
        executor.shutdownNow()
        Injekt = previous
    }

    @Test
    fun `real application onCreate invokes the asynchronous sync entry`() {
        mockkConstructor(AppModule::class, PreferenceModule::class, DomainModule::class)
        mockkObject(GlobalExceptionHandler.Companion, Notifications, CreatorDiscoveryJob.Companion)
        mockkObject(AndroidCookieSessions, AndroidCookieWebViewReleases)
        mockkStatic(Application::class)
        val diagnosticStore = mockk<DiagnosticStore>()
        try {
            every {
                with(anyConstructed<AppModule>()) { any<InjektRegistrar>().registerInjectables() }
            } answers {
                Injekt.addSingleton(diagnosticStore)
                Injekt.addSingleton<SyncSecureStore>(mockk())
            }
            every {
                with(anyConstructed<PreferenceModule>()) { any<InjektRegistrar>().registerInjectables() }
            } returns Unit
            every {
                with(anyConstructed<DomainModule>()) { any<InjektRegistrar>().registerInjectables() }
            } returns Unit
            every { GlobalExceptionHandler.initialize(any(), any()) } returns Unit
            every { Notifications.createChannels(any()) } returns Unit
            every { AndroidCookieSessions.beginInitialization() } returns Unit
            every { AndroidCookieSessions.initialize(any(), any(), any()) } returns Unit
            every { AndroidCookieWebViewReleases.install(any()) } returns Unit
            every { Application.getProcessName() } returns context.packageName
            val sentinel = IllegalStateException("End of isolated startup fixture")
            every { CreatorDiscoveryJob.schedule(any()) } throws sentinel
            val app = spyk(App())
            ReflectionHelpers.callInstanceMethod<Unit>(
                app,
                "attachBaseContext",
                ClassParameter.from(Context::class.java, context),
            )
            var started = false
            every { app.startSync(any()) } answers { started = true }
            val result = runCatching { app.onCreate() }
            assertSame(sentinel, result.exceptionOrNull())
            assertTrue("App.onCreate must invoke the separately verified asynchronous entry", started)
        } finally {
            DiagnosticEvents.uninstall(diagnosticStore)
            unmockkStatic(Application::class)
            unmockkObject(AndroidCookieSessions, AndroidCookieWebViewReleases)
            unmockkObject(GlobalExceptionHandler.Companion, Notifications, CreatorDiscoveryJob.Companion)
            unmockkConstructor(AppModule::class, PreferenceModule::class, DomainModule::class)
        }
    }

    @Test
    fun `DomainModule and production worker share the same unconfigured runtime`() = runBlocking {
        OkHttp.initialize(context)
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            Database.Schema.create(driver)
            val database = Database(
                driver,
                History.Adapter(DateColumnAdapter),
                Mangas.Adapter(StringListColumnAdapter, UpdateStrategyColumnAdapter),
            )
            val networkCalls = AtomicInteger()
            val client = OkHttpClient.Builder().addInterceptor {
                networkCalls.incrementAndGet()
                error("Unconfigured synchronization must not use the network")
            }.build()
            val network = mockk<NetworkHelper> {
                every { this@mockk.client } returns client
                every { cookieJar } returns mockk()
            }
            Injekt.addSingleton(context)
            Injekt.addSingleton<DatabaseHandler>(AndroidDatabaseHandler(database, driver))
            Injekt.importModule(PreferenceModule(context))
            Injekt.addSingleton<PreferenceStore>(preferences)
            Injekt.addSingleton(network)
            val sources = mockk<SourceManager>()
            every { sources.get(any()) } returns null
            Injekt.addSingleton(sources)
            Injekt.addSingleton<ExtensionManager>(mockk())
            Injekt.importModule(DomainModule())
            val runtime = Injekt.get<SyncRuntime>()
            val configuredRepository = eu.kanade.tachiyomi.BuildConfig.SYNC_ACCEPTANCE_REPOSITORY
            assertEquals(configuredRepository.ifEmpty { "mihon-sync" }, runtime.repositoryScope.repositoryName)
            assertEquals(configuredRepository.isNotEmpty(), runtime.repositoryScope.isolated)
            assertSame(runtime, Injekt.get<SyncRuntime>())
            assertEquals(
                context.cacheDir.resolve("mihon-sync-objects").absolutePath,
                property(runtime, "persistentObjectCacheDirectory").toString(),
            )
            assertTrue(Injekt.get<SyncSecureStore>() is AndroidSyncSecureStore)
            assertEquals(
                context.filesDir.resolve("sync-failures").absolutePath,
                property(runtime, "failureLogDirectory").toString(),
            )
            assertEquals(
                context.cacheDir.resolve("sync-diagnostics").absolutePath,
                runtime.diagnosticDirectory.toString(),
            )
            val diagnostic = runtime.diagnostics.capture(mihon.data.sync.runtime.SyncPanelState())
            assertEquals(eu.kanade.tachiyomi.BuildConfig.VERSION_NAME, diagnostic.environment.appVersion)
            assertEquals(eu.kanade.tachiyomi.BuildConfig.COMMIT_SHA, diagnostic.environment.sourceRevision)
            assertEquals(eu.kanade.tachiyomi.BuildConfig.APPLICATION_ID, diagnostic.environment.releaseIdentity)
            val worker = TestListenableWorkerBuilder<SyncWorker>(context).build()
            assertEquals(ListenableWorker.Result.success(), worker.doWork())
            assertEquals(1L, runtime.coordinator.activity.value.completion)
            assertEquals(SyncRunStatus.SKIPPED, runtime.coordinator.activity.value.result?.status)
            assertEquals(0, networkCalls.get())
            val captured = runtime.diagnostics.capture(mihon.data.sync.runtime.SyncPanelState())
            val exported = requireNotNull(runtime.diagnostics.export(captured))
            val json = kotlinx.serialization.json.Json.parseToJsonElement(java.io.File(exported).readText())
                as kotlinx.serialization.json.JsonObject
            val journal = json["journal"] as? kotlinx.serialization.json.JsonObject
            assertTrue("production Android worker and export must share a durable journal", journal != null)
            val events = journal?.get("events") as? kotlinx.serialization.json.JsonArray
            assertTrue("a real unconfigured worker must retain its skip reason", events?.isNotEmpty() == true)
            assertTrue(context.filesDir.resolve("sync-diagnostics-journal").isDirectory)
        }
    }

    @Test
    fun `first periodic work waits for the deadline shown by the panel`() = runBlocking {
        val runtime = runtime { SyncRunResult(SyncRunStatus.SKIPPED) }
        val anchor = System.currentTimeMillis()
        runtime.preferences.startup.set(false)
        runtime.preferences.scheduleAnchor.set(anchor)
        AndroidSyncScheduler(context, runtime).start(scope)
        val first = awaitWork { it.state == WorkInfo.State.ENQUEUED }
        assertEquals(anchor + TimeUnit.MINUTES.toMillis(60), first.nextScheduleTimeMillis)
        assertTrue(first.nextScheduleTimeMillis > System.currentTimeMillis())
    }

    @Test
    fun `manual completion and period changes move the existing work deadline`() = runBlocking {
        val anchor = System.currentTimeMillis()
        var completedAt = anchor + TimeUnit.MINUTES.toMillis(5)
        val prefs = SyncPreferences(preferences)
        val runtime = runtime {
            // The exchange boundary produces timestamps; scheduling must observe their persisted values.
            prefs.lastAttempt.set(completedAt - 1)
            prefs.lastSuccess.set(completedAt)
            SyncRunResult(SyncRunStatus.SUCCESS)
        }
        prefs.startup.set(false)
        prefs.scheduleAnchor.set(anchor)
        AndroidSyncScheduler(context, runtime).start(scope)
        val first = awaitWork { it.state == WorkInfo.State.ENQUEUED }
        assertEquals(SyncRunStatus.SUCCESS, runtime.coordinator.synchronize(SyncTrigger.MANUAL).status)
        assertDeadline(first, completedAt + TimeUnit.MINUTES.toMillis(60))
        completedAt += TimeUnit.MINUTES.toMillis(5)
        prefs.scheduleAnchor.set(completedAt)
        prefs.setInterval(15)
        assertDeadline(first, completedAt + TimeUnit.MINUTES.toMillis(15))
        assertEquals(first.id, manager.getWorkInfosForUniqueWork(AndroidSyncScheduler.WORK_NAME).get().single().id)
        prefs.setInterval(0)
        assertEquals(WorkInfo.State.CANCELLED, awaitWork { it.state == WorkInfo.State.CANCELLED }.state)
    }

    @Test
    fun `period changes update one connected job and disabling cancels it`() = runBlocking {
        val runtime = runtime { SyncRunResult(SyncRunStatus.SKIPPED) }
        runtime.preferences.startup.set(false)
        AndroidSyncScheduler(context, runtime).start(scope)
        val first = awaitWork { it.state == WorkInfo.State.ENQUEUED }
        var spec = spec(first)
        assertEquals(TimeUnit.MINUTES.toMillis(60), property(spec, "intervalDuration"))
        assertEquals(
            NetworkType.CONNECTED,
            (property(spec, "constraints") as androidx.work.Constraints).requiredNetworkType,
        )
        val generation = property(spec, "generation")
        runtime.preferences.lastAttempt.set(900)
        delay(200)
        assertEquals(generation, property(spec(first), "generation"))
        runtime.preferences.setInterval(15)
        withTimeout(5000) {
            while (property(spec(first), "intervalDuration") != TimeUnit.MINUTES.toMillis(15)) delay(20)
        }
        assertEquals(first.id, manager.getWorkInfosForUniqueWork(AndroidSyncScheduler.WORK_NAME).get().single().id)
        runtime.preferences.setInterval(0)
        assertEquals(WorkInfo.State.CANCELLED, awaitWork { it.state == WorkInfo.State.CANCELLED }.state)
    }

    @Test
    fun `application startup returns before synchronization and obeys the startup option`() = runBlocking {
        val entered = CompletableDeferred<SyncTrigger>()
        val runtime = runtime {
            entered.complete(it)
            awaitCancellation()
        }
        runtime.preferences.setInterval(0)
        Injekt.addSingleton(AndroidSyncScheduler(context, runtime))
        val recoveryStore = tachiyomi.core.common.preference.AndroidPreferenceStore(
            context,
            context.getSharedPreferences("startup-recovery-${System.nanoTime()}", Context.MODE_PRIVATE),
        )
        Injekt.addSingleton(
            tachiyomi.domain.category.interactor.DeleteCategory(
                mockk(relaxed = true),
                tachiyomi.domain.library.service.LibraryPreferences(recoveryStore),
                tachiyomi.domain.download.service.DownloadPreferences(recoveryStore),
            ),
        )
        App().startSync(scope)
        assertEquals(SyncTrigger.STARTUP, withTimeout(5000) { entered.await() })
        assertTrue(runtime.coordinator.activity.value.running)
        scope.cancel()
        val disabledScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val calls = AtomicInteger()
            val disabled = runtime {
                calls.incrementAndGet()
                SyncRunResult(SyncRunStatus.SKIPPED)
            }
            disabled.preferences.startup.set(false)
            AndroidSyncScheduler(context, disabled).start(disabledScope)
            delay(200)
            assertEquals(0, calls.get())
        } finally {
            disabledScope.cancel()
        }
    }

    @Test
    fun `cancelled startup leaves the periodic preference subscription active`() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val runtime = runtime {
            entered.complete(Unit)
            awaitCancellation()
        }
        runtime.preferences.setInterval(0)
        AndroidSyncScheduler(context, runtime).start(scope)
        withTimeout(5000) { entered.await() }
        runtime.coordinator.cancelAndJoin()
        runtime.preferences.setInterval(15)
        val info = awaitWork { it.state == WorkInfo.State.ENQUEUED }
        assertEquals(TimeUnit.MINUTES.toMillis(15), property(spec(info), "intervalDuration"))
        runtime.preferences.setInterval(0)
        awaitWork { it.state == WorkInfo.State.CANCELLED }
        Unit
    }

    @Test
    fun `worker persists network retry state instead of adding a second WorkManager budget`() = runBlocking {
        var currentProblem = SyncRunProblem.NETWORK
        runtime { SyncRunResult(SyncRunStatus.FAILED, problem = currentProblem) }
        for (problem in SyncRunProblem.entries) {
            currentProblem = problem
            val result = TestListenableWorkerBuilder<SyncWorker>(context)
                .setRunAttemptCount(0)
                .build()
                .doWork()
            assertEquals(
                if (problem == SyncRunProblem.NETWORK) {
                    ListenableWorker.Result.success()
                } else {
                    ListenableWorker.Result.failure()
                },
                result,
            )
        }
    }

    @Test
    fun `worker treats persisted manual decisions as a completed scheduling attempt`() = runBlocking {
        runtime { SyncRunResult(SyncRunStatus.PARTIAL, uploaded = 4, pending = 3) }
        val worker = TestListenableWorkerBuilder<SyncWorker>(context).build()

        assertEquals(ListenableWorker.Result.success(), worker.doWork())
    }

    @Test
    fun `worker does not treat unresolved projection as a completed scheduling attempt`() = runBlocking {
        runtime { SyncRunResult(SyncRunStatus.PARTIAL, downloaded = 1, pending = 0) }
        val worker = TestListenableWorkerBuilder<SyncWorker>(context).build()

        assertEquals(ListenableWorker.Result.failure(), worker.doWork())
    }

    @Test
    fun `recovery worker does not execute the same run twice`() = runBlocking {
        var calls = 0
        val runtime = runtime {
            calls++
            SyncRunResult(SyncRunStatus.SKIPPED)
        }
        coEvery { runtime.scheduledRecoveryDelayMillis(any()) } returns 0L
        coEvery { runtime.resumeIfNeeded() } returns true
        val worker = TestListenableWorkerBuilder<SyncWorker>(context)
            .setInputData(workDataOf(SyncWorker.RECOVERY_KEY to true))
            .build()

        assertEquals(ListenableWorker.Result.success(), worker.doWork())
        assertEquals(0, calls)
    }

    @Test
    fun `recovery worker retains its durable wake while authorization or local recovery remains`() = runBlocking {
        val runtime = runtime { SyncRunResult(SyncRunStatus.SKIPPED) }
        coEvery { runtime.hasResumableRun() } returns true
        coEvery { runtime.scheduledRecoveryDelayMillis(any()) } returns 0L
        coEvery { runtime.resumeIfNeeded() } returns true
        val worker = TestListenableWorkerBuilder<SyncWorker>(context)
            .setInputData(workDataOf(SyncWorker.RECOVERY_KEY to true))
            .build()

        assertEquals(ListenableWorker.Result.retry(), worker.doWork())
        assertEquals(0L, runtime.coordinator.activity.value.completion)
    }

    @Test
    fun `foreground local recovery schedules a durable wake without a coordinator completion`() = runBlocking {
        val runtime = runtime { SyncRunResult(SyncRunStatus.SKIPPED) }
        coEvery { runtime.scheduledRecoveryDelayMillis(any()) } returns 15_000L
        coEvery { runtime.resumeIfNeeded() } returns true

        AndroidSyncScheduler(context, runtime).resumeIfNeeded(scope).join()

        val info = withTimeout(5_000) {
            var scheduled: WorkInfo? = null
            while (scheduled == null) {
                scheduled = manager.getWorkInfosForUniqueWork(AndroidSyncScheduler.RECOVERY_WORK_NAME).get()
                    .firstOrNull { it.state == WorkInfo.State.ENQUEUED }
                if (scheduled == null) delay(20)
            }
            requireNotNull(scheduled)
        }
        assertEquals(0L, runtime.coordinator.activity.value.completion)
        assertEquals(15_000L, property(spec(info), "initialDelay"))
        assertEquals(
            NetworkType.CONNECTED,
            (property(spec(info), "constraints") as androidx.work.Constraints).requiredNetworkType,
        )
    }

    @Test
    fun `recovery worker leaves a delayed retry for its scheduled wake`() = runBlocking {
        var calls = 0
        val runtime = runtime {
            calls++
            SyncRunResult(SyncRunStatus.SKIPPED)
        }
        coEvery { runtime.scheduledRecoveryDelayMillis(any()) } returns 15_000L
        val worker = TestListenableWorkerBuilder<SyncWorker>(context)
            .setInputData(workDataOf(SyncWorker.RECOVERY_KEY to true))
            .build()

        assertEquals(ListenableWorker.Result.retry(), worker.doWork())
        assertEquals(0, calls)
    }

    @Test
    fun `manual network failure schedules a durable recovery wake`() = runBlocking {
        val runtime = runtime { SyncRunResult(SyncRunStatus.FAILED, problem = SyncRunProblem.NETWORK) }
        coEvery { runtime.scheduledRecoveryDelayMillis(any()) } returns 15_000L
        runtime.preferences.startup.set(false)
        AndroidSyncScheduler(context, runtime).start(scope)

        assertEquals(SyncRunProblem.NETWORK, runtime.coordinator.synchronize(SyncTrigger.MANUAL).problem)
        var recovery: WorkInfo? = null
        withTimeout(5_000) {
            while (recovery == null) {
                recovery = manager.getWorkInfosForUniqueWork(AndroidSyncScheduler.RECOVERY_WORK_NAME).get()
                    .firstOrNull { it.state == WorkInfo.State.ENQUEUED }
                if (recovery == null) delay(20)
            }
        }
        val recoveryInfo = requireNotNull(recovery)
        assertEquals(
            NetworkType.CONNECTED,
            property(spec(recoveryInfo), "constraints").let {
                it as androidx.work.Constraints
            }.requiredNetworkType,
        )
    }

    @Test
    fun `foreground recovery leaves a user paused run without a new durable wake`() = runBlocking {
        val runtime = runtime { SyncRunResult(SyncRunStatus.SKIPPED) }

        AndroidSyncScheduler(context, runtime).resumeIfNeeded(scope).join()

        assertTrue(manager.getWorkInfosForUniqueWork(AndroidSyncScheduler.RECOVERY_WORK_NAME).get().isEmpty())
        assertEquals(0L, runtime.coordinator.activity.value.completion)
    }

    @Test
    fun `recovery observer survives storage failure and schedules non network recovery`() = runBlocking {
        val startupEntered = CompletableDeferred<Unit>()
        val failedCheck = CompletableDeferred<Unit>()
        val runtime = runtime { SyncRunResult(SyncRunStatus.PARTIAL, problem = SyncRunProblem.STORAGE) }
        runtime.preferences.startup.set(false)
        coEvery { runtime.resumeIfNeeded() } coAnswers {
            startupEntered.complete(Unit)
            awaitCancellation()
        }
        val checks = AtomicInteger()
        coEvery { runtime.scheduledRecoveryDelayMillis(any()) } answers {
            if (checks.incrementAndGet() == 1) {
                failedCheck.complete(Unit)
                throw IllegalStateException("Temporary secure storage failure")
            }
            15_000L
        }
        AndroidSyncScheduler(context, runtime).start(scope)
        withTimeout(5_000) { startupEntered.await() }

        runtime.coordinator.synchronize(SyncTrigger.MANUAL)
        withTimeout(5_000) { failedCheck.await() }
        runtime.coordinator.synchronize(SyncTrigger.MANUAL)

        val info = withTimeout(5_000) {
            var scheduled: WorkInfo? = null
            while (scheduled == null) {
                scheduled = manager.getWorkInfosForUniqueWork(AndroidSyncScheduler.RECOVERY_WORK_NAME).get()
                    .firstOrNull { it.state == WorkInfo.State.ENQUEUED }
                if (scheduled == null) delay(20)
            }
            requireNotNull(scheduled)
        }
        assertTrue(checks.get() >= 2)
        assertEquals(15_000L, property(spec(info), "initialDelay"))
    }

    @Test
    fun `a running recovery worker can schedule its network retry before returning`() = runBlocking {
        val startup = CompletableDeferred<Unit>()
        val startupDeadlineChecked = CompletableDeferred<Unit>()
        val returnedFromExchange = CompletableDeferred<Unit>()
        val releaseWorker = CompletableDeferred<Unit>()
        val armed = AtomicBoolean()
        val deadline = AtomicLong()
        val runtime = runtime {
            deadline.set(15_000L)
            SyncRunResult(SyncRunStatus.FAILED, problem = SyncRunProblem.NETWORK)
        }
        runtime.preferences.startup.set(false)
        coEvery { runtime.scheduledRecoveryDelayMillis(any()) } answers {
            if (armed.get()) {
                deadline.get()
            } else {
                startupDeadlineChecked.complete(Unit)
                null
            }
        }
        coEvery { runtime.resumeIfNeeded() } coAnswers {
            if (!armed.get()) {
                startup.complete(Unit)
                false
            } else {
                runtime.coordinator.synchronize(SyncTrigger.RECOVERY)
                returnedFromExchange.complete(Unit)
                releaseWorker.await()
                true
            }
        }
        AndroidSyncScheduler(context, runtime).start(scope)
        withTimeout(5_000) { startup.await() }
        withTimeout(5_000) { startupDeadlineChecked.await() }
        armed.set(true)
        val request = OneTimeWorkRequestBuilder<SyncWorker>()
            .setInputData(workDataOf(SyncWorker.RECOVERY_KEY to true)).build()
        manager.enqueueUniqueWork(AndroidSyncScheduler.RECOVERY_WORK_NAME, ExistingWorkPolicy.KEEP, request)
            .result.get(5, TimeUnit.SECONDS)
        try {
            withTimeout(5_000) { returnedFromExchange.await() }
            assertEquals(WorkInfo.State.RUNNING, manager.getWorkInfoById(request.id).get()?.state)
            withTimeout(5_000) {
                while (manager.getWorkInfosForUniqueWork(AndroidSyncScheduler.RECOVERY_WORK_NAME).get()
                        .none { it.id != request.id && it.state == WorkInfo.State.BLOCKED }
                ) {
                    delay(25)
                }
            }
        } finally {
            releaseWorker.complete(Unit)
        }
    }

    @Test
    fun `stopping the production worker cancels the coordinator exchange`() = runBlocking {
        val entered = CompletableDeferred<SyncTrigger>()
        val cancelled = CompletableDeferred<Unit>()
        val runtime = runtime {
            entered.complete(it)
            try {
                awaitCancellation()
            } finally {
                cancelled.complete(Unit)
            }
        }
        val request = OneTimeWorkRequestBuilder<SyncWorker>().build()
        manager.enqueueUniqueWork(AndroidSyncScheduler.WORK_NAME, ExistingWorkPolicy.KEEP, request)
            .result.get(5, TimeUnit.SECONDS)
        assertEquals(SyncTrigger.PERIODIC, withTimeout(5000) { entered.await() })
        assertEquals(WorkInfo.State.RUNNING, manager.getWorkInfoById(request.id).get()!!.state)
        manager.cancelUniqueWork(AndroidSyncScheduler.WORK_NAME).result.get(5, TimeUnit.SECONDS)
        withTimeout(5000) { cancelled.await() }
        withTimeout(5000) { while (runtime.coordinator.activity.value.running) delay(10) }
        assertFalse(runtime.coordinator.activity.value.running)
        assertEquals(WorkInfo.State.CANCELLED, manager.getWorkInfoById(request.id).get()!!.state)
    }

    private fun runtime(port: SyncRunPort): SyncRuntime {
        val coordinator = SyncCoordinator(port)
        val prefs = SyncPreferences(preferences)
        prefs.scheduleAnchor.set(System.currentTimeMillis())
        return mockk<SyncRuntime> {
            every { this@mockk.coordinator } returns coordinator
            every { this@mockk.preferences } returns prefs
            every { this@mockk.sourceSessionWake } returns MutableStateFlow(0L)
            coEvery { this@mockk.observeLocalSourceChanges() } returns Unit
            coEvery { this@mockk.scheduledRecoveryDelayMillis(any()) } returns null
            coEvery { this@mockk.resumeIfNeeded() } returns false
            coEvery { this@mockk.hasResumableRun() } returns false
        }.also { Injekt.addSingleton(it) }
    }

    private suspend fun assertDeadline(info: WorkInfo, expected: Long) {
        withTimeoutOrNull(5000) {
            while (manager.getWorkInfoById(info.id).get()!!.nextScheduleTimeMillis != expected) delay(20)
        }
        assertEquals(expected, manager.getWorkInfoById(info.id).get()!!.nextScheduleTimeMillis)
    }

    private suspend fun awaitWork(predicate: (WorkInfo) -> Boolean): WorkInfo = withTimeout(5000) {
        var result: WorkInfo? = null
        while (result == null) {
            result = manager.getWorkInfosForUniqueWork(AndroidSyncScheduler.WORK_NAME).get().firstOrNull(predicate)
            if (result == null) delay(20)
        }
        result
    }

    private fun spec(info: WorkInfo): Any {
        val database = manager.javaClass.getMethod("getWorkDatabase").invoke(manager)
        val dao = database.javaClass.methods.single { it.name == "workSpecDao" }.invoke(database)
        return dao.javaClass.methods.single { it.name == "getWorkSpec" && it.parameterCount == 1 }
            .invoke(dao, info.id.toString())!!
    }

    private fun property(value: Any, name: String): Any {
        val accessor = "get${name.replaceFirstChar(Char::uppercaseChar)}"
        return value.javaClass.methods.firstOrNull { it.name == accessor && it.parameterCount == 0 }?.invoke(value)
            ?: value.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(value)
    }
}
