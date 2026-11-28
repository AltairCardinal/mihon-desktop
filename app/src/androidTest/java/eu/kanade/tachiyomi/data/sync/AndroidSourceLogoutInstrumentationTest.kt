package eu.kanade.tachiyomi.data.sync

import android.content.Intent
import android.view.View
import android.webkit.CookieManager
import android.widget.FrameLayout
import androidx.preference.Preference
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import eu.kanade.tachiyomi.extension.ExtensionManager
import eu.kanade.tachiyomi.extension.util.ExtensionLoader
import eu.kanade.tachiyomi.network.AndroidCookieChangeOrigin
import eu.kanade.tachiyomi.network.AndroidCookieChanges
import eu.kanade.tachiyomi.network.AndroidCookieSessionStatus
import eu.kanade.tachiyomi.network.CookieKey
import eu.kanade.tachiyomi.network.CookieScope
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.source.online.HttpSource
import eu.kanade.tachiyomi.ui.browse.extension.details.SourcePreferencesFragment
import eu.kanade.tachiyomi.ui.main.MainActivity
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import mihon.data.sync.crypto.SyncSpaceCrypto
import mihon.data.sync.runtime.SyncPanelAction
import mihon.data.sync.runtime.SyncRuntime
import mihon.data.sync.runtime.prepareSourceLogout
import mihon.data.sync.session.AuthOutboxStatus
import mihon.data.sync.session.AuthSessionStore
import mihon.data.sync.session.AuthSourceSessionExchangePort
import mihon.data.sync.session.SourceSessionPlatformAdapter
import mihon.domain.sync.auth.GitHubAccessToken
import mihon.domain.sync.auth.GitHubAuthEndpoints
import mihon.domain.sync.crypto.SyncSpaceDescriptorCodec
import mihon.domain.sync.security.SyncSecureStore
import mihon.domain.sync.session.AuthMaterialItem
import mihon.domain.sync.session.AuthMaterialKind
import mihon.domain.sync.session.AuthRecordKind
import mihon.domain.sync.session.AuthSessionCryptoCodec
import mihon.domain.sync.session.AuthSessionRecord
import mihon.domain.sync.session.SourceSessionAccountIdentity
import mihon.domain.sync.session.SourceSessionCookieContract
import mihon.domain.sync.session.SourceSessionCookieContracts
import mihon.domain.sync.session.SourceSessionLogoutContract
import mihon.domain.sync.session.SourceSessionLogoutContracts
import mihon.domain.sync.transport.SyncRepository
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.Request
import okio.ByteString.Companion.toByteString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.i18n.session.SourceSessionMR
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.addFactory
import uy.kohesive.injekt.api.addSingleton
import uy.kohesive.injekt.api.get
import java.io.File
import java.net.InetAddress
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Isolated signed extension, native cookie authority, real settings fragment and durable outbox. */
class AndroidSourceLogoutInstrumentationTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val network get() = Injekt.get<NetworkHelper>()

    @Before
    fun isolatedOnly() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("b2LogoutFixture") == "enabled")
        check(context.packageName == "app.mihon.desktop.fork.dev")
    }

    @Test
    fun exactNativeJarExpiryIsReportedAsVerifiedDelete() = runBlocking<Unit> {
        val ready = withTimeoutOrNull(15_000) {
            while (network.sessions.status != AndroidCookieSessionStatus.Ready) delay(25)
            true
        }
        assertTrue("Cookie authority must be ready", ready == true)
        val server = MockWebServer()
        server.enqueue(
            MockResponse.Builder().code(204)
                .addHeader("Set-Cookie", "sid=fixture-bob; Path=/; HttpOnly; Max-Age=3600").build(),
        )
        server.enqueue(
            MockResponse.Builder().code(204)
                .addHeader("Set-Cookie", "sid=; Path=/; HttpOnly; Max-Age=0").build(),
        )
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        try {
            val url = server.url("/")
            network.client.newCall(Request.Builder().url(url).build()).execute().close()
            assertTrue(CookieManager.getInstance().getCookie(url.toString()).orEmpty().contains("sid=fixture-bob"))
            val watch = requireNotNull(
                AndroidCookieChanges.watch(
                    CookieScope("logout-fixture-native-expiry", setOf(url.host)),
                    CookieKey("sid", url.host, "/"),
                    url,
                ),
            )
            try {
                network.client.newCall(Request.Builder().url(url).build()).execute().close()
                assertTrue(
                    "Native authority must confirm deletion",
                    CookieManager.getInstance().getCookie(url.toString()).isNullOrEmpty(),
                )
                val batch = AndroidCookieChanges.events(watch)
                assertTrue("Observation history must remain complete", !batch.rescanRequired)
                val event = batch.events.single()
                assertEquals(AndroidCookieChangeOrigin.JarWrite, event.origin)
                assertTrue("Exact HTTP cookie deletion must be verified in its JarWrite", event.explicitDelete)
                assertNotNull(AndroidCookieChanges.hostOperationGeneration(url.host))
            } finally {
                AndroidCookieChanges.close(watch)
            }
        } finally {
            server.close()
        }
    }

    @Test
    fun confirmedSiteLogoutQueuesRevokeAndCancelDoesNothing() = runBlocking { exerciseLogout("confirm") }

    @Test
    fun rejectedSiteLogoutKeepsCookieAndDoesNotQueueRevoke() = runBlocking { exerciseLogout("reject") }

    @Test
    fun localClearDoesNotQueueRevoke() = runBlocking { exerciseLogout("local-clear") }

    @Test
    fun unconfirmedHttpExpiryDoesNotQueueRevoke() = runBlocking { exerciseLogout("expiry") }

    private suspend fun exerciseLogout(mode: String) {
        val ready = withTimeoutOrNull(15_000) {
            while (network.sessions.status != AndroidCookieSessionStatus.Ready) delay(25)
            true
        }
        assertTrue("Cookie authority must be ready", ready == true)
        val apk = File(requireNotNull(context.externalCacheDir), "fixtures.sourcesession.apk")
        assertTrue(apk.isFile)
        assertEquals(APK_SHA, MessageDigest.getInstance("SHA-256").digest(apk.readBytes()).toByteString().hex())
        val site = MockWebServer()
        site.start(InetAddress.getByName("127.0.0.1"), 0)
        try {
            val origin = "http://127.0.0.1:${site.port}"
            System.setProperty("mihon.fixture.source-session.base-url", origin)
            val sources = Injekt.get<SourceManager>()
            val extensions = Injekt.get<ExtensionManager>()
            assertNotNull(
                "The extension manager must initialize before fixture installation",
                withTimeoutOrNull(15_000) { extensions.isInitialized.first { it } },
            )
            assertNotNull(
                "The extension registry must initialize before fixture installation",
                withTimeoutOrNull(15_000) { sources.isInitialized.first { it } },
            )
            assertTrue(ExtensionLoader.installPrivateExtensionFile(context, apk))
            val installedOrUntrusted = withTimeoutOrNull(15_000) {
                while (extensions.installedExtensionsFlow.value.none { it.pkgName == PACKAGE } &&
                    extensions.untrustedExtensionsFlow.value.none { it.pkgName == PACKAGE }
                ) {
                    delay(25)
                }
                true
            }
            assertTrue("The extension manager must observe the installed archive", installedOrUntrusted == true)
            extensions.untrustedExtensionsFlow.value.singleOrNull { it.pkgName == PACKAGE }?.let {
                assertEquals(1L, it.versionCode)
                assertEquals(SIGNER, it.signatureHash.lowercase())
                extensions.trust(it)
            }
            val source = withTimeoutOrNull(15_000) {
                var found: HttpSource? = null
                while (found == null) {
                    val loaded = sources.get(SOURCE_ID) as? HttpSource
                    if (loaded != null && extensions.sourceSessionTrust(loaded).trusted) found = loaded else delay(25)
                }
                requireNotNull(found)
            } ?: error(
                "Signed source was not registered after private installation: " +
                    "installed=${extensions.installedExtensionsFlow.value.map { it.pkgName }}, " +
                    "untrusted=${extensions.untrustedExtensionsFlow.value.map { it.pkgName }}, " +
                    "failed=${extensions.loadFailures.value.keys}, " +
                    "sourcePresent=${sources.get(SOURCE_ID) != null}",
            )
            assertEquals(SIGNER, extensions.sourceSessionTrust(source).identity.signerSha256)
            val api = MockWebServer()
            val logoutCalls = AtomicInteger()
            site.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.target) {
                    "/login" -> MockResponse.Builder().code(204)
                        .addHeader(
                            "Set-Cookie",
                            "sid=fixture-alice; Path=/; HttpOnly; SameSite=Lax; Max-Age=3600",
                        ).build()
                    "/logout" -> {
                        logoutCalls.incrementAndGet()
                        if (mode != "reject" && request.method == "POST" &&
                            request.headers["Cookie"].orEmpty().contains("sid=fixture-alice")
                        ) {
                            MockResponse.Builder().code(204)
                                .addHeader("Set-Cookie", "sid=; Path=/; HttpOnly; SameSite=Lax; Max-Age=0").build()
                        } else {
                            MockResponse(code = 401)
                        }
                    }
                    "/expire" -> MockResponse.Builder().code(204)
                        .addHeader("Set-Cookie", "sid=; Path=/; HttpOnly; Max-Age=0").build()
                    else -> MockResponse(code = 404)
                }
            }
            api.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    if (request.target ==
                        "/user"
                    ) {
                        MockResponse(code = 200, body = """{"id":900000001,"login":"fixture-owner"}""")
                    } else {
                        MockResponse(code = 404)
                    }
            }
            api.start(InetAddress.getByName("127.0.0.1"), 0)
            val cookieContract = SourceSessionCookieContract(
                "logout-fixture-sid",
                1,
                PACKAGE,
                SIGNER,
                setOf(SOURCE_ID),
                origin,
                setOf(CookieKey("sid", "127.0.0.1", "/")),
            )
            val contract = SourceSessionLogoutContract(cookieContract, "/logout")
            val registry = SourceSessionLogoutContracts(listOf(contract))
            val adapter = AndroidSourceSessionPlatformAdapter(
                cookieJar = network.cookieJar,
                sourceProvider = sources::getOnlineSources,
                trustResolver = extensions::sourceSessionTrust,
                contracts = SourceSessionCookieContracts(listOf(cookieContract)),
                logoutContracts = registry,
            )
            val store = Injekt.get<AuthSessionStore>()
            val secure = Injekt.get<SyncSecureStore>()
            val apiOrigin = "http://127.0.0.1:${api.port}"
            val runtime = SyncRuntime(
                handler = Injekt.get(), bootstrap = Injekt.get(), creatorIndexWriter = Injekt.get(),
                creatorRepository = Injekt.get(), sourceAvailable = { sources.get(it) != null },
                secureStore = secure, preferenceStore = Injekt.get(), productionClient = network.client,
                endpoints = GitHubAuthEndpoints("$apiOrigin/device", "$apiOrigin/token", apiOrigin),
                sourceSessionExchange = AuthSourceSessionExchangePort(store, adapter),
            )
            val oldRuntime = Injekt.get<SyncRuntime>()
            val oldAdapter = Injekt.get<SourceSessionPlatformAdapter>()
            val oldRegistry = runCatching { Injekt.get<SourceSessionLogoutContracts>() }
                .getOrDefault(SourceSessionLogoutContracts())
            try {
                Injekt.addFactory<SyncRuntime> { runtime }
                Injekt.addFactory<SourceSessionPlatformAdapter> { adapter }
                Injekt.addFactory<SourceSessionLogoutContracts> { registry }
                runtime.preferences.startup.set(false)
                runtime.preferences.setInterval(0)
                runtime.preferences.sourceSessions.setGlobal(true)
                val material = SyncSpaceCrypto.create(SPACE, 1, "fixture-password")
                val encoded = buildJsonObject {
                    put("version", 2)
                    put("accountId", 900000001L)
                    put("accountLogin", "fixture-owner")
                    put("repositoryId", 900000002L)
                    put("owner", REPOSITORY.owner)
                    put("repository", REPOSITORY.name)
                    put("branch", REPOSITORY.branch)
                    put(
                        "material",
                        buildJsonObject {
                            put("descriptor", SyncSpaceDescriptorCodec.encode(material.descriptor).decodeToString())
                            put("keyHex", requireNotNull(material.secret).bytes.toByteString().hex())
                        },
                    )
                    put("actorId", ACTOR)
                    put("epoch", 1)
                }.toString()
                val key = "space-" + MessageDigest.getInstance("SHA-256")
                    .digest("1:$SPACE".encodeToByteArray()).toByteString().hex()
                assertTrue(secure.compareAndSet(key, null, encoded))
                val baseline = runtime.baseline.connectAndImport(SPACE, 1, REPOSITORY, ACTOR, 1)
                assertEquals(0L, runtime.baseline.process(baseline).remaining)
                runtime.credentials.replace(
                    runtime.credentials.read()?.revision,
                    GitHubAccessToken("fixture-token", null, "bearer", emptySet(), null, null),
                )
                assertNotNull(
                    "Fixture account must pass the real /user authorization",
                    runtime.activeAuthExchangeContext(),
                )
                assertEquals(
                    204,
                    source.client.newCall(Request.Builder().url("$origin/login").build()).execute().use {
                        it.code
                    },
                )
                val candidate = adapter.candidates(SPACE, 1).single { it.scope.source.sourceId == SOURCE_ID }
                val capture = requireNotNull(adapter.capture(candidate))
                val cookie = capture.cookies.single()
                val scope = adapter.canonicalScopeKey(candidate)
                val opaque = AuthSessionCryptoCodec.opaqueScopeId(
                    AuthSessionCryptoCodec.deriveSubkeys(material).namingKey,
                    scope,
                )
                val record = AuthSessionRecord(
                    recordId = "published-alice", opaqueScopeId = opaque, scopeId = scope,
                    adapterId = candidate.scope.adapter.id, adapterVersion = candidate.scope.adapter.version,
                    accountIdentity = SourceSessionAccountIdentity.Unknown, loginEpoch = "alice-epoch",
                    actorId = ACTOR, seq = 1, parentRefs = emptyList(), kind = AuthRecordKind.SESSION,
                    materials = listOf(
                        AuthMaterialItem(
                            kind = AuthMaterialKind.PERSISTENT_COOKIE,
                            name = cookie.name, value = cookie.value, domain = cookie.canonicalDomain,
                            hostOnly = cookie.hostOnly, path = cookie.path, expiresAtMillis = cookie.expiresAt,
                            secure = cookie.secure, httpOnly = cookie.httpOnly, sameSite = cookie.sameSite.name,
                        ),
                    ),
                )
                store.enqueueOutbox(material, record)
                store.markOutboxStatus(SPACE, 1, opaque, record.recordId, AuthOutboxStatus.PUBLISHED)
                runtime.panel.dispatch(SyncPanelAction.Open)
                assertSame("The settings runtime must be the fixture runtime", runtime, Injekt.get<SyncRuntime>())
                assertSame(
                    "The settings adapter must be the fixture adapter",
                    adapter,
                    Injekt.get<SourceSessionPlatformAdapter>(),
                )
                assertNotNull(
                    "The declared candidate must expose its logout contract",
                    adapter.logoutContract(candidate),
                )
                assertEquals("password", runtime.connection()?.protectionMode)
                ActivityScenario.launch<MainActivity>(Intent(context, MainActivity::class.java)).use { scenario ->
                    val fragment = AtomicReference<SourcePreferencesFragment>()
                    scenario.onActivity { activity ->
                        val container = FrameLayout(activity).apply { id = View.generateViewId() }
                        activity.addContentView(container, FrameLayout.LayoutParams(-1, -1))
                        SourcePreferencesFragment.getInstance(SOURCE_ID).also {
                            activity.supportFragmentManager.beginTransaction().replace(container.id, it).commitNow()
                            fragment.set(it)
                        }
                    }
                    val logout = AtomicReference<Preference>()
                    if (mode == "local-clear" || mode == "expiry") {
                        if (mode == "local-clear") {
                            scenario.onActivity {
                                val clear = fragment.get().preferenceScreen.findPreference<Preference>(
                                    "mihon_host_source_session_local_clear_$SOURCE_ID",
                                )
                                assertNotNull("Host local clear must exist", clear)
                                clear!!.performClick()
                            }
                        } else {
                            assertEquals(
                                204,
                                source.client.newCall(Request.Builder().url("$origin/expire").build()).execute().use {
                                    it.code
                                },
                            )
                        }
                        withTimeout(15_000) {
                            while (CookieManager.getInstance().getCookie(origin).orEmpty().contains("sid=")) delay(25)
                        }
                        assertTrue(
                            "Unconfirmed deletion must not issue a logout ticket",
                            runtime.prepareSourceLogout(
                                candidate,
                                kotlinx.coroutines.currentCoroutineContext().job,
                            ) == null,
                        )
                        assertTrue(
                            "Unconfirmed deletion must not enqueue a revoke",
                            store.queuedOutbox(SPACE, 1).isEmpty(),
                        )
                        assertEquals(0, logoutCalls.get())
                        return@use
                    }
                    val shown = withTimeoutOrNull(15_000) {
                        while (logout.get() == null) {
                            scenario.onActivity {
                                logout.set(
                                    fragment.get().preferenceScreen.findPreference(
                                        "mihon_host_source_session_logout_$SOURCE_ID",
                                    ),
                                )
                            }
                            if (logout.get() == null) delay(25)
                        }
                        true
                    }
                    assertTrue("Host settings must expose declared site logout", shown == true)
                    scenario.onActivity { logout.get().performClick() }
                    clickDialogButton(tachiyomi.i18n.MR.strings.action_cancel.getString(context))
                    assertEquals(0, logoutCalls.get())
                    assertTrue(store.queuedOutbox(SPACE, 1).isEmpty())
                    scenario.onActivity { logout.get().performClick() }
                    clickDialogButton(SourceSessionMR.strings.source_session_site_logout_action.getString(context))
                    if (mode == "reject") {
                        withTimeout(15_000) {
                            while (true) {
                                val summary = AtomicReference<CharSequence?>()
                                scenario.onActivity { summary.set(logout.get().summary) }
                                if (summary.get()?.toString() ==
                                    SourceSessionMR.strings.source_session_site_logout_failed.getString(context)
                                ) {
                                    break
                                }
                                delay(25)
                            }
                        }
                        assertEquals(1, logoutCalls.get())
                        assertTrue(store.queuedOutbox(SPACE, 1).isEmpty())
                        assertTrue(
                            CookieManager.getInstance().getCookie(origin).orEmpty().contains("sid=fixture-alice"),
                        )
                        return@use
                    }
                    withTimeout(15_000) {
                        while (store.queuedOutbox(SPACE, 1).none { it.kind == AuthRecordKind.REVOKE }) delay(25)
                    }
                    assertEquals(1, logoutCalls.get())
                    val queued = store.queuedOutbox(SPACE, 1).single { it.kind == AuthRecordKind.REVOKE }
                    val decoded = AuthSessionCryptoCodec.decrypt(
                        mihon.data.sync.crypto.SyncAeadEngineFactory.create(),
                        material,
                        AuthSessionCryptoCodec.decodeWireEnvelope(queued.wireEnvelope),
                    )
                    assertEquals(setOf("alice-epoch"), decoded.revokedEpochs)
                }
            } finally {
                Injekt.addSingleton(oldRuntime)
                Injekt.addSingleton(oldAdapter)
                Injekt.addSingleton(oldRegistry)
                runtime.stopPanel()
                api.close()
            }
        } finally {
            System.clearProperty("mihon.fixture.source-session.base-url")
            site.close()
        }
    }

    private suspend fun clickDialogButton(label: String) = withTimeout(15_000) {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        var clicked = false
        while (!clicked) {
            val node = automation.rootInActiveWindow?.findAccessibilityNodeInfosByText(label)
                ?.singleOrNull { it.text?.toString() == label && it.isClickable }
            clicked = node?.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK) == true
            if (!clicked) delay(25)
        }
    }

    private companion object {
        const val SOURCE_ID = 7771L
        const val PACKAGE = "fixtures.sourcesession"
        const val SIGNER = "e2f03132f725eb282359e6c157a7663e1f79f99095bc9b1dcda7867c19b7fe48"
        const val APK_SHA = "38795b8d926fa0cf24a0fd20023b4f35b6279d072b041fb770d94dc206f2f36f"
        const val SPACE = "b2-android-logout-fixture"
        const val ACTOR = "android-logout-actor"
        val REPOSITORY = SyncRepository("fixture-owner", "private-sync", "mihon-sync")
    }
}
