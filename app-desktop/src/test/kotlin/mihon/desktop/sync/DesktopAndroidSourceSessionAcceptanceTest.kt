package mihon.desktop.sync

import eu.kanade.tachiyomi.network.CookieKey
import eu.kanade.tachiyomi.source.online.HttpSource
import fixtures.sourcesession.signedCookieFixture
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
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
import mihon.data.sync.session.AuthSessionStore
import mihon.data.sync.session.AuthSourceSessionExchangePort
import mihon.data.sync.transport.GitHubSyncTransport
import mihon.desktop.di.initDesktopDIForTest
import mihon.desktop.extension.DesktopExtensionManager
import mihon.desktop.extension.IsolatedDesktopPreferenceStore
import mihon.desktop.platform.CredentialBackend
import mihon.desktop.platform.DesktopNetworkHelper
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
import okhttp3.Request
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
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

/** Opt-in Windows peer. The isolated Android runner drives the other peer against these same servers. */
@Isolated
class DesktopAndroidSourceSessionAcceptanceTest {
    @TempDir
    lateinit var tempDir: File

    @Test
    fun `exchange a protected session through cold Android and the Windows conflict action`() = runBlocking<Unit> {
        val exchange = System.getProperty("mihon.b3.exchangeDir")?.let(::File)
        assumeTrue(exchange?.isDirectory == true, "Requires the isolated B3 two-peer runner")
        val exchangeDir = requireNotNull(exchange)
        val dirtyPublish = System.getenv("MIHON_H2_DIRTY_PUBLISH") == "true"
        val dirtySnapshotFailure = System.getenv("MIHON_H2_DIRTY_SNAPSHOT_FAILURE") == "true"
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
                        assertEquals(204, get(source, site, "/login/alice").first)
                        assertEquals(200 to "alice|dark", get(source, site, "/protected"))
                        if (dirtyPublish) {
                            repeat(3) { assertEquals(204, get(source, site, "/login/alice").first) }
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
                        assertEquals(200 to "alice|dark", get(source, site, "/protected"))
                        val conflict = requireNotNull(port.scopeStates.value[SOURCE_ID])
                        val inbox = Injekt.get<AuthSessionStore>()
                            .inboxForScope(connection.spaceId, connection.generation, bob.opaqueScopeId)
                            .singleOrNull { it.recordId == bob.recordId }
                        assertEquals(
                            AuthScopeDeliveryState.CONFLICT,
                            conflict.deliveryState,
                            "Bob inbox=${inbox?.status}",
                        )
                        val panel = runtime.panel as SyncPanelController
                        panel.dispatch(
                            SyncPanelAction.ResolveSourceSessionConflict(
                                SOURCE_ID,
                                AuthConflictChoice.UseRemote(conflict.conflictOptions.single().recordId),
                            ),
                        )
                        withTimeout(10_000) {
                            port.scopeStates.first { it[SOURCE_ID]?.deliveryState == AuthScopeDeliveryState.APPLIED }
                        }
                        assertEquals(200 to "bob|dark", get(source, site, "/protected"))
                        assertEquals(200 to "session-bob,unmanaged", get(source, site, "/local/check"))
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
