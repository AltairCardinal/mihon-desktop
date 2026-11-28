package mihon.desktop.sync

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import cafe.adriel.voyager.navigator.CurrentScreen
import cafe.adriel.voyager.navigator.Navigator
import dev.mihon.injekt.patchInjekt
import eu.kanade.tachiyomi.network.CookieKey
import eu.kanade.tachiyomi.source.online.HttpSource
import fixtures.sourcesession.signedCookieFixture
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import mihon.data.sync.crypto.SyncSpaceCrypto
import mihon.data.sync.runtime.SourceSessionExchangeContext
import mihon.data.sync.runtime.SyncConnection
import mihon.data.sync.runtime.SyncPanel
import mihon.data.sync.runtime.SyncPanelState
import mihon.data.sync.runtime.SyncRuntime
import mihon.data.sync.session.AuthOutboxStatus
import mihon.data.sync.session.AuthSessionStore
import mihon.data.sync.session.SourceSessionPlatformAdapter
import mihon.data.sync.transport.GitHubSyncTransport
import mihon.desktop.DesktopUiDependencies
import mihon.desktop.LocalDesktopUiDependencies
import mihon.desktop.di.initDesktopDIForTest
import mihon.desktop.extension.DesktopExtensionManager
import mihon.desktop.extension.IsolatedDesktopPreferenceStore
import mihon.desktop.platform.CredentialBackend
import mihon.desktop.ui.extension.SourcePreferencesScreen
import mihon.domain.extension.model.ExtensionArtifact
import mihon.domain.extension.model.ExtensionSourceDescriptor
import mihon.domain.extension.model.RepositoryIdentity
import mihon.domain.extension.service.ExtensionInstallState
import mihon.domain.sync.session.AuthMaterialItem
import mihon.domain.sync.session.AuthMaterialKind
import mihon.domain.sync.session.AuthRecordKind
import mihon.domain.sync.session.AuthSessionCryptoCodec
import mihon.domain.sync.session.AuthSessionRecord
import mihon.domain.sync.session.SourceSessionAccountIdentity
import mihon.domain.sync.session.SourceSessionCookieContract
import mihon.domain.sync.session.SourceSessionCookieContracts
import mihon.domain.sync.session.SourceSessionScope
import mihon.domain.sync.transport.SyncRepository
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okio.Buffer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.Isolated
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.addSingleton
import uy.kohesive.injekt.api.get
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@Isolated
class DesktopSourceLogoutWiringTest {
    @TempDir
    lateinit var directory: File

    private enum class Scenario {
        Success,
        StoreRetry,
        NewLogin,
        NewInstance,
        RemoteConcurrent,
        PermissionAba,
        AuthorizationAba,
        NoProofEvents,
    }

    @Test
    fun `confirmed declared source sign out uses signed client and cancellation sends no request`() = scenario(
        Scenario.Success,
    )

    @Test
    fun `storage retry preserves proof and enqueues once without repeating site logout`() = scenario(
        Scenario.StoreRetry,
    )

    @Test
    fun `newer real local login rejects old logout proof without revoking it`() = scenario(Scenario.NewLogin)

    @Test
    fun `reloaded source rejects the prior instance logout proof`() = scenario(Scenario.NewInstance)

    @Test
    fun `source logout revokes only its local epoch and preserves concurrent remote account`() = scenario(
        Scenario.RemoteConcurrent,
    )

    @Test
    fun `disabling then enabling permission rejects an old confirmation nonce`() = scenario(Scenario.PermissionAba)

    @Test
    fun `unauthorized request natural expiry and local clear carry no synchronized logout proof`() = scenario(
        Scenario.NoProofEvents,
    )

    @Test
    fun `authorization rotation rejects an old confirmation nonce`() = scenario(Scenario.AuthorizationAba)

    @OptIn(ExperimentalComposeUiApi::class)
    private fun scenario(scenario: Scenario) = runBlocking {
        val (artifactFile, signer) = signedCookieFixture(directory)
        val live = AtomicBoolean(true)
        val logoutCalls = AtomicInteger()
        val currentAccount = java.util.concurrent.atomic.AtomicReference("a")
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.url.encodedPath) {
                    "/fixture.jar" -> MockResponse.Builder().body(Buffer().write(artifactFile.readBytes())).build()
                    "/login" -> {
                        live.set(true)
                        val account = request.url.queryParameter("user") ?: "a"
                        currentAccount.set(account)
                        MockResponse.Builder().body("ok")
                            .addHeader(
                                "Set-Cookie",
                                "sid=fixture-account-$account; Path=/; HttpOnly; SameSite=Lax; Max-Age=3600",
                            )
                            .addHeader("Set-Cookie", "theme=dark; Path=/; SameSite=Lax; Max-Age=3600")
                            .addHeader("Set-Cookie", "sid=neighbor; Path=/other; SameSite=Lax; Max-Age=3600").build()
                    }
                    "/protected" -> MockResponse(
                        code = if (live.get() &&
                            request.headers["Cookie"].orEmpty().contains("sid=fixture-account-${currentAccount.get()}")
                        ) {
                            200
                        } else {
                            401
                        },
                    )
                    "/unauthorized" -> MockResponse(code = 401)
                    "/short-lived" -> MockResponse.Builder().body("ok")
                        .addHeader(
                            "Set-Cookie",
                            "sid=fixture-account-a; Path=/; HttpOnly; SameSite=Lax; Max-Age=1",
                        ).build()
                    "/session/logout" -> {
                        logoutCalls.incrementAndGet()
                        if (request.method != "POST" ||
                            !request.headers["Cookie"].orEmpty().contains("sid=fixture-account-a")
                        ) {
                            MockResponse(code = 403)
                        } else {
                            live.set(false)
                            MockResponse.Builder().code(204)
                                .addHeader("Set-Cookie", "sid=; Path=/; Max-Age=0; HttpOnly; SameSite=Lax").build()
                        }
                    }
                    else -> MockResponse(code = 404)
                }
            }
            server.start()
            val base = "http://127.0.0.1:${server.port}"
            val property = "mihon.fixture.source-session.base-url"
            val preceding = System.getProperty(property)
            System.setProperty(property, base)
            try {
                val cookieContract = SourceSessionCookieContract(
                    "loopback-sid",
                    1,
                    "fixtures.sourcesession",
                    signer,
                    setOf(7771L),
                    SourceSessionScope.canonicalOrigin(base)!!,
                    setOf(CookieKey("sid", "127.0.0.1", "/")),
                )
                val logoutContracts = DesktopSourceLogoutContracts(
                    listOf(DesktopSourceLogoutContract(cookieContract, "/session/logout")),
                )
                val isolated = IsolatedDesktopPreferenceStore.create()
                val backend = object : CredentialBackend {
                    override fun save(account: String, secret: CharArray) = Unit
                    override fun load(account: String): CharArray? = null
                    override fun delete(account: String) = Unit
                }
                initDesktopDIForTest(
                    appDir = File(directory, "profile"),
                    preferenceStore = isolated.store,
                    credentialBackendFactory = { backend },
                    builtInSources = emptyList(),
                    sourceSessionCookieContracts = SourceSessionCookieContracts(listOf(cookieContract)),
                    sourceSessionLogoutContracts = logoutContracts,
                ).use {
                    val manager = Injekt.get<DesktopExtensionManager>()
                    val installed = manager.installExtension(
                        ExtensionArtifact(
                            name = "Declared Cookie fixture",
                            packageName = "fixtures.sourcesession", versionName = "1.6.0",
                            versionCode = 1, language = "en", isNsfw = false,
                            sources = listOf(ExtensionSourceDescriptor(7771L, "en", "Declared Cookie fixture", base)),
                            repository = RepositoryIdentity(server.url("/").toString(), "Local fixture", signer),
                            downloadUrl = server.url("/fixture.jar").toString(), iconUrl = "", declaredSha256 = null,
                        ),
                    )
                    assertTrue(installed is ExtensionInstallState.Installed, installed.toString())
                    val source = manager.getSource(7771L) as HttpSource
                    assertEquals(signer, manager.sourceSessionTrust(source).identity.signerSha256)
                    fun request(path: String) = source.client.newCall(Request.Builder().url(base + path).build())
                        .execute().use { response -> response.code }
                    assertEquals(200, request("/login"))
                    assertEquals(200, request("/protected"))
                    val runtime = Injekt.get<SyncRuntime>()
                    val adapter = Injekt.get<SourceSessionPlatformAdapter>()
                    val candidate = runtime.authSourceSessionPort!!.candidates("space", 1).single()
                    val captured = adapter.capture(candidate)!!
                    val material = SyncSpaceCrypto.create("space", 1, "fixture-logout-password")
                    val opaque = AuthSessionCryptoCodec.opaqueScopeId(
                        AuthSessionCryptoCodec.deriveSubkeys(material).namingKey,
                        captured.canonicalScopeKey,
                    )
                    val record = AuthSessionRecord(
                        recordId = "local-session-a", opaqueScopeId = opaque, scopeId = captured.canonicalScopeKey,
                        adapterId = candidate.scope.adapter.id, adapterVersion = candidate.scope.adapter.version,
                        accountIdentity = SourceSessionAccountIdentity.Unknown, loginEpoch = "epoch-local-a",
                        actorId = "local", seq = 1, parentRefs = emptyList(), kind = AuthRecordKind.SESSION,
                        materials = captured.cookies.map { cookie ->
                            AuthMaterialItem(
                                kind = AuthMaterialKind.PERSISTENT_COOKIE, name = cookie.name, value = cookie.value,
                                domain = cookie.canonicalDomain, hostOnly = cookie.hostOnly, path = cookie.path,
                                expiresAtMillis = cookie.expiresAt, secure = cookie.secure, httpOnly = cookie.httpOnly,
                                sameSite = cookie.sameSite.name,
                            )
                        },
                    )
                    val store = Injekt.get<AuthSessionStore>()
                    val network = Injekt.get<mihon.desktop.platform.DesktopNetworkHelper>()
                    val sqlDriver = Injekt.get<app.cash.sqldelight.db.SqlDriver>()
                    store.enqueueOutbox(material, record)
                    store.markOutboxStatus("space", 1, opaque, record.recordId, AuthOutboxStatus.PUBLISHED)
                    val context = SourceSessionExchangeContext(
                        repository = SyncRepository("fixture", "sessions", "main"),
                        actorId = "local",
                        material = material,
                        transport = GitHubSyncTransport(
                            OkHttpClient(),
                            {
                                "fixture-token"
                            },
                            apiBaseUrl = server.url("/").toString(),
                            spaceMaterial = material,
                        ),
                    )
                    val originalInjekt = Injekt
                    val mockPanel = mockk<SyncPanel>(relaxed = true) {
                        every { state } returns MutableStateFlow(
                            SyncPanelState(
                                connection = SyncConnection(
                                    "space",
                                    1,
                                    context.repository,
                                    true,
                                    "password",
                                ),
                            ),
                        )
                    }
                    val uiRuntime = mockk<SyncRuntime>(relaxed = true) {
                        every { preferences } returns runtime.preferences
                        every { credentials } returns runtime.credentials
                        every { authSourceSessionPort } returns runtime.authSourceSessionPort
                        every { sourceSessions } returns runtime.sourceSessions
                        coEvery { connection() } returns
                            SyncConnection("space", 1, context.repository, true, "password")
                        every { panel } returns mockPanel
                        coEvery { activeAuthExchangeContext() } returns context
                    }
                    val sourceManager = Injekt.get<tachiyomi.domain.source.service.SourceManager>()
                    patchInjekt()
                    Injekt.addSingleton(uiRuntime)
                    Injekt.addSingleton(manager)
                    Injekt.addSingleton(logoutContracts)
                    Injekt.addSingleton<SourceSessionPlatformAdapter>(adapter)
                    Injekt.addSingleton<tachiyomi.domain.source.service.SourceManager>(sourceManager)
                    val dependencies = mockk<DesktopUiDependencies>(relaxed = true)
                    every { dependencies.sourceManager.get(7771L) } returns source
                    val scene = ImageComposeScene(720, 900, coroutineContext = currentCoroutineContext())
                    fun nodes(): List<SemanticsNode> = scene.semanticsOwners.flatMap { owner ->
                        fun flatten(node: SemanticsNode): List<SemanticsNode> =
                            listOf(node) + node.children.flatMap(::flatten)
                        flatten(owner.rootSemanticsNode)
                    }
                    suspend fun node(tag: String): SemanticsNode {
                        repeat(100) {
                            scene.render()
                            nodes().singleOrNull {
                                it.config.getOrNull(SemanticsProperties.TestTag) == tag
                            }?.let { return it }
                            delay(10)
                        }
                        error("Missing actual SourcePreferences action: $tag")
                    }
                    suspend fun click(
                        tag: String,
                    ) = requireNotNull(node(tag).config[SemanticsActions.OnClick].action).invoke()
                    try {
                        scene.setContent {
                            CompositionLocalProvider(LocalDesktopUiDependencies provides dependencies) {
                                Navigator(SourcePreferencesScreen(source.id, source.name)) { CurrentScreen() }
                            }
                        }
                        if (scenario == Scenario.NoProofEvents) {
                            node("source-session-account-logout-7771")
                            assertEquals(401, request("/unauthorized"))
                            assertTrue(adapter.capture(candidate)!!.logoutProof == null)
                            assertEquals(200, request("/short-lived"))
                            delay(1_100)
                            assertTrue(adapter.capture(candidate)!!.cookies.isEmpty())
                            val lease = requireNotNull(
                                runtime.sourceSessions.confirmedActionLease(
                                    material.descriptor,
                                    candidate,
                                    { true },
                                    currentCoroutineContext().job,
                                ),
                            )
                            runtime.authSourceSessionPort!!.withExecutionContext(context) {
                                runtime.authSourceSessionPort!!.exchange(candidate, lease)
                            }
                            assertTrue(store.queuedOutbox("space", 1).none { it.kind == AuthRecordKind.REVOKE })
                            assertEquals(200, request("/login"))
                            network.cookieJar.clearDomains(setOf("127.0.0.1"))
                            assertTrue(adapter.capture(candidate)!!.logoutProof == null)
                            runtime.authSourceSessionPort!!.withExecutionContext(context) {
                                runtime.authSourceSessionPort!!.exchange(candidate, lease)
                            }
                            assertTrue(store.queuedOutbox("space", 1).none { it.kind == AuthRecordKind.REVOKE })
                            assertEquals(0, logoutCalls.get())
                            return@use
                        }
                        click("source-session-account-logout-7771")
                        click("source-session-account-logout-cancel")
                        assertEquals(0, logoutCalls.get())
                        assertEquals(200, request("/protected"))
                        if (scenario != Scenario.Success) {
                            sqlDriver.execute(
                                null,
                                "CREATE TRIGGER reject_logout BEFORE INSERT ON sync_auth_outbox " +
                                    "WHEN NEW.record_kind = 'REVOKE' BEGIN " +
                                    "SELECT RAISE(ABORT, 'fixture rejection'); END",
                                0,
                            )
                        }
                        click("source-session-account-logout-7771")
                        click("source-session-account-logout-confirm")
                        repeat(100) {
                            if (logoutCalls.get() == 0) {
                                scene.render()
                                delay(10)
                            }
                        }
                        assertEquals(1, logoutCalls.get())
                        assertEquals(401, request("/protected"))
                        if (scenario != Scenario.Success) {
                            val desktop = adapter as DesktopSourceSessionPlatformAdapter
                            var proof: mihon.domain.sync.session.SourceSessionLogoutProof? = null
                            repeat(100) {
                                proof = desktop.pendingLogout(candidate)
                                if (proof == null) {
                                    scene.render()
                                    delay(10)
                                }
                            }
                            val retained = requireNotNull(proof)
                            // Wait for SQLite rejection, then make its next attempt writable.
                            repeat(100) {
                                scene.render()
                                if (runtime.authSourceSessionPort!!.scopeStates.value[source.id]?.lastError
                                        ?.contains("not yet stored") != true
                                ) {
                                    delay(10)
                                }
                            }
                            assertTrue(store.queuedOutbox("space", 1).none { it.kind == AuthRecordKind.REVOKE })
                            sqlDriver.execute(null, "DROP TRIGGER reject_logout", 0)
                            if (scenario == Scenario.NewLogin || scenario == Scenario.NewInstance ||
                                scenario == Scenario.PermissionAba || scenario == Scenario.AuthorizationAba
                            ) {
                                if (scenario == Scenario.NewLogin) {
                                    assertEquals(200, request("/login?user=b"))
                                } else if (scenario == Scenario.NewInstance) {
                                    manager.loadAll()
                                } else if (scenario == Scenario.AuthorizationAba) {
                                    runtime.credentials.replace(
                                        null,
                                        mihon.domain.sync.auth.GitHubAccessToken(
                                            "rotated-test-token",
                                            null,
                                            "bearer",
                                            emptySet(),
                                            null,
                                            null,
                                        ),
                                    )
                                } else {
                                    runtime.preferences.sourceSessions.setGlobal(false)
                                    runtime.preferences.sourceSessions.setGlobal(true)
                                }
                                assertEquals(
                                    mihon.data.sync.session.SourceLogoutEnqueueResult.Stale,
                                    runtime.authSourceSessionPort!!.enqueueSourceLogout(context, candidate, retained),
                                )
                                assertTrue(store.queuedOutbox("space", 1).none { it.kind == AuthRecordKind.REVOKE })
                                assertEquals(1, logoutCalls.get())
                                if (scenario == Scenario.NewLogin) assertEquals(200, request("/protected"))
                                return@use
                            }
                            if (scenario == Scenario.RemoteConcurrent) {
                                val remote = record.copy(
                                    recordId = "remote-session-b",
                                    actorId = "peer",
                                    seq = 1,
                                    loginEpoch = "epoch-remote-b",
                                    accountIdentity = SourceSessionAccountIdentity.Known("b"),
                                    materials = record.materials.map { it.copy(value = "fixture-account-b") },
                                )
                                store.ingestInbox(
                                    material,
                                    AuthSessionCryptoCodec.encodeWireEnvelope(
                                        AuthSessionCryptoCodec.encrypt(
                                            mihon.data.sync.crypto.SyncAeadEngineFactory.create(),
                                            material,
                                            remote,
                                        ),
                                    ),
                                )
                            }
                            click("source-session-account-logout-7771")
                            click("source-session-account-logout-confirm")
                        }
                        repeat(100) {
                            if (store.queuedOutbox("space", 1).none { it.kind == AuthRecordKind.REVOKE }) {
                                scene.render()
                                delay(10)
                            }
                        }
                        val revoke = store.queuedOutbox("space", 1).single { it.kind == AuthRecordKind.REVOKE }
                        val decoded = AuthSessionCryptoCodec.decrypt(
                            mihon.data.sync.crypto.SyncAeadEngineFactory.create(),
                            material,
                            AuthSessionCryptoCodec.decodeWireEnvelope(revoke.wireEnvelope),
                        )
                        assertEquals(listOf("local-session-a"), decoded.parentRefs)
                        assertEquals(setOf("epoch-local-a"), decoded.revokedEpochs)
                        assertEquals(1, logoutCalls.get())
                        assertTrue((adapter as DesktopSourceSessionPlatformAdapter).pendingLogout(candidate) == null)
                        if (scenario == Scenario.RemoteConcurrent) {
                            val causal = store.scope("space", 1, opaque)!!.causalState
                            assertTrue("epoch-remote-b" !in causal.revokedEpochs)
                            assertEquals(setOf("remote-session-b"), causal.heads.keys)
                        }
                        val remaining = source.client.cookieJar.loadForRequest("$base/other".toHttpUrl())
                        assertTrue(remaining.any { it.name == "theme" && it.value == "dark" })
                        assertTrue(remaining.any { it.name == "sid" && it.path == "/other" && it.value == "neighbor" })
                    } finally {
                        runCatching { sqlDriver.execute(null, "DROP TRIGGER IF EXISTS reject_logout", 0) }
                        scene.close()
                        manager.getInstalledExtensions().toList().forEach { manager.removeExtension(it) }
                        Injekt = originalInjekt
                    }
                }
            } finally {
                if (preceding == null) System.clearProperty(property) else System.setProperty(property, preceding)
            }
        }
    }
}
