package eu.kanade.tachiyomi.data.sync

import android.os.Process
import android.webkit.CookieManager
import androidx.test.platform.app.InstrumentationRegistry
import eu.kanade.tachiyomi.network.AndroidCookieSessionStatus
import eu.kanade.tachiyomi.network.AndroidCookieSessions
import eu.kanade.tachiyomi.network.CookieKey
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import mihon.data.sync.crypto.SyncAeadEngineFactory
import mihon.data.sync.crypto.SyncSpaceCrypto
import mihon.data.sync.runtime.SyncRuntime
import mihon.data.sync.session.AuthInboxStatus
import mihon.data.sync.session.AuthScopeDeliveryState
import mihon.data.sync.session.AuthSessionStore
import mihon.data.sync.session.AuthSourceSessionExchangePort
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
import mihon.domain.sync.transport.SyncRepository
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.Request
import okhttp3.Response
import okio.ByteString.Companion.toByteString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.security.MessageDigest

/** Run prepare and recover separately in the isolated dev app, preserving its database and Keystore. */
class AndroidColdInboxSchedulerInstrumentationTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val network get() = Injekt.get<NetworkHelper>()
    private val store get() = Injekt.get<AuthSessionStore>()
    private val secure get() = Injekt.get<SyncSecureStore>()
    private val receipts get() = context.getSharedPreferences("b2-cold-scheduler", 0)
    private val mode get() = InstrumentationRegistry.getArguments().getString("b2ColdMode") ?: "normal"

    @Before
    fun requireIsolatedFixture() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("b2ColdFixture") == "enabled")
        check(context.packageName == "app.mihon.desktop.fork.dev")
        check(mode in setOf("normal", "newer", "disabled"))
    }

    @Test
    fun preparePersistedInbox() = runBlocking<Unit> {
        awaitReady()
        val material = SyncSpaceCrypto.create(SPACE, 1, PASSWORD)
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
        assertTrue(secure.compareAndSet(connectionKey(), null, encoded))
        val adapter = adapter()
        val runtime = runtime(adapter)
        try {
            runtime.preferences.startup.set(false)
            runtime.preferences.setInterval(0)
            val initial = runtime.baseline.connectAndImport(SPACE, 1, REPOSITORY, ACTOR, 1)
            assertEquals(0L, runtime.baseline.process(initial).remaining)
            val candidate = adapter.candidates(SPACE, 1).single()
            val scope = adapter.canonicalScopeKey(candidate)
            val namingKey = AuthSessionCryptoCodec.deriveSubkeys(material).namingKey
            val opaque = AuthSessionCryptoCodec.opaqueScopeId(namingKey, scope)
            val record = AuthSessionRecord(
                recordId = "cold-alice", opaqueScopeId = opaque, scopeId = scope,
                adapterId = candidate.scope.adapter.id, adapterVersion = candidate.scope.adapter.version,
                accountIdentity = SourceSessionAccountIdentity.Unknown, loginEpoch = "peer-alice",
                actorId = "peer", seq = 1, parentRefs = emptyList(), kind = AuthRecordKind.SESSION,
                materials = listOf(
                    AuthMaterialItem(
                        kind = AuthMaterialKind.PERSISTENT_COOKIE, name = "sid", value = "tok-alice",
                        domain = "127.0.0.1", hostOnly = true, path = "/", httpOnly = true,
                        expiresAtMillis = ((System.currentTimeMillis() + 3_600_000) / 1000) * 1000,
                        sameSite = "LAX",
                    ),
                ),
            )
            val wire = AuthSessionCryptoCodec.encodeWireEnvelope(
                AuthSessionCryptoCodec.encrypt(SyncAeadEngineFactory.create(), material, record),
            )
            store.ingestInbox(material, wire)
            store.recordApplyOutcome(SPACE, 1, opaque, record.recordId, AuthInboxStatus.NEEDS_RESTART)
            if (mode == "newer") {
                val server = MockWebServer()
                server.enqueue(
                    MockResponse.Builder()
                        .code(200)
                        .addHeader("Set-Cookie", "sid=tok-bob; Path=/; HttpOnly; SameSite=Lax; Max-Age=3600")
                        .build(),
                )
                server.start(java.net.InetAddress.getByName("127.0.0.1"), 0)
                try {
                    val result = network.client.newCall(
                        Request.Builder().url("http://127.0.0.1:${server.port}/login").build(),
                    ).execute().use { it.code }
                    assertEquals(200, result)
                    val native = CookieManager.getInstance()
                    native.flush()
                    assertTrue(
                        "Bob must be readable in the preparing process after flush",
                        native.getCookie("http://127.0.0.1/").orEmpty().contains("sid=tok-bob"),
                    )
                } finally {
                    server.close()
                }
            }
            if (mode == "disabled") runtime.preferences.sourceSessions.setGlobal(false)
            assertTrue(receipts.edit().putInt("pid", Process.myPid()).putString("mode", mode).commit())
        } finally {
            runtime.stopPanel()
        }
    }

    @Test
    fun recoverThroughForegroundScheduler() = runBlocking<Unit> {
        awaitReady()
        assertNotEquals(receipts.getInt("pid", -1), Process.myPid())
        assertEquals(receipts.getString("mode", null), mode)
        if (mode == "newer") {
            assertTrue(
                "Bob must survive process restart before scheduler recovery",
                CookieManager.getInstance().getCookie("http://127.0.0.1/").orEmpty().contains("sid=tok-bob"),
            )
        }
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val cookie = request.headers["Cookie"].orEmpty()
                return when {
                    "sid=tok-alice" in cookie -> MockResponse(code = 200, body = "user:alice")
                    "sid=tok-bob" in cookie -> MockResponse(code = 200, body = "user:bob")
                    else -> MockResponse(code = 401, body = "unauthorized")
                }
            }
        }
        server.start(java.net.InetAddress.getByName("127.0.0.1"), 0)
        val runtime = runtime(adapter())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            AndroidSyncScheduler(context, runtime).resumeIfNeeded(scope).join()
            val result = network.client.newCall(
                Request.Builder().url("http://127.0.0.1:${server.port}/protected").build(),
            ).execute().use { it.code to it.body.string() }
            when (mode) {
                "newer" -> {
                    assertEquals(200 to "user:bob", result)
                    assertEquals(
                        AuthScopeDeliveryState.CONFLICT,
                        runtime.authSourceSessionPort?.scopeStates?.value?.get(SOURCE_ID)?.deliveryState,
                    )
                }
                "disabled" -> {
                    assertEquals(401 to "unauthorized", result)
                    assertEquals(AuthInboxStatus.NEEDS_RESTART, store.pendingPersistentInbox(SPACE, 1).single().status)
                }
                else -> {
                    assertEquals(200 to "user:alice", result)
                    assertTrue(store.pendingPersistentInbox(SPACE, 1).isEmpty())
                }
            }
        } finally {
            scope.cancel()
            runtime.stopPanel()
            server.close()
        }
    }

    private fun runtime(adapter: AndroidSourceSessionPlatformAdapter) = SyncRuntime(
        handler = Injekt.get(),
        bootstrap = Injekt.get(),
        creatorIndexWriter = Injekt.get(),
        creatorRepository = Injekt.get(),
        sourceAvailable = { it == SOURCE_ID },
        secureStore = secure,
        preferenceStore = Injekt.get(),
        productionClient = network.client,
        sourceSessionExchange = AuthSourceSessionExchangePort(store, adapter),
    )

    private fun adapter(): AndroidSourceSessionPlatformAdapter {
        val source = LoopbackSource()
        return AndroidSourceSessionPlatformAdapter(
            cookieJar = network.cookieJar,
            sourceProvider = { listOf(source) },
            trustResolver = AndroidSourceSessionPlatformAdapter.defaultTrustResolver({ "fixture.source" }, { SIGNER }),
            contracts = SourceSessionCookieContracts(
                listOf(
                    SourceSessionCookieContract(
                        "loopback-sid",
                        1,
                        "fixture.source",
                        SIGNER,
                        setOf(SOURCE_ID),
                        ORIGIN,
                        setOf(CookieKey("sid", "127.0.0.1", "/")),
                    ),
                ),
            ),
        )
    }

    private suspend fun awaitReady() {
        withTimeout(15_000) {
            while (AndroidCookieSessions.status != AndroidCookieSessionStatus.Ready) delay(25)
        }
    }

    private fun connectionKey() = "space-" +
        MessageDigest.getInstance("SHA-256").digest("1:$SPACE".encodeToByteArray()).toByteString().hex()

    private class LoopbackSource : HttpSource() {
        override val id = SOURCE_ID
        override val baseUrl = ORIGIN
        override val name = "Cold scheduler fixture"
        override val lang = "en"
        override val supportsLatest = false
        override fun popularMangaRequest(page: Int): Request = throw UnsupportedOperationException()
        override fun popularMangaParse(response: Response): MangasPage = throw UnsupportedOperationException()
        override fun latestUpdatesRequest(page: Int): Request = throw UnsupportedOperationException()
        override fun latestUpdatesParse(response: Response): MangasPage = throw UnsupportedOperationException()
        override fun searchMangaRequest(page: Int, query: String, filters: FilterList): Request =
            throw UnsupportedOperationException()
        override fun searchMangaParse(response: Response): MangasPage = throw UnsupportedOperationException()
        override fun mangaDetailsParse(response: Response): SManga = throw UnsupportedOperationException()
        override fun chapterListParse(response: Response): List<SChapter> = throw UnsupportedOperationException()
        override fun chapterPageParse(response: Response): SChapter = throw UnsupportedOperationException()
        override fun pageListParse(response: Response): List<Page> = throw UnsupportedOperationException()
        override fun imageUrlParse(response: Response): String = throw UnsupportedOperationException()
    }

    private companion object {
        const val SOURCE_ID = 9052L
        const val ORIGIN = "http://127.0.0.1:80"
        const val SIGNER = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        const val SPACE = "b2-cold-scheduler-space"
        const val PASSWORD = "b2-cold-scheduler-password"
        const val ACTOR = "b2-cold-actor"
        val REPOSITORY = SyncRepository("fixture-owner", "private-sync", "mihon-sync")
    }
}
