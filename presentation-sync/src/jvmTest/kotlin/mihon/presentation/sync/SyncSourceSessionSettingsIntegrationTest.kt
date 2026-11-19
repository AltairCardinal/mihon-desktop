package mihon.presentation.sync

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.AnnotatedString
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import eu.kanade.tachiyomi.network.CookieCommitResult
import eu.kanade.tachiyomi.network.CookieDelta
import eu.kanade.tachiyomi.network.CookieMergeResult
import eu.kanade.tachiyomi.network.CookieMutationOrigin
import eu.kanade.tachiyomi.network.CookiePartitionKnowledge
import eu.kanade.tachiyomi.network.CookieScope
import eu.kanade.tachiyomi.network.DesktopCookieHttpObservation
import eu.kanade.tachiyomi.network.DesktopCookieJar
import eu.kanade.tachiyomi.network.SessionCookie
import eu.kanade.tachiyomi.network.SessionCookieSameSite
import eu.kanade.tachiyomi.network.SourceSessionMerge
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import mihon.data.sync.SyncPanelUiFixture
import mihon.data.sync.runtime.SourceSessionExchangeCandidate
import mihon.data.sync.runtime.SourceSessionExchangeContext
import mihon.data.sync.runtime.SourceSessionExchangePort
import mihon.data.sync.runtime.SyncPanelAction
import mihon.data.sync.runtime.SyncPanelController
import mihon.data.sync.runtime.SyncPanelPage
import mihon.data.sync.runtime.SyncRuntime
import mihon.data.sync.runtime.SyncSetupStep
import mihon.data.sync.session.AuthScopeDeliveryState
import mihon.data.sync.session.AuthSessionStore
import mihon.data.sync.session.AuthSourceSessionExchangePort
import mihon.data.sync.session.PlatformSessionApplyOutcome
import mihon.data.sync.session.PlatformSessionCapture
import mihon.data.sync.session.SourceSessionPlatformAdapter
import mihon.domain.sync.auth.GitHubAccessToken
import mihon.domain.sync.runtime.SourceSessionPreferences
import mihon.domain.sync.runtime.SyncRunStatus
import mihon.domain.sync.runtime.SyncTrigger
import mihon.domain.sync.session.AuthMaterialItem
import mihon.domain.sync.session.SourceSessionAccountIdentity
import mihon.domain.sync.session.SourceSessionAdapterIdentity
import mihon.domain.sync.session.SourceSessionMaterialKind
import mihon.domain.sync.session.SourceSessionMaterialMetadata
import mihon.domain.sync.session.SourceSessionPortabilityDeclaration
import mihon.domain.sync.session.SourceSessionScope
import mihon.domain.sync.session.SourceSessionSourceIdentity
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tachiyomi.core.common.preference.CommittedPreferenceStore
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.data.Database
import tachiyomi.data.DateColumnAdapter
import tachiyomi.data.History
import tachiyomi.data.JvmDatabaseHandler
import tachiyomi.data.Mangas
import tachiyomi.data.StringListColumnAdapter
import tachiyomi.data.UpdateStrategyColumnAdapter
import tachiyomi.data.creator.CreatorArchiveLegacyBootstrap
import tachiyomi.data.creator.CreatorArchiveLegacyBridge
import tachiyomi.data.creator.CreatorRepositoryImpl
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalComposeUiApi::class)
class SyncSourceSessionSettingsIntegrationTest {

    @TempDir
    lateinit var tempDir: File

    @Test
    fun `create with sessions off recovers from a failed policy write before sync and restart`() = runBlocking<Unit> {
        val durable = inMemoryCommittedPrefs()
        val committed = durable as CommittedPreferenceStore
        val failCommit = AtomicBoolean(false)
        val globalKey = Preference.appStateKey("sync_source_sessions")
        fun preferences() = object : CommittedPreferenceStore, PreferenceStore by durable {
            override fun readStringUnrepaired(key: String) = committed.readStringUnrepaired(key)
            override fun readBooleanUnrepaired(key: String) = committed.readBooleanUnrepaired(key)
            override fun putCommittedString(key: String, value: String) {
                if (key == globalKey && failCommit.get()) throw IOException("simulated policy commit failure")
                committed.putCommittedString(key, value)
            }
        }

        val authRuns = AtomicInteger()
        fun exchange(handler: tachiyomi.data.DatabaseHandler): SourceSessionExchangePort {
            val jar = DesktopCookieJar(File(tempDir, "b1-cookies.json"))
            val adapter = SimpleCookieAdapter(jar, SOURCE_ID, ALIAS_ID, "http://127.0.0.1")
            val port = AuthSourceSessionExchangePort(AuthSessionStore(handler), adapter)
            return object : SourceSessionExchangePort by port {
                override suspend fun withExecutionContext(
                    context: SourceSessionExchangeContext?,
                    block: suspend () -> Unit,
                ) {
                    if (context != null) authRuns.incrementAndGet()
                    port.withExecutionContext(context, block)
                }
            }
        }

        SyncPanelUiFixture(preferenceStore = preferences(), sourceSessionExchange = ::exchange).use { f ->
            f.authorize()
            val scene = ImageComposeScene(width = 900, height = 1500)
            try {
                scene.setContent { MaterialTheme { SyncPanelContent(f.panel, onOpenBrowser = {}, onCopyCode = {}) } }
                f.panel.dispatch(SyncPanelAction.Open)
                f.panel.dispatch(SyncPanelAction.BeginSetup)
                val ready = withTimeout(5_000) {
                    f.panel.state.first { it.setupStep == SyncSetupStep.NEW_PASSWORD && !it.setupBusy }
                }
                suspend fun click(tag: String) =
                    requireNotNull(awaitNode(scene, tag).config[SemanticsActions.OnClick].action).invoke()
                suspend fun submit() {
                    val edit = awaitNode(scene, "sync-password-input").config[SemanticsActions.SetText]
                    requireNotNull(edit.action).invoke(AnnotatedString("b1-fixture-password"))
                    click("sync-password-ack")
                    click("sync-create-space")
                }
                click("sync-setup-source-sessions")
                click("sync-password-enabled")
                failCommit.set(true)
                submit()

                val failed = withTimeout(10_000) {
                    f.panel.state.first { it.sourceSessionsPreferenceError || it.setupStep == SyncSetupStep.COMPLETE }
                }
                assertEquals(SyncSetupStep.NEW_PASSWORD, failed.setupStep)
                assertEquals(ready.createContextId, failed.createContextId)
                assertEquals(ready.setupRepository, failed.setupRepository)
                assertNotNull(awaitNode(scene, "sync-setup-source-sessions-pref-error"))
                assertEquals(0, f.bootstrapWrites)
                assertEquals(0, authRuns.get())

                val beforeRetry = f.recreateRuntime(preferences(), exchange(f.handler))
                try {
                    beforeRetry.coordinator.synchronize(SyncTrigger.STARTUP)
                    assertNull(beforeRetry.connection())
                    assertEquals(0, authRuns.get())
                } finally {
                    beforeRetry.stopPanel()
                }

                failCommit.set(false)
                assertEquals(
                    ToggleableState.Off,
                    awaitNode(scene, "sync-setup-source-sessions").config[SemanticsProperties.ToggleableState],
                )
                submit()
                withTimeout(10_000) { f.panel.state.first { it.setupStep == SyncSetupStep.COMPLETE } }
                assertEquals(1, f.bootstrapWrites)
                assertFalse(f.runtime.preferences.sourceSessions.global().requested)
                val connection = requireNotNull(f.runtime.connection())
                assertEquals("password", connection.protectionMode)
                assertEquals(ready.setupRepository, connection.repository)
                assertEquals(0, authRuns.get())

                val restarted = f.recreateRuntime(preferences(), exchange(f.handler))
                try {
                    restarted.coordinator.synchronize(SyncTrigger.STARTUP)
                    assertEquals(connection.spaceId, restarted.connection()?.spaceId)
                    assertFalse(restarted.preferences.sourceSessions.global().requested)
                    assertEquals(0, authRuns.get())
                } finally {
                    restarted.stopPanel()
                }
            } finally {
                scene.close()
            }
        }
    }

    @Test
    fun `setup draft defaults to enabled, shows None warning, cancel does not persist, and settings toggle persists`() =
        runBlocking<Unit> {
            SyncPanelUiFixture().use { f ->
                f.authorize()
                val scene = ImageComposeScene(width = 900, height = 1400)
                try {
                    scene.setContent {
                        MaterialTheme { SyncPanelContent(f.panel, onOpenBrowser = { true }, onCopyCode = {}) }
                    }
                    f.panel.dispatch(SyncPanelAction.Open)
                    f.panel.dispatch(SyncPanelAction.BeginSetup)
                    withTimeout(5_000) {
                        f.panel.state.first { it.setupStep == SyncSetupStep.NEW_PASSWORD && !it.setupBusy }
                    }

                    // Default global preference is true and setup draft toggle starts ON.
                    assertTrue(f.runtime.preferences.sourceSessions.global().requested)
                    val setupSwitch = awaitNode(scene, "sync-setup-source-sessions")
                    assertEquals(ToggleableState.On, setupSwitch.config[SemanticsProperties.ToggleableState])
                    // None space selected by default -> explicit warning is shown.
                    assertNotNull(awaitNode(scene, "sync-setup-source-sessions-none-warning"))

                    // Toggle OFF in setup, then close/cancel setup -> preference must NOT be committed!
                    requireNotNull(setupSwitch.config[SemanticsActions.OnClick].action).invoke()
                    scene.render()
                    assertEquals(
                        ToggleableState.Off,
                        awaitNode(scene, "sync-setup-source-sessions").config[SemanticsProperties.ToggleableState],
                    )
                    assertNull(findNode(scene, "sync-setup-source-sessions-none-warning"))

                    f.panel.dispatch(SyncPanelAction.Close)
                    withTimeout(5_000) { f.panel.state.first { !it.visible } }
                    assertTrue(
                        f.runtime.preferences.sourceSessions.global().requested,
                        "Cancelling setup must not commit unsubmitted draft preference",
                    )

                    // Connect existing plain (None) space -> settings shows default ON, None banner, and bookshelf syncs.
                    f.connectExistingPlain()
                    f.panel.dispatch(SyncPanelAction.Navigate(SyncPanelPage.SETTINGS))
                    withTimeout(5_000) { f.panel.state.first { it.page == SyncPanelPage.SETTINGS && it.loaded } }
                    scene.render()
                    val settingsToggle = awaitNode(scene, "sync-source-sessions-toggle")
                    assertEquals(ToggleableState.On, settingsToggle.config[SemanticsProperties.ToggleableState])
                    assertNotNull(awaitNode(scene, "sync-source-sessions-none-banner"))
                    assertNotNull(awaitNode(scene, "sync-source-sessions-switch-space"))
                    assertEquals(
                        SyncRunStatus.SUCCESS,
                        f.runtime.coordinator.synchronize(SyncTrigger.MANUAL).status,
                    )

                    // Clicking settings switch immediately saves false -> then true.
                    requireNotNull(settingsToggle.config[SemanticsActions.OnClick].action).invoke()
                    withTimeout(5_000) { f.panel.state.first { !it.sourceSessionsEnabled } }
                    assertFalse(f.runtime.preferences.sourceSessions.global().requested)

                    requireNotNull(
                        awaitNode(scene, "sync-source-sessions-toggle").config[SemanticsActions.OnClick].action,
                    ).invoke()
                    withTimeout(5_000) { f.panel.state.first { it.sourceSessionsEnabled } }
                    assertTrue(f.runtime.preferences.sourceSessions.global().requested)
                } finally {
                    scene.close()
                }
            }
        }

    @Test
    fun `preference commit failure surfaces error in UI without claiming save succeeded`() = runBlocking<Unit> {
        var failCommit = false
        val defaults = InMemoryPreferenceStore()
        val strings = ConcurrentHashMap<String, Preference<String>>()
        val booleans = ConcurrentHashMap<String, Preference<Boolean>>()
        val longs = ConcurrentHashMap<String, Preference<Long>>()
        val ints = ConcurrentHashMap<String, Preference<Int>>()
        val failingPrefs = object : CommittedPreferenceStore, PreferenceStore by defaults {
            override fun getBoolean(key: String, defaultValue: Boolean) =
                booleans.computeIfAbsent(key) { defaults.getBoolean(key, defaultValue) }
            override fun getLong(key: String, defaultValue: Long) =
                longs.computeIfAbsent(key) { defaults.getLong(key, defaultValue) }
            override fun getInt(key: String, defaultValue: Int) =
                ints.computeIfAbsent(key) { defaults.getInt(key, defaultValue) }
            override fun getString(key: String, defaultValue: String) =
                strings.computeIfAbsent(key) { defaults.getString(key, defaultValue) }
            override fun readStringUnrepaired(key: String): String? =
                getString(key, "").takeIf { it.isSet() }?.get()
            override fun readBooleanUnrepaired(key: String): Boolean? =
                getBoolean(key, false).takeIf { it.isSet() }?.get()
            override fun putCommittedString(key: String, value: String) {
                if (failCommit) throw IOException("simulated disk full")
                getString(key, "").set(value)
            }
        }
        SyncPanelUiFixture(preferenceStore = failingPrefs).use { f ->
            f.connectExistingPlain()
            val scene = ImageComposeScene(width = 900, height = 1400)
            try {
                scene.setContent {
                    MaterialTheme { SyncPanelContent(f.panel, onOpenBrowser = { true }, onCopyCode = {}) }
                }
                f.panel.dispatch(SyncPanelAction.Navigate(SyncPanelPage.SETTINGS))
                withTimeout(5_000) { f.panel.state.first { it.page == SyncPanelPage.SETTINGS && it.loaded } }
                failCommit = true
                val toggle = awaitNode(scene, "sync-source-sessions-toggle")
                requireNotNull(toggle.config[SemanticsActions.OnClick].action).invoke()
                withTimeout(5_000) { f.panel.state.first { it.sourceSessionsPreferenceError } }
                assertNotNull(awaitNode(scene, "sync-source-sessions-pref-error"))
                assertTrue(f.panel.state.value.sourceSessionsEnabled)
            } finally {
                scene.close()
            }
        }
    }

    @Test
    fun `real Compose UI conflict choice and revoke confirmation update real HTTP session and honor alias opt out`() =
        runBlocking<Unit> {
            val authServer = MockWebServer().apply {
                dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        val path = request.target
                        return when {
                            path.startsWith("/login?user=") -> {
                                val user = path.substringAfter("/login?user=")
                                MockResponse.Builder()
                                    .code(200)
                                    .addHeader(
                                        "Set-Cookie",
                                        "sid=tok-$user; Path=/; HttpOnly; SameSite=Lax; Max-Age=3600",
                                    )
                                    .body("ok")
                                    .build()
                            }
                            path == "/protected" -> {
                                val cookie = request.headers["Cookie"].orEmpty()
                                val match = Regex("""(?:^|;\s*)sid=tok-([a-zA-Z0-9_-]+)""").find(cookie)
                                if (match != null) {
                                    MockResponse(code = 200, body = "user:${match.groupValues[1]}")
                                } else {
                                    MockResponse(code = 401, body = "denied")
                                }
                            }
                            else -> MockResponse(code = 404)
                        }
                    }
                }
                start(java.net.InetAddress.getByName("127.0.0.1"), 0)
            }
            try {
                val baseUrl = "http://127.0.0.1:${authServer.port}"
                val jarA = DesktopCookieJar(File(tempDir, "a-cookies.json"))
                val jarB = DesktopCookieJar(File(tempDir, "b-cookies.json"))
                val clientA = managedClient(jarA)
                val clientB = managedClient(jarB)

                val adapterA = SimpleCookieAdapter(jarA, SOURCE_ID, ALIAS_ID, baseUrl)
                val adapterB = SimpleCookieAdapter(jarB, SOURCE_ID, ALIAS_ID, baseUrl)

                SyncPanelUiFixture(
                    sourceSessionExchange = { handlerA ->
                        AuthSourceSessionExchangePort(AuthSessionStore(handlerA), adapterA)
                    },
                ).use { fixA ->
                    fixA.connectExistingPassword("rs06-pass")

                    val driverB = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
                    Database.Schema.create(driverB)
                    val dbB = Database(
                        driverB,
                        History.Adapter(DateColumnAdapter),
                        Mangas.Adapter(StringListColumnAdapter, UpdateStrategyColumnAdapter),
                    )
                    val handlerB = JvmDatabaseHandler(dbB, driverB)
                    val storeB = AuthSessionStore(handlerB)
                    val portB = AuthSourceSessionExchangePort(storeB, adapterB)
                    val bootstrapB = CreatorArchiveLegacyBootstrap(CreatorArchiveLegacyBridge(handlerB))
                    val creatorsB = CreatorRepositoryImpl(
                        handlerB,
                        bootstrap = bootstrapB,
                    )
                    val runtimeB = SyncRuntime(
                        handler = handlerB,
                        bootstrap = bootstrapB,
                        creatorIndexWriter = creatorsB,
                        creatorRepository = creatorsB,
                        sourceAvailable = { true },
                        secureStore = fixA.newMemorySecureStore(),
                        preferenceStore = inMemoryCommittedPrefs(),
                        productionClient = OkHttpClient(),
                        endpoints = fixA.endpoints,
                        sourceSessionExchange = portB,
                    )
                    try {
                        runtimeB.credentials.replace(
                            runtimeB.credentials.read()?.revision,
                            GitHubAccessToken("synthetic-token", null, "bearer", emptySet(), null, null),
                        )
                        val panelB = runtimeB.panel as SyncPanelController
                        panelB.dispatch(SyncPanelAction.Open)
                        panelB.dispatch(SyncPanelAction.BeginSetup)
                        withTimeout(5_000) {
                            panelB.state.first { it.setupStep == SyncSetupStep.UNLOCK && !it.setupBusy }
                        }
                        panelB.dispatch(SyncPanelAction.SubmitPassword("rs06-pass"))
                        withTimeout(10_000) { panelB.state.first { it.setupStep == SyncSetupStep.COMPLETE } }

                        // Log in A=alice and B=bob -> A publishes, B syncs -> B enters CONFLICT!
                        assertEquals(200, httpGet(clientA, "$baseUrl/login?user=alice").first)
                        assertEquals(200, httpGet(clientB, "$baseUrl/login?user=bob").first)
                        assertEquals(
                            SyncRunStatus.SUCCESS,
                            fixA.runtime.coordinator.synchronize(SyncTrigger.MANUAL).status,
                        )
                        assertEquals(
                            SyncRunStatus.SUCCESS,
                            runtimeB.coordinator.synchronize(SyncTrigger.MANUAL).status,
                        )
                        assertEquals(AuthScopeDeliveryState.CONFLICT, portB.scopeStates.value[SOURCE_ID]?.deliveryState)
                        assertEquals(200 to "user:bob", httpGet(clientB, "$baseUrl/protected"))

                        // Mount real SyncPanelContent for Peer B on Settings page!
                        val scene = ImageComposeScene(width = 900, height = 1600)
                        try {
                            scene.setContent {
                                MaterialTheme { SyncPanelContent(panelB, onOpenBrowser = { true }, onCopyCode = {}) }
                            }
                            panelB.dispatch(SyncPanelAction.Navigate(SyncPanelPage.SETTINGS))
                            withTimeout(5_000) {
                                panelB.state.first {
                                    it.page == SyncPanelPage.SETTINGS &&
                                        it.sourceSessionsStates.any { s ->
                                            s.sourceId == SOURCE_ID &&
                                                s.deliveryState == AuthScopeDeliveryState.CONFLICT
                                        }
                                }
                            }

                            val remoteRecordId = panelB.state.value.sourceSessionsStates
                                .first { it.sourceId == SOURCE_ID }
                                .conflictOptions.first().recordId

                            // Real UI click on "Use remote session" -> HTTP immediately switches from bob to alice!
                            val useRemoteBtn = awaitNode(scene, "sync-session-use-remote-$SOURCE_ID-$remoteRecordId")
                            requireNotNull(useRemoteBtn.config[SemanticsActions.OnClick].action).invoke()
                            withTimeout(10_000) {
                                panelB.state.first {
                                    it.sourceSessionsStates.any { s ->
                                        s.sourceId == SOURCE_ID && s.deliveryState == AuthScopeDeliveryState.APPLIED
                                    }
                                }
                            }
                            assertEquals(200 to "user:alice", httpGet(clientB, "$baseUrl/protected"))

                            // Real UI click on cross-device revoke -> opens dialog -> cancel keeps session!
                            val revokeBtn = awaitNode(scene, "sync-session-revoke-$SOURCE_ID")
                            requireNotNull(revokeBtn.config[SemanticsActions.OnClick].action).invoke()
                            val cancelBtn = awaitNode(scene, "sync-session-revoke-cancel")
                            requireNotNull(cancelBtn.config[SemanticsActions.OnClick].action).invoke()
                            scene.render()
                            assertEquals(200 to "user:alice", httpGet(clientB, "$baseUrl/protected"))

                            // Click revoke again -> confirm -> real HTTP drops 200 -> 401 and state becomes REVOKED!
                            requireNotNull(
                                awaitNode(
                                    scene,
                                    "sync-session-revoke-$SOURCE_ID",
                                ).config[SemanticsActions.OnClick].action,
                            ).invoke()
                            val confirmBtn = awaitNode(scene, "sync-session-revoke-confirm")
                            requireNotNull(confirmBtn.config[SemanticsActions.OnClick].action).invoke()
                            withTimeout(10_000) {
                                panelB.state.first {
                                    it.sourceSessionsStates.any { s ->
                                        s.sourceId == SOURCE_ID && s.deliveryState == AuthScopeDeliveryState.REVOKED
                                    }
                                }
                            }
                            assertEquals(401, httpGet(clientB, "$baseUrl/protected").first)

                            // Sharing alias opt-out blocks subsequent publish & apply on that shared host!
                            val connB = requireNotNull(runtimeB.connection())
                            runtimeB.preferences.sourceSessions.setSource(
                                SourceSessionPreferences.SourceKey(
                                    connB.spaceId,
                                    connB.generation,
                                    ALIAS_ID,
                                    "builtin.source",
                                    BUILTIN_SIGNER,
                                ),
                                false,
                            )
                            assertEquals(200, httpGet(clientA, "$baseUrl/login?user=carol").first)
                            assertEquals(
                                SyncRunStatus.SUCCESS,
                                fixA.runtime.coordinator.synchronize(SyncTrigger.MANUAL).status,
                            )
                            assertEquals(
                                SyncRunStatus.SUCCESS,
                                runtimeB.coordinator.synchronize(SyncTrigger.MANUAL).status,
                            )
                            assertEquals(
                                401,
                                httpGet(clientB, "$baseUrl/protected").first,
                                "Turning off a sharing alias source must block remote session apply",
                            )
                        } finally {
                            scene.close()
                        }
                    } finally {
                        runtimeB.stopPanel()
                        handlerB.close()
                    }
                }
            } finally {
                authServer.close()
            }
        }

    private fun inMemoryCommittedPrefs(): PreferenceStore {
        val defaults = InMemoryPreferenceStore()
        val strings = ConcurrentHashMap<String, Preference<String>>()
        val booleans = ConcurrentHashMap<String, Preference<Boolean>>()
        val longs = ConcurrentHashMap<String, Preference<Long>>()
        val ints = ConcurrentHashMap<String, Preference<Int>>()
        return object : CommittedPreferenceStore, PreferenceStore by defaults {
            override fun getBoolean(key: String, defaultValue: Boolean) =
                booleans.computeIfAbsent(key) { defaults.getBoolean(key, defaultValue) }
            override fun getLong(key: String, defaultValue: Long) =
                longs.computeIfAbsent(key) { defaults.getLong(key, defaultValue) }
            override fun getInt(key: String, defaultValue: Int) =
                ints.computeIfAbsent(key) { defaults.getInt(key, defaultValue) }
            override fun getString(key: String, defaultValue: String) =
                strings.computeIfAbsent(key) { defaults.getString(key, defaultValue) }
            override fun readStringUnrepaired(key: String): String? =
                getString(key, "").takeIf { it.isSet() }?.get()
            override fun readBooleanUnrepaired(key: String): Boolean? =
                getBoolean(key, false).takeIf { it.isSet() }?.get()
            override fun putCommittedString(key: String, value: String) = getString(key, "").set(value)
        }
    }

    private fun managedClient(jar: DesktopCookieJar): OkHttpClient {
        val obs = DesktopCookieHttpObservation(jar)
        return OkHttpClient.Builder()
            .cookieJar(obs.cookieJar)
            .addInterceptor(obs.bindingInterceptor)
            .addNetworkInterceptor(obs.networkInterceptor)
            .build()
    }

    private fun httpGet(client: OkHttpClient, url: String): Pair<Int, String> =
        client.newCall(Request.Builder().url(url).build()).execute().use { it.code to it.body.string() }

    private suspend fun awaitNode(scene: ImageComposeScene, tag: String): SemanticsNode {
        return withTimeout(5_000) {
            while (true) {
                scene.render()
                val found = findNode(scene, tag)
                if (found != null) return@withTimeout found
                yield()
            }
            error("unreachable")
        }
    }

    private fun findNode(scene: ImageComposeScene, tag: String): SemanticsNode? {
        fun walk(node: SemanticsNode): SemanticsNode? {
            if (node.config.getOrNull(SemanticsProperties.TestTag) == tag) return node
            for (child in node.children) {
                walk(child)?.let { return it }
            }
            return null
        }
        return scene.semanticsOwners.firstNotNullOfOrNull { walk(it.rootSemanticsNode) }
    }

    private fun <T> androidx.compose.ui.semantics.SemanticsConfiguration.getOrNull(
        key: androidx.compose.ui.semantics.SemanticsPropertyKey<T>,
    ): T? = if (contains(key)) get(key) else null

    private class SimpleCookieAdapter(
        private val cookieJar: DesktopCookieJar,
        private val sourceId: Long,
        private val aliasId: Long,
        private val baseUrl: String,
    ) : SourceSessionPlatformAdapter {
        override val supportsHotApply: Boolean = true

        override fun isCandidateCurrent(candidate: SourceSessionExchangeCandidate): Boolean =
            candidates("", 0).any {
                it.scope.source == candidate.scope.source &&
                    it.scope.adapter == candidate.scope.adapter
            }

        override fun candidates(spaceId: String, generation: Long): List<SourceSessionExchangeCandidate> {
            val url = baseUrl.toHttpUrl()
            val host = SourceSessionMerge.canonicalCookieDomain(url.host)!!
            val origin = SourceSessionScope.canonicalOrigin("${url.scheme}://${url.host}:${url.port}")!!
            val primary = SourceSessionSourceIdentity(sourceId, "builtin.source", BUILTIN_SIGNER)
            val alias = SourceSessionSourceIdentity(aliasId, "builtin.source", BUILTIN_SIGNER)
            val snapshot = cookieJar.snapshot(CookieScope(id = "host:$host", allowedHosts = setOf(host)))
            val metadata = listOf(
                SourceSessionMaterialMetadata(
                    id = "declared-persistent-cookie:$host",
                    kind = SourceSessionMaterialKind.PERSISTENT_COOKIE,
                    origin = origin,
                    key = "*",
                    attributesComplete = true,
                    firstParty = true,
                    sameSiteKnown = true,
                    partitionKnown = true,
                    partitioned = false,
                    declared = true,
                ),
            )
            return listOf(
                SourceSessionExchangeCandidate(
                    scope = SourceSessionScope(
                        source = primary,
                        adapter = SourceSessionAdapterIdentity("cookie.host.v1", 1),
                        origins = setOf(origin),
                        sharingSources = setOf(primary, alias),
                        sharingComplete = true,
                        account = SourceSessionAccountIdentity.Unknown,
                        localEpoch = snapshot.epoch,
                    ),
                    trustedSources = setOf(primary, alias),
                    adapterSupported = true,
                    catalogRevision = "${snapshot.epoch}:${snapshot.revision}:2",
                    materials = metadata,
                    declaration = SourceSessionPortabilityDeclaration(allowSeparatedGroup = false),
                ),
            )
        }

        override suspend fun capture(candidate: SourceSessionExchangeCandidate): PlatformSessionCapture {
            val host = candidate.scope.origins.single().toHttpUrl().host
            val snapshot = cookieJar.snapshot(CookieScope(id = "host:$host", allowedHosts = setOf(host)))
            return PlatformSessionCapture(
                canonicalScopeKey = canonicalScopeKey(candidate),
                host = host,
                account = candidate.scope.account,
                localOperationGeneration = snapshot.revision,
                explicitDelete = false,
                cookies = snapshot.cookies.filter {
                    it.hostOnly && it.expiresAt != null &&
                        it.partitionKnowledge == CookiePartitionKnowledge.UNPARTITIONED
                },
                rawPreimageCookies = snapshot.cookies,
            )
        }

        override suspend fun isLocalGenerationCurrent(
            candidate: SourceSessionExchangeCandidate,
            expectedGen: Long,
        ): Boolean {
            val host = candidate.scope.origins.single().toHttpUrl().host
            return cookieJar.snapshot(CookieScope(id = "host:$host", allowedHosts = setOf(host))).revision ==
                expectedGen
        }

        override suspend fun apply(
            candidate: SourceSessionExchangeCandidate,
            cookies: List<SessionCookie>,
            expectedPreimage: List<SessionCookie>,
            clearScope: Boolean,
            extraMaterials: List<AuthMaterialItem>,
        ): PlatformSessionApplyOutcome {
            val host = candidate.scope.origins.single().toHttpUrl().host
            val scope = CookieScope(id = "host:$host", allowedHosts = setOf(host))
            val current = cookieJar.snapshot(scope)
            if (current.cookies != expectedPreimage) return PlatformSessionApplyOutcome.LocalNewerOrConflict
            val merged = CookieMergeResult.Merged(
                cookies = if (clearScope) emptyList() else cookies,
                expectedRevision = current.revision,
                epoch = current.epoch,
                delta = CookieDelta(emptyList()),
            )
            return when (val res = cookieJar.compareAndSet(scope, merged, CookieMutationOrigin.Remote)) {
                is CookieCommitResult.Committed -> PlatformSessionApplyOutcome.Applied(
                    operationId = "ui-${UUID.randomUUID()}",
                    localOperationGeneration = res.snapshot.revision,
                )
                CookieCommitResult.Stale,
                is CookieCommitResult.Conflict,
                -> PlatformSessionApplyOutcome.LocalNewerOrConflict
                is CookieCommitResult.Rejected -> PlatformSessionApplyOutcome.NeedsAdapter
                CookieCommitResult.PersistenceFailure -> PlatformSessionApplyOutcome.Failed("persist failed")
            }
        }
    }

    private companion object {
        const val SOURCE_ID = 6001L
        const val ALIAS_ID = 6002L
        const val BUILTIN_SIGNER = "0000000000000000000000000000000000000000000000000000000000000000"
    }
}
