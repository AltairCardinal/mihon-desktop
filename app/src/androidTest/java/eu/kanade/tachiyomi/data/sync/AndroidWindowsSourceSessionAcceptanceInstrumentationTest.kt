package eu.kanade.tachiyomi.data.sync

import android.app.job.JobScheduler
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.Process
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebView
import androidx.test.platform.app.InstrumentationRegistry
import androidx.webkit.ProfileStore
import androidx.work.WorkInfo
import androidx.work.WorkManager
import eu.kanade.domain.extension.interactor.TrustExtension
import eu.kanade.tachiyomi.extension.ExtensionManager
import eu.kanade.tachiyomi.extension.util.ExtensionLoader
import eu.kanade.tachiyomi.network.AndroidCookieImportResult
import eu.kanade.tachiyomi.network.AndroidCookieSessionStatus
import eu.kanade.tachiyomi.network.AndroidCookieWebViewReleases
import eu.kanade.tachiyomi.network.CookieKey
import eu.kanade.tachiyomi.network.CookieScope
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.source.online.HttpSource
import eu.kanade.tachiyomi.ui.webview.WebViewActivity
import eu.kanade.tachiyomi.util.system.WebViewUtil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mihon.data.sync.runtime.SyncPanelAction
import mihon.data.sync.runtime.SyncPanelController
import mihon.data.sync.runtime.SyncRuntime
import mihon.data.sync.runtime.SyncSetupStep
import mihon.data.sync.session.AuthConflictChoice
import mihon.data.sync.session.AuthInboxStatus
import mihon.data.sync.session.AuthScopeDeliveryState
import mihon.data.sync.session.AuthSessionStore
import mihon.data.sync.session.AuthSourceSessionExchangePort
import mihon.domain.sync.SyncMutationContext
import mihon.domain.sync.auth.GitHubAccessToken
import mihon.domain.sync.auth.GitHubAuthEndpoints
import mihon.domain.sync.runtime.SyncRunStatus
import mihon.domain.sync.runtime.SyncTrigger
import mihon.domain.sync.security.SyncSecureStore
import mihon.domain.sync.session.SourceSessionCookieContract
import mihon.domain.sync.session.SourceSessionCookieContracts
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.model.MangaUpdate
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.domain.source.service.SourceManager
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.InjektRegistrar
import uy.kohesive.injekt.api.InjektScope
import uy.kohesive.injekt.api.get
import java.io.File
import java.lang.reflect.Type
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Android peer for the real Windows/Android loopback acceptance harness. */
class AndroidWindowsSourceSessionAcceptanceInstrumentationTest {
    private val args get() = InstrumentationRegistry.getArguments()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val receipts get() = context.getSharedPreferences("b3-source-session", Context.MODE_PRIVATE)
    private val site get() = originFor("b3SitePort")
    private val api get() = originFor("b3GitPort")
    private val network get() = Injekt.get<NetworkHelper>()

    @Before
    fun requireIsolatedHarness() {
        assumeTrue(args.getString("b3SourceSession") == "enabled")
        check(context.packageName == "app.mihon.desktop.fork.dev")
    }

    @Test
    fun joinWhileWarmAndQueueWindowsSession() = runBlocking<Unit> {
        awaitCookieRecovery()
        val source = installLoopbackSource()
        val runtime = runtime()
        try {
            runtime.preferences.startup.set(false)
            openAndReleaseWebView()
            assertEquals(204, request(source, "/local/preferences").first)
            assertEquals(401 to "signed-out|dark", request(source, "/protected"))
            CookieManager.getInstance().flush()
            joinProtectedSpace(runtime)
            val connection = requireNotNull(runtime.connection())
            assertEquals(args.getString("b3Space"), connection.spaceId)
            val manga = Injekt.get<MangaRepository>()
            assertTrue(manga.getMangaByUrlAndSourceId("/b3-windows", SOURCE_ID)?.favorite == true)
            val store = Injekt.get<AuthSessionStore>()
            val pending = store.pendingPersistentInbox(connection.spaceId, connection.generation)
            val entry = pending.single()
            if (entry.status != AuthInboxStatus.NEEDS_RESTART) {
                val authContext = requireNotNull(runtime.activeAuthExchangeContext())
                val record = store.decryptInboxEntry(authContext.material, entry)
                val port = requireNotNull(runtime.authSourceSessionPort)
                val candidate = port.candidates(connection.spaceId, connection.generation).single()
                val keys = record.materials.map { CookieKey(it.name, it.domain, it.path) }.toSet()
                val metadata = record.materials.map {
                    listOf(
                        it.kind,
                        it.hostOnly,
                        it.secure,
                        it.httpOnly,
                        it.sameSite,
                        it.expiresAtMillis?.minus(System.currentTimeMillis()),
                        it.expiresAtMillis?.rem(1_000L),
                    )
                }
                val diagnosis = "delivery=${port.scopeStates.value[SOURCE_ID]?.deliveryState}, " +
                    "matchingKeys=${keys == candidate.cookieContract?.cookieKeys}, " +
                    "supports=${candidate.adapterSupported}, storage=${WebViewUtil.storageAccessible}, " +
                    "providerStatus=${network.sessions.status}, material=$metadata"
                assertEquals(diagnosis, AuthInboxStatus.NEEDS_RESTART, entry.status)
            }
            assertEquals(401 to "signed-out|dark", request(source, "/protected"))
            assertTrue(receipts.edit().putInt("warmPID", Process.myPid()).commit())
        } finally {
            runtime.stopPanel()
        }
    }

    @Test
    fun prepareSignedLoopbackProfileForWarmAndroid() = runBlocking<Unit> {
        assumeTrue(args.getString("b3HotAndroid") == "true")
        awaitCookieRecovery()
        installLoopbackSource()
        assertEquals(
            AndroidCookieImportResult.NeedsRestart,
            network.sessions.prepareHotProfile(CookieScope("b3-signed-loopback", setOf("127.0.0.1"))),
        )
        assertTrue(receipts.edit().putInt("prepareHotPID", Process.myPid()).commit())
    }

    @Test
    fun joinAfterRealBrowserAndHttpAndApplyWindowsSessionWithoutRestart() = runBlocking<Unit> {
        assumeTrue(args.getString("b3HotAndroid") == "true")
        awaitCookieRecovery()
        val prepared = receipts.getInt("prepareHotPID", -1)
        assertTrue(prepared > 0)
        assertNotEquals(prepared, Process.myPid())
        val pid = Process.myPid()
        val source = awaitInstalledSource()
        val runtime = runtime()
        try {
            runtime.preferences.startup.set(false)
            assertEquals(204, request(source, "/local/preferences").first)
            openAndReleaseSourceBrowser("$site/local/check")
            assertEquals(401 to "signed-out|dark", request(source, "/protected"))
            joinProtectedSpace(runtime)
            val connection = requireNotNull(runtime.connection())
            assertEquals(args.getString("b3Space"), connection.spaceId)
            val port = requireNotNull(runtime.authSourceSessionPort)
            assertEquals(AuthScopeDeliveryState.APPLIED, port.scopeStates.value[SOURCE_ID]?.deliveryState)
            assertEquals(200 to "alice|dark", request(source, "/protected"))
            assertEquals(200 to "session-alice,unmanaged", request(source, "/local/check"))
            assertEquals(pid, Process.myPid())
            val manga = Injekt.get<MangaRepository>()
            assertTrue(manga.getMangaByUrlAndSourceId("/b3-windows", SOURCE_ID)?.favorite == true)
            val repeated = runtime.coordinator.synchronize(SyncTrigger.MANUAL)
            assertEquals(repeated.toString(), SyncRunStatus.SUCCESS, repeated.status)
            assertEquals(200 to "alice|dark", request(source, "/protected"))
            if (args.getString("b3DirtyAndroid") == "true") publishAndroidEditThroughWorker(runtime, source)
        } finally {
            runtime.stopPanel()
        }
    }

    private suspend fun publishAndroidEditThroughWorker(runtime: SyncRuntime, source: HttpSource) {
        val previous = Injekt
        val sources = previous.get<SourceManager>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val naturalNetwork = args.getString("b3NaturalNetwork") == "true"
        val connectivity = if (naturalNetwork) {
            checkNotNull(context.getSystemService(ConnectivityManager::class.java))
        } else {
            null
        }
        // Other platform lookups keep the production application graph. The real Worker uses this peer's local Git.
        Injekt = InjektScope(object : InjektRegistrar by previous.registrar {
            @Suppress("UNCHECKED_CAST")
            override fun <R : Any> getInstance(forType: Type): R = if (forType == SyncRuntime::class.java) {
                runtime as R
            } else {
                previous.getInstance(forType)
            }
        })
        try {
            assertTrue(Injekt.get<SyncRuntime>() === runtime)
            val scheduler = AndroidSyncScheduler(context, runtime) { sources.isInitialized }
            val manager = WorkManager.getInstance(context)
            scheduler.start(scope)
            delay(1_000)
            val before = runtime.coordinator.activity.value.completion
            val priorWake = runtime.sourceSessionWake.value
            val browserReturn = args.getString("b3DirtyBrowser") == "true"
            val staleBrowser = args.getString("b3StaleBrowser") == "true"
            if (connectivity != null) {
                check(!browserReturn)
                Log.i("MihonH2Network", "Awaiting validated Wi-Fi")
                withTimeout(40_000) { while (!connectivity.hasValidatedWifi()) delay(100) }
                Log.i("MihonH2Network", "Awaiting Wi-Fi disconnect")
                val offline = withTimeoutOrNull(15_000) {
                    while (connectivity.activeNetwork != null) delay(100)
                    true
                }
                check(offline == true) {
                    "Default network did not disconnect: ${connectivity.activeNetwork}"
                }
                Log.i("MihonH2Network", "No default network")
            }
            if (browserReturn) {
                openAndReleaseSourceBrowser("$site/browser/login/bob") {
                    if (staleBrowser) {
                        runtime.preferences.sourceSessions.setGlobal(false)
                        runtime.preferences.sourceSessions.setGlobal(true)
                    }
                }
            } else {
                assertEquals(204, request(source, "/login/bob").first)
            }
            assertEquals(200 to "bob|dark", request(source, "/protected"))
            if (staleBrowser) {
                delay(1_500)
                assertEquals(
                    "An older page must not get a new authorization",
                    priorWake,
                    runtime.sourceSessionWake.value,
                )
                return
            }
            assertTrue(
                "The local session edit did not reach SyncRuntime",
                withTimeoutOrNull(5_000) { runtime.sourceSessionWake.first { it > priorWake } } != null,
            )
            val naturalWork = if (connectivity != null) {
                val queued = pendingRecovery(manager)
                delay(1_500)
                val stillQueued = pendingRecovery(manager)
                assertEquals(queued.id, stillQueued.id)
                assertEquals(WorkInfo.State.ENQUEUED, stillQueued.state)
                assertEquals(0, stillQueued.runAttemptCount)
                assertEquals(before, runtime.coordinator.activity.value.completion)
                assertEquals(null, connectivity.activeNetwork)
                Log.i("MihonH2Network", "Recovery ${queued.id} still queued with zero attempts")
                withTimeout(30_000) { while (!connectivity.hasValidatedWifi()) delay(100) }
                Log.i("MihonH2Network", "Wi-Fi validated after reconnect")
                queued.id
            } else {
                null
            }
            if (browserReturn) {
                val queued = pendingRecovery(manager)
                assertEquals(WorkInfo.State.ENQUEUED, queued.state)
                assertEquals(0, queued.runAttemptCount)
                assertEquals(before, runtime.coordinator.activity.value.completion)
                scheduler.resumeIfNeeded(scope).join()
            } else if (naturalWork == null) {
                runEnqueuedRecoveryJob(manager)
            }
            val outcome = withTimeoutOrNull(if (naturalNetwork) 35_000 else 15_000) {
                runtime.coordinator.activity.first {
                    it.completion > before && it.completedTrigger == SyncTrigger.RECOVERY
                }
            }
            if (outcome == null) {
                val states = manager.getWorkInfosForUniqueWorkFlow(AndroidSyncScheduler.RECOVERY_WORK_NAME)
                    .first().map { it.state to it.runAttemptCount }
                error("Recovery worker did not complete: states=$states due=${runtime.scheduledRecoveryDelayMillis()}")
            }
            assertEquals(SyncRunStatus.SUCCESS, outcome.result?.status)
            if (naturalWork != null) {
                val completed = withTimeout(10_000) {
                    manager.getWorkInfoByIdFlow(naturalWork).first { it?.state?.isFinished == true }
                }
                assertEquals(WorkInfo.State.SUCCEEDED, completed?.state)
                Log.i("MihonH2Network", "Recovery $naturalWork completed")
            }
            assertEquals(
                AuthScopeDeliveryState.READY,
                runtime.authSourceSessionPort?.scopeStates?.value?.get(SOURCE_ID)?.deliveryState,
            )
        } finally {
            scope.cancel()
            WorkManager.getInstance(context).cancelUniqueWork(AndroidSyncScheduler.RECOVERY_WORK_NAME)
            Injekt = previous
        }
    }

    private fun ConnectivityManager.hasValidatedWifi(): Boolean {
        val capabilities = getNetworkCapabilities(activeNetwork) ?: return false
        return capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    private suspend fun pendingRecovery(manager: WorkManager): WorkInfo = withTimeout(8_000) {
        manager.getWorkInfosForUniqueWorkFlow(AndroidSyncScheduler.RECOVERY_WORK_NAME)
            .first { entries -> entries.any { !it.state.isFinished } }.single { !it.state.isFinished }
    }

    private suspend fun runEnqueuedRecoveryJob(manager: WorkManager) {
        val work = pendingRecovery(manager)
        if (work.state == WorkInfo.State.RUNNING) return
        assertEquals(WorkInfo.State.ENQUEUED, work.state)
        val namespace = "androidx.work.systemjobscheduler"
        val scheduler = context.getSystemService(JobScheduler::class.java).let {
            if (Build.VERSION.SDK_INT >= 34) it.forNamespace(namespace) else it
        }
        val job = withTimeoutOrNull(8_000) {
            var pending = scheduler.allPendingJobs
            while (true) {
                pending.firstOrNull {
                    it.service.className == "androidx.work.impl.background.systemjob.SystemJobService" &&
                        it.extras?.getString("EXTRA_WORK_SPEC_ID") == work.id.toString()
                }?.let { return@withTimeoutOrNull it.id }
                delay(100)
                pending = scheduler.allPendingJobs
            }
            error("No system work specification")
        } ?: error("The enqueued recovery has no matching system job")
        val namespaceArgument = if (Build.VERSION.SDK_INT >= 34) "-n $namespace" else ""
        val output = testShell("cmd jobscheduler run -f $namespaceArgument ${context.packageName} $job")
        assertTrue(output, output.contains("Running job"))
    }

    private fun testShell(command: String): String {
        val shell = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)
        return ParcelFileDescriptor.AutoCloseInputStream(shell).bufferedReader().use { it.readText() }
    }

    @Test
    fun choosingWindowsConflictReplacesBobWithoutRestart() = runBlocking<Unit> {
        assumeTrue(args.getString("b3HotAndroid") == "true")
        awaitCookieRecovery()
        val prepared = receipts.getInt("prepareHotPID", -1)
        assertTrue(prepared > 0)
        assertNotEquals(prepared, Process.myPid())
        val pid = Process.myPid()
        val source = awaitInstalledSource()
        val runtime = runtime()
        try {
            runtime.preferences.startup.set(false)
            assertEquals(204, request(source, "/local/preferences").first)
            assertEquals(204, request(source, "/login/bob").first)
            openAndReleaseSourceBrowser("$site/local/check")
            assertEquals(200 to "bob|dark", request(source, "/protected"))
            joinProtectedSpace(runtime)
            val port = requireNotNull(runtime.authSourceSessionPort)
            val conflict = requireNotNull(port.scopeStates.value[SOURCE_ID])
            assertEquals(AuthScopeDeliveryState.CONFLICT, conflict.deliveryState)
            assertEquals(200 to "bob|dark", request(source, "/protected"))
            runtime.panel.dispatch(
                SyncPanelAction.ResolveSourceSessionConflict(
                    SOURCE_ID,
                    AuthConflictChoice.UseRemote(conflict.conflictOptions.single().recordId),
                ),
            )
            val selected = withTimeout(12_000) {
                port.scopeStates.first {
                    it[SOURCE_ID]?.deliveryState?.let { state -> state != AuthScopeDeliveryState.CONFLICT } == true
                }.getValue(SOURCE_ID)
            }
            assertEquals(AuthScopeDeliveryState.APPLIED, selected.deliveryState)
            assertEquals(200 to "alice|dark", request(source, "/protected"))
            assertEquals(200 to "session-alice,unmanaged", request(source, "/local/check"))
            assertEquals(pid, Process.myPid())
        } finally {
            runtime.stopPanel()
        }
    }

    @Test
    fun applyWindowsRevocationAfterRealBrowserAndHttpWithoutRestart() = runBlocking<Unit> {
        assumeTrue(args.getString("b3HotAndroid") == "true")
        awaitCookieRecovery()
        val prepared = receipts.getInt("prepareHotPID", -1)
        assertTrue(prepared > 0)
        assertNotEquals(prepared, Process.myPid())
        val pid = Process.myPid()
        val source = awaitInstalledSource()
        val runtime = runtime()
        try {
            runtime.preferences.startup.set(false)
            joinProtectedSpace(runtime)
            val port = requireNotNull(runtime.authSourceSessionPort)
            assertEquals(AuthScopeDeliveryState.APPLIED, port.scopeStates.value[SOURCE_ID]?.deliveryState)
            assertEquals(204, request(source, "/local/preferences").first)
            openAndReleaseSourceBrowser("$site/local/check")
            assertEquals(200 to "alice|dark", request(source, "/protected"))
            assertEquals(204, request(source, "/hot/revoke-ready").first)
            withTimeout(20_000) {
                while (request(source, "/hot/revoke-published").first != 204) delay(100)
            }
            val sync = runtime.coordinator.synchronize(SyncTrigger.MANUAL)
            assertEquals(sync.toString(), SyncRunStatus.SUCCESS, sync.status)
            assertEquals(AuthScopeDeliveryState.REVOKED, port.scopeStates.value[SOURCE_ID]?.deliveryState)
            assertEquals(401 to "signed-out|dark", request(source, "/protected"))
            assertEquals(200 to "unmanaged", request(source, "/local/check"))
            assertEquals(pid, Process.myPid())
            withTimeout(8_000) {
                while (CookieManager.getInstance().getCookie("$site/").orEmpty().contains("sid=session-alice")) {
                    delay(25)
                }
            }
            val repeated = runtime.coordinator.synchronize(SyncTrigger.MANUAL)
            assertEquals(repeated.toString(), SyncRunStatus.SUCCESS, repeated.status)
            assertEquals(401 to "signed-out|dark", request(source, "/protected"))
            assertTrue(receipts.edit().putInt("hotRevokePID", pid).commit())
        } finally {
            runtime.stopPanel()
        }
    }

    @Test
    fun warmWindowsRevocationSurvivesANewAndroidProcess() = runBlocking<Unit> {
        assumeTrue(args.getString("b3HotAndroid") == "true")
        awaitCookieRecovery()
        val before = receipts.getInt("hotRevokePID", -1)
        assertTrue(before > 0)
        assertNotEquals(before, Process.myPid())
        val source = awaitInstalledSource()
        assertEquals(401 to "signed-out|dark", request(source, "/protected"))
        assertEquals(200 to "unmanaged", request(source, "/local/check"))
        assertTrue(!CookieManager.getInstance().getCookie("$site/").orEmpty().contains("sid=session-alice"))
    }

    @Test
    fun joinWhileWarmAndReserveForOfflineRecovery() = runBlocking<Unit> {
        assumeTrue(args.getString("b3HotAndroid") == "true")
        awaitCookieRecovery()
        val source = installLoopbackSource()
        val runtime = runtime()
        try {
            runtime.preferences.startup.set(false)
            assertEquals(204, request(source, "/local/preferences").first)
            openAndReleaseSourceBrowser("$site/local/check")
            joinProtectedSpace(runtime)
            val port = requireNotNull(runtime.authSourceSessionPort)
            assertEquals(AuthScopeDeliveryState.NEEDS_RESTART, port.scopeStates.value[SOURCE_ID]?.deliveryState)
            val connection = requireNotNull(runtime.connection())
            val inbox = Injekt.get<AuthSessionStore>().pendingPersistentInbox(connection.spaceId, connection.generation)
            assertEquals(AuthInboxStatus.NEEDS_RESTART, inbox.single().status)
            assertTrue(Injekt.get<SyncSecureStore>().read("source-session.android.activation.v2") != null)
            assertEquals(401 to "signed-out|dark", request(source, "/protected"))
            assertTrue(receipts.edit().putInt("recoverWarmFromPID", Process.myPid()).commit())
        } finally {
            runtime.stopPanel()
        }
    }

    @Test
    fun recoverPersistedWindowsSessionOfflineAfterRealBrowserAndHttp() = runBlocking<Unit> {
        assumeTrue(args.getString("b3HotAndroid") == "true")
        awaitCookieRecovery()
        val queuedFrom = receipts.getInt("recoverWarmFromPID", -1)
        assertTrue(queuedFrom > 0)
        assertNotEquals(queuedFrom, Process.myPid())
        val pid = Process.myPid()
        val source = awaitInstalledSource()
        val runtime = runtime()
        try {
            assertEquals(401 to "signed-out|dark", request(source, "/protected"))
            openAndReleaseSourceBrowser("$site/local/check")
            runtime.recoverPersistedSourceSessions()
            val port = requireNotNull(runtime.authSourceSessionPort)
            assertEquals(AuthScopeDeliveryState.APPLIED, port.scopeStates.value[SOURCE_ID]?.deliveryState)
            assertEquals(200 to "alice|dark", request(source, "/protected"))
            assertEquals(200 to "session-alice,unmanaged", request(source, "/local/check"))
            assertEquals(pid, Process.myPid())
        } finally {
            runtime.stopPanel()
        }
    }

    @Test
    fun optingOutBeforeNativeWritesKeepsThePreparedProfileEmpty() = runBlocking<Unit> {
        assumeTrue(args.getString("b3HotAndroid") == "true")
        awaitCookieRecovery()
        val prepared = receipts.getInt("prepareHotPID", -1)
        assertTrue(prepared > 0)
        assertNotEquals(prepared, Process.myPid())
        val source = awaitInstalledSource()
        val runtime = runtime()
        val store = Injekt.get<SyncSecureStore>()
        suspend fun activationState() = Json.parseToJsonElement(
            requireNotNull(store.read("source-session.android.activation.v2")),
        ).jsonObject
        try {
            runtime.preferences.startup.set(false)
            assertEquals(204, request(source, "/local/preferences").first)
            openAndReleaseSourceBrowser("$site/local/check")
            assertEquals(401 to "signed-out|dark", request(source, "/protected"))
            val mainBlocked = CountDownLatch(1)
            val resumeNativeWrites = CountDownLatch(1)
            Handler(Looper.getMainLooper()).post {
                mainBlocked.countDown()
                resumeNativeWrites.await(25, TimeUnit.SECONDS)
            }
            val join = async(Dispatchers.IO) { joinProtectedSpace(runtime) }
            val name = try {
                assertTrue(withContext(Dispatchers.IO) { mainBlocked.await(5, TimeUnit.SECONDS) })
                val staged = withTimeout(10_000) {
                    var entry = activationState()["reservedProfiles"]?.jsonArray?.singleOrNull()?.jsonObject
                    while (entry?.get("writeStarted")?.jsonPrimitive?.booleanOrNull != true) {
                        delay(25)
                        entry = activationState()["reservedProfiles"]?.jsonArray?.singleOrNull()?.jsonObject
                    }
                    entry
                }
                runtime.preferences.sourceSessions.setGlobal(false)
                assertTrue(!runtime.preferences.sourceSessions.global().requested)
                requireNotNull(staged?.get("profile")?.jsonObject?.get("name")).jsonPrimitive.content
            } finally {
                resumeNativeWrites.countDown()
            }
            join.await()
            val port = requireNotNull(runtime.authSourceSessionPort)
            assertNotEquals(AuthScopeDeliveryState.APPLIED, port.scopeStates.value[SOURCE_ID]?.deliveryState)
            assertTrue(requireNotNull(activationState()["activeRoutes"]).jsonObject.isEmpty())
            withContext(Dispatchers.Main.immediate) {
                val profiles = ProfileStore.getInstance()
                assertTrue(name in profiles.allProfileNames)
                val manager = requireNotNull(profiles.getProfile(name)).cookieManager
                assertTrue(
                    "The stale task wrote into the native standby after opt-out",
                    manager.getCookie("$site/").isNullOrEmpty(),
                )
                assertTrue(manager.getCookie("$site/local/check").isNullOrEmpty())
            }
            assertEquals(401 to "signed-out|dark", request(source, "/protected"))
            assertEquals(200 to "unmanaged", request(source, "/local/check"))
        } finally {
            runtime.stopPanel()
        }
    }

    @Test
    fun recoverOnColdAndroidAndLoginBobWhileDisabled() = runBlocking<Unit> {
        awaitCookieRecovery()
        val source = awaitInstalledSource()
        assertNotEquals(receipts.getInt("warmPID", -1), Process.myPid())
        val runtime = runtime()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            AndroidSyncScheduler(context, runtime).resumeIfNeeded(scope).join()
            assertEquals(200 to "alice|dark", request(source, "/protected"))
            assertEquals(200 to "session-alice,unmanaged", request(source, "/local/check"))
            val unchanged = runtime.coordinator.synchronize(SyncTrigger.MANUAL)
            assertEquals(unchanged.toString(), SyncRunStatus.SUCCESS, unchanged.status)
            assertEquals(200 to "alice|dark", request(source, "/protected"))
            runtime.preferences.sourceSessions.setGlobal(false)
            assertEquals(204, request(source, "/login/bob").first)
            assertEquals(200 to "bob|dark", request(source, "/protected"))
            val manga = Injekt.get<MangaRepository>()
            val book = manga.insertNetworkManga(
                listOf(Manga.create().copy(source = SOURCE_ID, url = "/b3-android", title = "Android book")),
            ).single()
            manga.update(MangaUpdate(book.id, favorite = true, syncContext = SyncMutationContext.User))
            val sync = runtime.coordinator.synchronize(SyncTrigger.MANUAL)
            assertEquals(sync.toString(), SyncRunStatus.SUCCESS, sync.status)
            CookieManager.getInstance().flush()
        } finally {
            scope.cancel()
            runtime.stopPanel()
        }
    }

    @Test
    fun enableAndPublishBob() = runBlocking<Unit> {
        awaitCookieRecovery()
        val source = awaitInstalledSource()
        val runtime = runtime()
        try {
            assertEquals(200 to "bob|dark", request(source, "/protected"))
            runtime.preferences.sourceSessions.setGlobal(true)
            val sync = runtime.coordinator.synchronize(SyncTrigger.MANUAL)
            assertEquals(sync.toString(), SyncRunStatus.SUCCESS, sync.status)
        } finally {
            runtime.stopPanel()
        }
    }

    @Test
    fun queueWindowsRevokeWhileWarm() = runBlocking<Unit> {
        awaitCookieRecovery()
        val source = awaitInstalledSource()
        val runtime = runtime()
        try {
            openAndReleaseWebView()
            assertEquals(200 to "bob|dark", request(source, "/protected"))
            val sync = runtime.coordinator.synchronize(SyncTrigger.MANUAL)
            assertEquals(sync.toString(), SyncRunStatus.SUCCESS, sync.status)
            val connection = requireNotNull(runtime.connection())
            val pending = Injekt.get<AuthSessionStore>()
                .pendingPersistentInbox(connection.spaceId, connection.generation)
            assertEquals(AuthInboxStatus.NEEDS_RESTART, pending.single().status)
            assertTrue(receipts.edit().putInt("warmPID", Process.myPid()).commit())
        } finally {
            runtime.stopPanel()
        }
    }

    @Test
    fun recoverWindowsRevokeOnColdAndroid() = runBlocking<Unit> {
        awaitCookieRecovery()
        val source = awaitInstalledSource()
        assertNotEquals(receipts.getInt("warmPID", -1), Process.myPid())
        val runtime = runtime()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            AndroidSyncScheduler(context, runtime).resumeIfNeeded(scope).join()
            assertEquals(401 to "signed-out|dark", request(source, "/protected"))
            assertEquals(200 to "unmanaged", request(source, "/local/check"))
        } finally {
            scope.cancel()
            runtime.stopPanel()
        }
    }

    private fun runtime(): SyncRuntime {
        val sources = Injekt.get<SourceManager>()
        val extensionManager = Injekt.get<ExtensionManager>()
        val contract = SourceSessionCookieContract(
            "b3-loopback-sid",
            1,
            PACKAGE,
            SIGNER,
            setOf(SOURCE_ID),
            ORIGIN,
            setOf(CookieKey("sid", "127.0.0.1", "/")),
        )
        val preserveKeys = if (args.getString("b3HotAndroid") == "true") {
            mapOf(contract to setOf(CookieKey("theme", "127.0.0.1", "/"), CookieKey("sid", "127.0.0.1", "/local")))
        } else {
            emptyMap()
        }
        val port = AuthSourceSessionExchangePort(
            Injekt.get(),
            AndroidSourceSessionPlatformAdapter(
                cookieJar = network.cookieJar,
                sourceProvider = sources::getOnlineSources,
                trustResolver = extensionManager::sourceSessionTrust,
                registrationRevision = extensionManager::sourceSessionCatalogRevision,
                contracts = SourceSessionCookieContracts(listOf(contract)),
                hotProfilePreserveKeys = preserveKeys,
            ),
        )
        return SyncRuntime(
            handler = Injekt.get(),
            bootstrap = Injekt.get(),
            creatorIndexWriter = Injekt.get(),
            creatorRepository = Injekt.get(),
            sourceAvailable = { sources.get(it) != null },
            secureStore = Injekt.get(),
            preferenceStore = Injekt.get(),
            productionClient = network.client,
            endpoints = GitHubAuthEndpoints("$api/device", "$api/token", api),
            sourceSessionExchange = port,
        )
    }

    private suspend fun joinProtectedSpace(runtime: SyncRuntime) {
        runtime.credentials.replace(
            runtime.credentials.read()?.revision,
            GitHubAccessToken("synthetic-token", null, "bearer", emptySet(), null, null),
        )
        val panel = runtime.panel as SyncPanelController
        panel.dispatch(SyncPanelAction.Open)
        panel.dispatch(SyncPanelAction.BeginSetup)
        withTimeout(15_000) { panel.state.first { it.setupStep == SyncSetupStep.UNLOCK && !it.setupBusy } }
        panel.dispatch(SyncPanelAction.SubmitPassword(SPACE_PASSWORD))
        withTimeout(20_000) { panel.state.first { it.setupStep == SyncSetupStep.COMPLETE } }
    }

    private suspend fun awaitInstalledSource(): HttpSource = withTimeout(15_000) {
        val manager = Injekt.get<ExtensionManager>()
        val sources = Injekt.get<SourceManager>()
        var source: HttpSource? = null
        while (source == null) {
            val lookup = sources.get(SOURCE_ID) as? HttpSource
            if (lookup != null) {
                val identity = manager.sourceSessionTrust(lookup)
                if (identity.trusted && identity.identity.signerSha256 == SIGNER) source = lookup
            }
            if (source == null) delay(25)
        }
        requireNotNull(source)
    }

    private suspend fun installLoopbackSource(): HttpSource {
        val file = File(requireNotNull(context.externalCacheDir), "fixtures.sourcesession.apk")
        assertTrue("Signed loopback APK has not been staged", file.isFile)
        val sources = Injekt.get<SourceManager>()
        val extensions = Injekt.get<ExtensionManager>()
        withTimeout(15_000) {
            extensions.isInitialized.first { it }
            sources.isInitialized.first { it }
        }
        Injekt.get<TrustExtension>().trust(PACKAGE, 1, SIGNER)
        assertTrue(ExtensionLoader.installPrivateExtensionFile(context, file))
        return awaitInstalledSource()
    }

    private suspend fun openAndReleaseSourceBrowser(url: String, onLoaded: suspend () -> Unit = {}) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val activity = instrumentation.startActivitySync(
            WebViewActivity.newIntent(context, url, SOURCE_ID).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        fun containsLoadedWebView(view: View): Boolean = when (view) {
            is WebView -> view.url == url && view.progress == 100
            is ViewGroup -> (0 until view.childCount).any { containsLoadedWebView(view.getChildAt(it)) }
            else -> false
        }
        try {
            withTimeout(8_000) {
                while (!withContext(Dispatchers.Main.immediate) {
                        containsLoadedWebView(activity.window.decorView)
                    }
                ) {
                    delay(25)
                }
            }
            onLoaded()
        } finally {
            instrumentation.runOnMainSync { activity.finish() }
            instrumentation.waitForIdleSync()
        }
        withTimeout(8_000) {
            while (!withContext(Dispatchers.Main.immediate) { activity.isDestroyed }) delay(25)
            while (AndroidCookieWebViewReleases.hasPending) delay(25)
        }
    }

    private suspend fun awaitCookieRecovery() = withTimeout(10_000) {
        while (network.sessions.status != AndroidCookieSessionStatus.Ready) delay(25)
    }

    private fun openAndReleaseWebView() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            assertTrue("Production WebView gate must be ready", network.sessions.allowWebView())
            val view = WebView(context)
            try {
                view.loadUrl("about:blank")
            } finally {
                view.destroy()
            }
        }
    }

    private suspend fun request(source: HttpSource, path: String): Pair<Int, String> = withContext(Dispatchers.IO) {
        source.client.newCall(Request.Builder().url(site + path).build()).execute().use {
            it.code to it.body.string()
        }
    }

    private fun originFor(key: String): String {
        val port = requireNotNull(args.getString(key)?.toIntOrNull())
        require(port in 1024..65535)
        return "http://127.0.0.1:$port"
    }

    private companion object {
        const val SOURCE_ID = 7771L
        const val PACKAGE = "fixtures.sourcesession"
        const val ORIGIN = "http://127.0.0.1:80"
        const val SIGNER = "e2f03132f725eb282359e6c157a7663e1f79f99095bc9b1dcda7867c19b7fe48"
        const val SPACE_PASSWORD = "b3-fixture-only-password"
    }
}
