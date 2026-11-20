package mihon.desktop.sync

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.window.launchApplication
import com.sun.jna.Platform
import eu.kanade.tachiyomi.core.security.SecurityPreferences
import eu.kanade.tachiyomi.network.CookieKey
import eu.kanade.tachiyomi.source.online.HttpSource
import fixtures.sourcesession.signedCookieFixture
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
import mihon.data.sync.crypto.SyncAeadEngineFactory
import mihon.data.sync.crypto.SyncSpaceCrypto
import mihon.data.sync.runtime.SyncPanelAction
import mihon.data.sync.runtime.SyncPanelController
import mihon.data.sync.runtime.SyncRuntime
import mihon.data.sync.runtime.SyncSetupStep
import mihon.data.sync.session.AuthConflictChoice
import mihon.data.sync.session.AuthScopeDeliveryState
import mihon.data.sync.session.AuthSourceSessionExchangePort
import mihon.data.sync.transport.GitHubSyncTransport
import mihon.desktop.DesktopUiDependencies
import mihon.desktop.LocalDesktopUiDependencies
import mihon.desktop.di.initDesktopDIForTest
import mihon.desktop.extension.DesktopExtensionManager
import mihon.desktop.extension.IsolatedDesktopPreferenceStore
import mihon.desktop.network.SourceBrowserNetworkContext
import mihon.desktop.network.SourceBrowserOpenException
import mihon.desktop.network.SourceBrowserRoute
import mihon.desktop.platform.CredentialBackend
import mihon.desktop.platform.DesktopNetworkHelper
import mihon.desktop.platform.browser.DesktopSourceBrowserController
import mihon.desktop.security.DesktopAppLock
import mihon.desktop.settings.DesktopAppPreferences
import mihon.desktop.ui.browser.DesktopSourceBrowserRuntimeHost
import mihon.domain.extension.model.ExtensionArtifact
import mihon.domain.extension.model.ExtensionSourceDescriptor
import mihon.domain.extension.model.RepositoryIdentity
import mihon.domain.extension.service.ExtensionInstallState
import mihon.domain.sync.SyncMutationContext
import mihon.domain.sync.auth.GitHubAccessToken
import mihon.domain.sync.auth.GitHubAuthEndpoints
import mihon.domain.sync.runtime.SyncPreferences
import mihon.domain.sync.runtime.SyncRunStatus
import mihon.domain.sync.runtime.SyncTrigger
import mihon.domain.sync.security.SyncSecureStore
import mihon.domain.sync.session.AuthSessionCryptoCodec
import mihon.domain.sync.session.SourceSessionCookieContract
import mihon.domain.sync.session.SourceSessionCookieContracts
import mihon.domain.sync.transport.SyncInitializationResult
import mockwebserver3.MockResponse
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.Isolated
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.model.MangaUpdate
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.domain.source.service.SourceManager
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Opt-in Desktop peer. The isolated Android runner drives the other peer against these same servers. */
@Isolated
class DesktopAndroidSourceSessionAcceptanceTest {
    @TempDir
    lateinit var tempDir: File

    @Test
    fun `exchange a protected session through cold Android and the Windows conflict action`() = runExchange(false)

    @Test
    @Tag("native-window")
    fun `Windows browser return publishes a protected session through the scheduler`() {
        assumeTrue(Platform.isWindows())
        runExchange(true)
    }

    @Test
    @Tag("native-window")
    fun `Mac browser return publishes a protected session through the scheduler`() {
        assumeTrue(Platform.isMac())
        runExchange(true)
    }

    private fun runExchange(nativeBrowser: Boolean) = runBlocking<Unit> {
        val exchange = System.getProperty("mihon.b3.exchangeDir")?.let(::File)
        assumeTrue(exchange?.isDirectory == true, "Requires the isolated B3 two-peer runner")
        val exchangeDir = requireNotNull(exchange)
        val dirtyPublish = nativeBrowser || System.getenv("MIHON_H2_DIRTY_PUBLISH") == "true"
        val dirtySnapshotFailure = System.getenv("MIHON_H2_DIRTY_SNAPSHOT_FAILURE") == "true"
        val staleWindowsBrowser = nativeBrowser && Platform.isWindows() &&
            System.getenv("MIHON_H2_STALE_WINDOWS_BROWSER") == "true"
        val (jar, signer) = signedCookieFixture(tempDir)
        val contract = SourceSessionCookieContract(
            "b3-loopback-sid",
            1,
            PACKAGE,
            signer,
            setOf(SOURCE_ID),
            ORIGIN,
            setOf(CookieKey("sid", "127.0.0.1", "/")),
        )

        SourceSessionCrossDeviceFixture(jar).use { fixture ->
            IsolatedDesktopPreferenceStore.create().use { preferences ->
                SyncPreferences(preferences.store).startup.set(false)
                val credentials = ConcurrentHashMap<String, CharArray>()
                val backend = object : CredentialBackend {
                    override fun save(account: String, secret: CharArray) {
                        credentials[account] = secret.copyOf()
                    }

                    override fun load(account: String): CharArray? = credentials[account]?.copyOf()

                    override fun delete(account: String) {
                        credentials.remove(account)?.fill(' ')
                    }
                }
                initDesktopDIForTest(
                    appDir = File(tempDir, "profile"),
                    preferenceStore = preferences.store,
                    credentialBackendFactory = { backend },
                    builtInSources = emptyList(),
                    sourceSessionCookieContracts = SourceSessionCookieContracts(listOf(contract)),
                ).use {
                    val site = "http://127.0.0.1:${fixture.site.port}"
                    val api = "http://127.0.0.1:${fixture.git.server.port}"
                    val manager = Injekt.get<DesktopExtensionManager>()
                    val result = manager.installExtension(
                        ExtensionArtifact(
                            name = "Declared Cookie fixture", packageName = PACKAGE, versionName = "1.6.0",
                            versionCode = 1, language = "en", isNsfw = false,
                            sources = listOf(
                                ExtensionSourceDescriptor(SOURCE_ID, "en", "Declared Cookie fixture", ORIGIN),
                            ),
                            repository = RepositoryIdentity(site, "Local fixture", signer),
                            downloadUrl = "$site/source-fixture.jar", iconUrl = "", declaredSha256 = null,
                        ),
                    )
                    assertTrue(result is ExtensionInstallState.Installed, result.toString())
                    val source = manager.getSource(SOURCE_ID) as HttpSource
                    assertTrue(manager.sourceSessionTrust(source).trusted)
                    val client = Injekt.get<DesktopNetworkHelper>().client
                    val material = SyncSpaceCrypto.create(SPACE_ID, 1, SPACE_PASSWORD)
                    val bootstrap = GitHubSyncTransport(client, { "synthetic-token" }, api, spaceMaterial = material)
                        .initialize(fixture.repository, SPACE_ID, 1)
                    check(bootstrap is SyncInitializationResult.Initialized) { "Fixture bootstrap failed: $bootstrap" }
                    val runtime = SyncRuntime(
                        handler = Injekt.get(),
                        bootstrap = Injekt.get(),
                        creatorIndexWriter = Injekt.get(),
                        creatorRepository = Injekt.get(),
                        sourceAvailable = { Injekt.get<SourceManager>().get(it) != null },
                        secureStore = Injekt.get<SyncSecureStore>(),
                        preferenceStore = preferences.store,
                        productionClient = client,
                        endpoints = GitHubAuthEndpoints("$api/device", "$api/token", api),
                        sourceSessionExchange = Injekt.get<AuthSourceSessionExchangePort>(),
                    )
                    val scheduler = DesktopSyncScheduler(
                        runtime.coordinator,
                        runtime.preferences,
                        resumeIfNeeded = runtime::resumeIfNeeded,
                        scheduledRecoveryDelayMillis = runtime::scheduledRecoveryDelayMillis,
                        observeLocalSourceChanges = runtime::observeLocalSourceChanges,
                        sourceSessionWake = runtime.sourceSessionWake,
                    )
                    try {
                        openProtectedSpace(runtime, fixture)
                        val connection = requireNotNull(runtime.connection())
                        val port = requireNotNull(runtime.authSourceSessionPort)
                        withTimeout(5_000) {
                            while (port.candidates(connection.spaceId, connection.generation)
                                    .none { it.scope.source.sourceId == SOURCE_ID && it.adapterSupported }
                            ) {
                                delay(25)
                            }
                        }
                        val manga = Injekt.get<MangaRepository>()
                        val initial = Manga.create().copy(
                            source = SOURCE_ID,
                            url = "/b3-windows",
                            title = "Windows book",
                        )
                        val book = manga.insertNetworkManga(listOf(initial)).single()
                        manga.update(MangaUpdate(book.id, favorite = true, syncContext = SyncMutationContext.User))
                        scheduler.start()
                        fun authPathWrites() = fixture.git.pathWrites.entries
                            .filter { it.key.startsWith(".mihon-sync/auth-v1/") }
                            .sumOf { it.value.size }

                        val beforeUnmanagedWrite = fixture.gitRequests.size
                        assertEquals(204, get(source, site, "/local/preferences").first)
                        assertEquals(401 to "signed-out|dark", get(source, site, "/protected"))
                        if (dirtyPublish) {
                            delay(1_500)
                            assertEquals(beforeUnmanagedWrite, fixture.gitRequests.size)
                        }
                        if (dirtySnapshotFailure) fixture.git.nextReadFailure = MockResponse(code = 500)
                        val beforeBrowser = runtime.sourceSessionWake.value
                        if (nativeBrowser) {
                            browseAndReturn(source, site, "alice", fixture) {
                                assertEquals(401 to "signed-out|dark", get(source, site, "/protected"))
                                assertEquals(beforeBrowser, runtime.sourceSessionWake.value)
                                assertEquals(0, authPathWrites())
                                if (staleWindowsBrowser) {
                                    runtime.preferences.sourceSessions.setGlobal(false)
                                    runtime.preferences.sourceSessions.setGlobal(true)
                                }
                            }
                        } else {
                            assertEquals(204, get(source, site, "/login/alice").first)
                        }
                        assertEquals(200 to "alice|dark", get(source, site, "/protected"))
                        if (staleWindowsBrowser) {
                            delay(1_500)
                            assertEquals(beforeBrowser, runtime.sourceSessionWake.value)
                            assertEquals(0, authPathWrites())
                            return@runBlocking
                        }
                        if (dirtyPublish) {
                            if (!nativeBrowser) {
                                repeat(3) { assertEquals(204, get(source, site, "/login/alice").first) }
                            }
                            val published = withTimeoutOrNull(if (dirtySnapshotFailure) 25_000 else 8_000) {
                                while (authPathWrites() == 0) delay(50)
                                true
                            }
                            assertTrue(published == true, "A changed managed cookie did not schedule its own exchange")
                            withTimeout(5_000) { runtime.coordinator.activity.first { !it.running } }
                            delay(1_500)
                            assertEquals(2, authPathWrites(), "One index and one session record for the whole burst")
                            if (System.getenv("MIHON_H2_DIRTY_WINDOWS_ONLY") == "true") {
                                if (System.getenv("MIHON_H2_DIRTY_AUTH_EPOCH") == "true") {
                                    val entered = CountDownLatch(1)
                                    val release = CountDownLatch(1)
                                    fixture.git.nextRefReadBarrier = entered to release
                                    val inFlight = async { runtime.coordinator.synchronize(SyncTrigger.MANUAL) }
                                    try {
                                        assertTrue(withContext(Dispatchers.IO) { entered.await(5, TimeUnit.SECONDS) })
                                        assertEquals(204, get(source, site, "/login/bob").first)
                                        runtime.preferences.sourceSessions.setGlobal(false)
                                        runtime.preferences.sourceSessions.setGlobal(true)
                                    } finally {
                                        release.countDown()
                                    }
                                    assertEquals(SyncRunStatus.SUCCESS, inFlight.await().status)
                                    delay(1_500)
                                    assertEquals(2, authPathWrites(), "An older event must not cross a new grant")
                                    assertEquals(200 to "bob|dark", get(source, site, "/protected"))
                                    return@runBlocking
                                }
                                val beforeDisabled = fixture.gitRequests.size
                                assertEquals(204, get(source, site, "/login/bob").first)
                                runtime.preferences.sourceSessions.setGlobal(false)
                                delay(1_500)
                                assertEquals(beforeDisabled, fixture.gitRequests.size)
                                assertEquals(200 to "bob|dark", get(source, site, "/protected"))
                                return@runBlocking
                            }
                        } else {
                            fixture.git.nextCreateBlobResponse = MockResponse(code = 500)
                            val sync = runtime.coordinator.synchronize(SyncTrigger.MANUAL)
                            assertEquals(SyncRunStatus.SUCCESS, sync.status, sync.toString())
                            withTimeout(10_000) {
                                runtime.coordinator.activity.first { activity ->
                                    activity.completedTrigger == SyncTrigger.RECOVERY &&
                                        activity.result?.status == SyncRunStatus.SUCCESS
                                }
                            }
                        }

                        fun remoteSession() = fixture.git.files(fixture.repository.branch).entries
                            .single { it.key.startsWith(".mihon-sync/auth-v1/scopes/") }
                            .let { AuthSessionCryptoCodec.decodeWireEnvelope(it.value) }
                            .let { AuthSessionCryptoCodec.decrypt(SyncAeadEngineFactory.create(), material, it) }
                        val initialAuthWrites = authPathWrites()
                        assertTrue(initialAuthWrites > 0)
                        val alice = remoteSession()
                        val ready = File(exchangeDir, "windows-ready.tmp")
                        ready.writeText(
                            "gitPort=${fixture.git.server.port}\nsitePort=${fixture.site.port}\n" +
                                "sourceSigner=$signer\nspace=${connection.spaceId}\n",
                        )
                        check(ready.renameTo(File(exchangeDir, "windows-ready.properties")))
                        if (java.lang.Boolean.getBoolean("mihon.b3.hotRevoke")) {
                            withTimeout(110_000) {
                                while (!fixture.androidReadyForWarmRevoke.get()) {
                                    check(!File(exchangeDir, "android-failure").isFile)
                                    delay(100)
                                }
                            }
                            val panel = runtime.panel as SyncPanelController
                            panel.dispatch(SyncPanelAction.RevokeSourceSessionAcrossDevices(SOURCE_ID))
                            withTimeout(10_000) {
                                port.scopeStates.first {
                                    it[SOURCE_ID]?.deliveryState == AuthScopeDeliveryState.REVOKED
                                }
                            }
                            assertEquals(401 to "signed-out|dark", get(source, site, "/protected"))
                            assertEquals(200 to "unmanaged", get(source, site, "/local/check"))
                            val revokedWrites = authPathWrites()
                            assertTrue(revokedWrites > initialAuthWrites)
                            fixture.windowsRevokePublished.set(true)
                            awaitPeer(exchangeDir, "android-hot-applied")
                            assertEquals(revokedWrites, authPathWrites())
                            return@runBlocking
                        }
                        if (java.lang.Boolean.getBoolean("mihon.b3.hotAndroidOnly")) {
                            val signal = if (java.lang.Boolean.getBoolean("mihon.b3.hotOptOut")) {
                                "android-opt-out-verified"
                            } else {
                                "android-hot-applied"
                            }
                            awaitPeer(exchangeDir, signal)
                            if (System.getenv("MIHON_H2_DIRTY_ANDROID") == "true" &&
                                System.getenv("MIHON_H2_STALE_BROWSER") != "true"
                            ) {
                                val bob = remoteSession()
                                assertTrue(bob.actorId != alice.actorId)
                                assertTrue(
                                    bob.materials.single().value == "session-bob",
                                    "Android Worker must publish Bob",
                                )
                                if (nativeBrowser) {
                                    scheduler.stop()
                                    scheduler.awaitStopped()
                                    assertEquals(204, get(source, site, "/login/alice-refresh").first)
                                    consumeOnDesktopPeriod(runtime)
                                    assertEquals(
                                        200 to "session-alice-refresh,unmanaged",
                                        get(source, site, "/local/check"),
                                    )
                                    applyWindowsConflict(runtime, port, source, site, bob.recordId)
                                }
                                return@runBlocking
                            }
                            assertEquals(initialAuthWrites, authPathWrites())
                            assertEquals(alice.recordId, remoteSession().recordId)
                            assertEquals(200 to "alice|dark", get(source, site, "/protected"))
                            return@runBlocking
                        }
                        awaitPeer(exchangeDir, "android-bob-while-disabled")
                        assertEquals(initialAuthWrites, authPathWrites())
                        val booksOnly = runtime.coordinator.synchronize(SyncTrigger.MANUAL)
                        assertEquals(SyncRunStatus.SUCCESS, booksOnly.status, booksOnly.toString())
                        assertTrue(manga.getMangaByUrlAndSourceId("/b3-android", SOURCE_ID)?.favorite == true)
                        assertEquals(200 to "alice|dark", get(source, site, "/protected"))
                        assertEquals(200 to "session-alice,unmanaged", get(source, site, "/local/check"))
                        File(exchangeDir, "windows-checked-disabled").createNewFile()
                        if (java.lang.Boolean.getBoolean("mihon.b3.forwardOnly")) return@runBlocking
                        awaitPeer(exchangeDir, "android-bob-published")
                        assertTrue(authPathWrites() > initialAuthWrites)
                        val bob = remoteSession()
                        assertEquals(alice.opaqueScopeId, bob.opaqueScopeId)
                        assertTrue(alice.actorId != bob.actorId)
                        assertTrue(bob.materials.single().value == "session-bob", "Android published Bob's material")

                        val exchanged = runtime.coordinator.synchronize(SyncTrigger.MANUAL)
                        assertEquals(SyncRunStatus.SUCCESS, exchanged.status, exchanged.toString())
                        applyWindowsConflict(runtime, port, source, site, bob.recordId)
                        val panel = runtime.panel as SyncPanelController
                        panel.dispatch(SyncPanelAction.RevokeSourceSessionAcrossDevices(SOURCE_ID))
                        withTimeout(10_000) {
                            port.scopeStates.first { it[SOURCE_ID]?.deliveryState == AuthScopeDeliveryState.REVOKED }
                        }
                        assertEquals(401 to "signed-out|dark", get(source, site, "/protected"))
                        assertEquals(200 to "unmanaged", get(source, site, "/local/check"))
                        File(exchangeDir, "windows-revoked").createNewFile()
                        awaitPeer(exchangeDir, "android-revoke-accepted")
                    } finally {
                        scheduler.stop()
                        scheduler.awaitStopped()
                        runtime.stopPanel()
                        manager.getInstalledExtensions().forEach { manager.removeExtension(it) }
                    }
                }
                credentials.values.forEach { it.fill(' ') }
            }
        }
    }

    private suspend fun consumeOnDesktopPeriod(runtime: SyncRuntime) {
        runtime.preferences.setInterval(15)
        val due = System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(16)
        val receiver = DesktopSyncScheduler(
            runtime.coordinator,
            runtime.preferences,
            resumeIfNeeded = runtime::resumeIfNeeded,
            scheduledRecoveryDelayMillis = runtime::scheduledRecoveryDelayMillis,
            clock = { due },
        )
        val before = runtime.coordinator.activity.value.completion
        receiver.start()
        try {
            val completed = withTimeout(10_000) {
                runtime.coordinator.activity.first {
                    it.completion > before && it.completedTrigger == SyncTrigger.PERIODIC
                }
            }
            assertEquals(SyncRunStatus.SUCCESS, completed.result?.status)
        } finally {
            receiver.stop()
            receiver.awaitStopped()
        }
    }

    private suspend fun applyWindowsConflict(
        runtime: SyncRuntime,
        port: AuthSourceSessionExchangePort,
        source: HttpSource,
        site: String,
        recordId: String,
    ) {
        assertEquals(200 to "alice|dark", get(source, site, "/protected"))
        val conflict = requireNotNull(port.scopeStates.value[SOURCE_ID])
        assertEquals(AuthScopeDeliveryState.CONFLICT, conflict.deliveryState)
        assertEquals(recordId, conflict.conflictOptions.single().recordId)
        val panel = runtime.panel as SyncPanelController
        panel.dispatch(SyncPanelAction.ResolveSourceSessionConflict(SOURCE_ID, AuthConflictChoice.UseRemote(recordId)))
        withTimeout(10_000) {
            port.scopeStates.first { it[SOURCE_ID]?.deliveryState == AuthScopeDeliveryState.APPLIED }
        }
        assertEquals(200 to "bob|dark", get(source, site, "/protected"))
        assertEquals(200 to "session-bob,unmanaged", get(source, site, "/local/check"))
    }

    private suspend fun browseAndReturn(
        source: HttpSource,
        site: String,
        account: String,
        fixture: SourceSessionCrossDeviceFixture,
        beforeReturn: () -> Unit,
    ) {
        val controller = Injekt.get<DesktopSourceBrowserController>()
        val dependencies = DesktopUiDependencies.fromInjekt()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val app = scope.launchApplication {
            CompositionLocalProvider(LocalDesktopUiDependencies provides dependencies) {
                DesktopSourceBrowserRuntimeHost(
                    controller,
                    Injekt.get<DesktopAppLock>(),
                    Injekt.get<SecurityPreferences>(),
                    Injekt.get<DesktopAppPreferences>(),
                    visible = false,
                )
            }
        }
        var browserFailure: Throwable? = null
        try {
            val origin = "$site/".toHttpUrl()
            // WKWebView requires an explicit CONNECT configuration. The fixture itself stays on loopback.
            val route = if (Platform.isMac()) {
                SourceBrowserRoute.HttpProxy(origin.host, origin.port)
            } else {
                SourceBrowserRoute.Direct
            }
            fixture.verifiedBrowserAccounts.clear()
            val opened = withTimeout(25_000) {
                controller.open(
                    source.id,
                    source,
                    checkNotNull(origin.resolve("/browser/login/$account")),
                    SourceBrowserNetworkContext(
                        "Mihon test",
                        Headers.headersOf(),
                        setOf(origin),
                        route,
                    ),
                )
            }
            val openFailure = opened.exceptionOrNull() as? SourceBrowserOpenException
            assertTrue(opened.isSuccess, "Browser open: ${openFailure?.reason}; feedback: ${controller.feedback.value}")
            withTimeout(10_000) { while (account !in fixture.verifiedBrowserAccounts) delay(25) }
            beforeReturn()
            controller.returnToApp()
            withTimeout(20_000) {
                while (controller.activeSession.value != null && controller.feedback.value == null) delay(25)
            }
            assertEquals(null, controller.feedback.value, "Browser return feedback")
        } catch (failure: Throwable) {
            browserFailure = failure
            throw failure
        } finally {
            try {
                controller.closeAndJoin()
            } catch (cleanup: Throwable) {
                browserFailure?.addSuppressed(cleanup) ?: throw cleanup
            } finally {
                app.cancel()
                try {
                    withTimeout(10_000) { app.join() }
                } finally {
                    scope.cancel()
                }
            }
        }
    }

    private suspend fun awaitPeer(dir: File, signal: String) {
        withTimeout(150_000) {
            while (!File(dir, signal).isFile) {
                check(!File(dir, "android-failure").isFile) { "The Android peer failed before $signal" }
                delay(250)
            }
        }
    }

    private suspend fun openProtectedSpace(runtime: SyncRuntime, fixture: SourceSessionCrossDeviceFixture) {
        runtime.credentials.replace(
            runtime.credentials.read()?.revision,
            GitHubAccessToken("synthetic-token", null, "bearer", emptySet(), null, null),
        )
        val panel = runtime.panel as SyncPanelController
        panel.dispatch(SyncPanelAction.Open)
        panel.dispatch(SyncPanelAction.BeginSetup)
        val unlock = withTimeoutOrNull(10_000) {
            panel.state.first { it.setupStep == SyncSetupStep.UNLOCK && !it.setupBusy }
        }
        check(unlock != null) {
            val latest = panel.state.value
            "Fixture unlock unavailable at ${latest.setupStep}/${latest.setupProblem}. " +
                "Requests: ${fixture.gitRequests.toList().takeLast(16)}"
        }
        panel.dispatch(SyncPanelAction.SubmitPassword(SPACE_PASSWORD))
        withTimeout(15_000) { panel.state.first { it.setupStep == SyncSetupStep.COMPLETE } }
    }

    private fun get(source: HttpSource, site: String, path: String): Pair<Int, String> =
        source.client.newCall(Request.Builder().url(site + path).build()).execute().use {
            it.code to it.body.string()
        }

    private companion object {
        const val SOURCE_ID = 7771L
        const val PACKAGE = "fixtures.sourcesession"
        const val ORIGIN = "http://127.0.0.1:80"
        const val SPACE_ID = "b3-loopback-space"
        const val SPACE_PASSWORD = "b3-fixture-only-password"
    }
}
