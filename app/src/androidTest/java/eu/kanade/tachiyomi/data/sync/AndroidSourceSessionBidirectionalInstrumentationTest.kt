package eu.kanade.tachiyomi.data.sync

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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import mihon.data.sync.crypto.SyncAeadEngineFactory
import mihon.data.sync.crypto.SyncSpaceCrypto
import mihon.data.sync.session.AuthInboxStatus
import mihon.data.sync.session.AuthScopeDeliveryState
import mihon.data.sync.session.AuthSessionStore
import mihon.data.sync.session.AuthSourceSessionExchangePort
import mihon.data.sync.session.PlatformSessionApplyOutcome
import mihon.domain.sync.crypto.SyncSpaceMaterial
import mihon.domain.sync.session.AuthExpiryPolicy
import mihon.domain.sync.session.AuthMaterialItem
import mihon.domain.sync.session.AuthMaterialKind
import mihon.domain.sync.session.AuthRecordKind
import mihon.domain.sync.session.AuthSessionCryptoCodec
import mihon.domain.sync.session.AuthSessionRecord
import mihon.domain.sync.session.SourceSessionAccountIdentity
import mihon.domain.sync.session.SourceSessionCookieContract
import mihon.domain.sync.session.SourceSessionCookieContracts
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.Request
import okhttp3.Response
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import kotlin.coroutines.resume

class AndroidSourceSessionBidirectionalInstrumentationTest {

    @Test
    fun phase4_productionDiHasNoImplicitCookieDeclarations() {
        val adapter = Injekt.get<mihon.data.sync.session.SourceSessionPlatformAdapter>()
        val port = Injekt.get<AuthSourceSessionExchangePort>()
        assertFalse(adapter.supportsHotApply)
        assertTrue(port.candidates("fixture-space", 1).none { it.adapterSupported })
    }

    @Test
    fun phase3_missingIdentityAndPreciseSidPatch(): Unit = runBlocking {
        awaitCookieSessionsReady()
        val networkHelper = Injekt.get<NetworkHelper>()
        val source = StubLoopbackSource(SOURCE_ID, SCOPE_BASE_URL)
        assertFalse(AndroidSourceSessionPlatformAdapter.defaultTrustResolver({ null })(source).trusted)
        assertFalse(AndroidSourceSessionPlatformAdapter.defaultTrustResolver({ "fixture.source" })(source).trusted)
        clearAllNativeCookies()
        withContext(Dispatchers.Main) {
            for (header in listOf(
                "sid=local; Path=/; SameSite=Lax; Max-Age=3600",
                "theme=dark; Path=/; SameSite=Lax; Max-Age=3600",
                "sid=other-path; Path=/other; SameSite=Lax; Max-Age=3600",
            )) {
                suspendCancellableCoroutine<Unit> { cont ->
                    CookieManager.getInstance().setCookie(SCOPE_BASE_URL, header) { success ->
                        assertTrue(success)
                        if (cont.isActive) cont.resume(Unit)
                    }
                }
            }
            CookieManager.getInstance().flush()
        }
        val adapter = AndroidSourceSessionPlatformAdapter(
            cookieJar = networkHelper.cookieJar,
            sourceProvider = { listOf(source) },
            trustResolver = AndroidSourceSessionPlatformAdapter.defaultTrustResolver({
                "fixture.source"
            }, { "a".repeat(64) }),
            contracts = fixtureContracts(),
        )
        try {
            val candidate = adapter.candidates("space", 1L).single()
            val captured = adapter.capture(candidate)!!
            assertEquals(listOf("sid" to "/"), captured.cookies.map { it.name to it.path })
            val outcome = adapter.apply(
                candidate,
                captured.cookies.map {
                    it.copy(value = "remote")
                },
                captured.rawPreimageCookies,
                false,
            )
            assertTrue("Expected cold exact patch, got $outcome", outcome is PlatformSessionApplyOutcome.Applied)
            val afterUpdate = CookieManager.getInstance().getCookie("$SCOPE_BASE_URL/other").orEmpty()
            assertTrue(afterUpdate.contains("theme=dark"))
            assertTrue(afterUpdate.contains("sid=other-path"))
            assertTrue(afterUpdate.contains("sid=remote"))
            val updated = adapter.capture(candidate)!!
            assertTrue(
                adapter.apply(
                    candidate,
                    emptyList(),
                    updated.rawPreimageCookies,
                    true,
                ) is PlatformSessionApplyOutcome.Applied,
            )
            val afterClear = CookieManager.getInstance().getCookie("$SCOPE_BASE_URL/other").orEmpty()
            assertTrue(afterClear.contains("theme=dark"))
            assertTrue(afterClear.contains("sid=other-path"))
            assertFalse(afterClear.contains("sid=remote"))
        } finally {
            clearAllNativeCookies()
        }
    }

    @Test
    fun phase1_androidPublishAndWarmReceiveRetainsEncryptedNeedsRestart(): Unit = runBlocking {
        awaitCookieSessionsReady()
        val networkHelper = Injekt.get<NetworkHelper>()
        val store = Injekt.get<AuthSessionStore>()
        val material = createAndPersistSpaceMaterial()
        val spaceId = material.descriptor.spaceId
        val generation = material.descriptor.generation
        store.purgeSpace(spaceId, generation)
        clearAllNativeCookies()

        val server = startLoopbackAuthServer()
        try {
            val source = StubLoopbackSource(SOURCE_ID, SCOPE_BASE_URL)
            val adapter = AndroidSourceSessionPlatformAdapter(
                cookieJar = networkHelper.cookieJar,
                sourceProvider = { listOf(source) },
                trustResolver = AndroidSourceSessionPlatformAdapter.defaultTrustResolver({
                    "fixture.source"
                }, { "a".repeat(64) }),
                contracts = fixtureContracts(),
            )
            val port = AuthSourceSessionExchangePort(store = store, platformAdapter = adapter)
            val candidate = adapter.candidates(spaceId, generation).single()
            val scopeKey = adapter.canonicalScopeKey(candidate)
            val subkeys = AuthSessionCryptoCodec.deriveSubkeys(material)
            val opaqueScopeId = AuthSessionCryptoCodec.opaqueScopeId(subkeys.namingKey, scopeKey)

            val baseHttp = "http://127.0.0.1:${server.port}"
            // Direction 1 (Android -> Peer): real managed Android HTTP login 401 -> 200 -> capture -> encrypt -> peer decrypts.
            val beforeCode = networkHelper.client.newCall(
                Request.Builder().url("$baseHttp/protected").build(),
            ).execute().use { it.code }
            assertEquals(401, beforeCode)

            val loginCode = networkHelper.client.newCall(
                Request.Builder().url("$baseHttp/login?user=android-alice").build(),
            ).execute().use { it.code }
            assertEquals(200, loginCode)

            val afterLogin = networkHelper.client.newCall(
                Request.Builder().url("$baseHttp/protected").build(),
            ).execute().use { it.code to it.body.string() }
            assertEquals(200 to "user:android-alice", afterLogin)

            val captured = adapter.capture(candidate)
            assertNotNull("Android adapter must capture managed persistent cookie", captured)
            val sidCookie = captured!!.cookies.firstOrNull { it.name == "sid" }
            assertNotNull(
                "Captured cookies must contain sid (raw=${captured.rawPreimageCookies}, portable=${captured.cookies})",
                sidCookie,
            )
            assertEquals("tok-android-alice", sidCookie!!.value)

            val outgoingRecord = AuthSessionRecord(
                recordId = "android-pub-1",
                opaqueScopeId = opaqueScopeId,
                scopeId = scopeKey,
                adapterId = candidate.scope.adapter.id,
                adapterVersion = candidate.scope.adapter.version,
                accountIdentity = SourceSessionAccountIdentity.Unknown,
                loginEpoch = "epoch-android-1",
                actorId = "android-actor",
                seq = 1L,
                parentRefs = emptyList(),
                kind = AuthRecordKind.SESSION,
                expiryPolicy = AuthExpiryPolicy.Persistent,
                recordedAtMillis = System.currentTimeMillis(),
                materials = listOf(
                    AuthMaterialItem(
                        kind = AuthMaterialKind.PERSISTENT_COOKIE,
                        name = sidCookie.name,
                        value = sidCookie.value,
                        domain = sidCookie.canonicalDomain,
                        hostOnly = sidCookie.hostOnly,
                        path = sidCookie.path,
                        expiresAtMillis = sidCookie.expiresAt,
                        secure = sidCookie.secure,
                        httpOnly = sidCookie.httpOnly,
                        sameSite = sidCookie.sameSite.name,
                    ),
                ),
            )
            val aead = SyncAeadEngineFactory.create()
            val wire = AuthSessionCryptoCodec.encodeWireEnvelope(
                AuthSessionCryptoCodec.encrypt(aead, material, outgoingRecord),
            )
            val peerDecrypted = AuthSessionCryptoCodec.decrypt(
                aead,
                material,
                AuthSessionCryptoCodec.decodeWireEnvelope(wire),
            )
            assertEquals("tok-android-alice", peerDecrypted.materials.single().value)

            // Direction 2 Phase 1 (Peer -> Android in WebView-used process):
            // Mark WebView used, clear native cookies, ingest encrypted peer record, verify NEEDS_RESTART persisted.
            clearAllNativeCookies()
            assertTrue(AndroidCookieSessions.allowWebView())

            val futureWholeSecond = ((System.currentTimeMillis() + 3_600_000L) / 1000L) * 1000L
            val peerRecord = AuthSessionRecord(
                recordId = "peer-bob-1",
                opaqueScopeId = opaqueScopeId,
                scopeId = scopeKey,
                adapterId = candidate.scope.adapter.id,
                adapterVersion = candidate.scope.adapter.version,
                accountIdentity = SourceSessionAccountIdentity.Unknown,
                loginEpoch = "epoch-peer-bob-1",
                actorId = "desktop-peer",
                seq = 1L,
                parentRefs = emptyList(),
                kind = AuthRecordKind.SESSION,
                expiryPolicy = AuthExpiryPolicy.Persistent,
                recordedAtMillis = System.currentTimeMillis(),
                materials = listOf(
                    AuthMaterialItem(
                        kind = AuthMaterialKind.PERSISTENT_COOKIE,
                        name = "sid",
                        value = "tok-peer-bob",
                        domain = "127.0.0.1",
                        hostOnly = true,
                        path = "/",
                        expiresAtMillis = futureWholeSecond,
                        secure = false,
                        httpOnly = true,
                        sameSite = "LAX",
                    ),
                ),
            )
            val peerWire = AuthSessionCryptoCodec.encodeWireEnvelope(
                AuthSessionCryptoCodec.encrypt(aead, material, peerRecord),
            )
            store.ingestInbox(material, peerWire)

            val warmOutcome = port.retryPendingApplies(material, candidate)
            assertEquals(PlatformSessionApplyOutcome.NeedsRestart, warmOutcome)
            assertEquals(
                AuthScopeDeliveryState.NEEDS_RESTART,
                port.scopeStates.value[SOURCE_ID]?.deliveryState,
            )

            // Durable encrypted pending inbox entry must survive in SQLite for cold-restart Phase 2.
            val pending = store.pendingPersistentInbox(spaceId, generation)
            assertEquals(1, pending.size)
            assertEquals(AuthInboxStatus.NEEDS_RESTART, pending.single().status)
            assertEquals("peer-bob-1", pending.single().recordId)
        } finally {
            server.close()
        }
    }

    @Test
    fun phase2_coldRestartAppliesPendingInboxAndRestoresHttp200(): Unit = runBlocking {
        awaitCookieSessionsReady()
        val networkHelper = Injekt.get<NetworkHelper>()
        val store = Injekt.get<AuthSessionStore>()
        val material = unlockPersistedSpaceMaterial()
        val spaceId = material.descriptor.spaceId
        val generation = material.descriptor.generation

        val server = startLoopbackAuthServer()
        try {
            val source = StubLoopbackSource(SOURCE_ID, SCOPE_BASE_URL)
            val adapter = AndroidSourceSessionPlatformAdapter(
                cookieJar = networkHelper.cookieJar,
                sourceProvider = { listOf(source) },
                trustResolver = AndroidSourceSessionPlatformAdapter.defaultTrustResolver({
                    "fixture.source"
                }, { "a".repeat(64) }),
                contracts = fixtureContracts(),
            )
            val port = AuthSourceSessionExchangePort(store = store, platformAdapter = adapter)
            val candidate = adapter.candidates(spaceId, generation).single()

            // Verify durable NEEDS_RESTART entry from Phase 1 survived process restart.
            val pendingBefore = store.pendingPersistentInbox(spaceId, generation)
            assertEquals(1, pendingBefore.size)
            assertEquals(AuthInboxStatus.NEEDS_RESTART, pendingBefore.single().status)

            // Cold start BEFORE WebView/unsafe HTTP -> cold apply succeeds!
            val coldOutcome = port.retryPendingApplies(material, candidate)
            assertTrue(
                "Expected Applied on cold start, got $coldOutcome",
                coldOutcome is PlatformSessionApplyOutcome.Applied,
            )
            assertEquals(
                AuthScopeDeliveryState.APPLIED,
                port.scopeStates.value[SOURCE_ID]?.deliveryState,
            )
            assertTrue(store.pendingPersistentInbox(spaceId, generation).isEmpty())

            // Real Android production NetworkHelper.client now authenticates as peer-bob (200)!
            val protectedResp = networkHelper.client.newCall(
                Request.Builder().url("http://127.0.0.1:${server.port}/protected").build(),
            ).execute().use { it.code to it.body.string() }
            assertEquals(200 to "user:peer-bob", protectedResp)
        } finally {
            server.close()
            store.purgeSpace(spaceId, generation)
            descriptorFile().delete()
            clearAllNativeCookies()
        }
    }

    private suspend fun awaitCookieSessionsReady() {
        withTimeout(15_000) {
            while (AndroidCookieSessions.status != AndroidCookieSessionStatus.Ready) {
                delay(50)
            }
        }
    }

    private suspend fun clearAllNativeCookies() {
        withContext(Dispatchers.Main) {
            suspendCancellableCoroutine<Unit> { cont ->
                CookieManager.getInstance().removeAllCookies {
                    CookieManager.getInstance().flush()
                    if (cont.isActive) cont.resume(Unit)
                }
            }
        }
    }

    private fun descriptorFile(): java.io.File =
        InstrumentationRegistry.getInstrumentation().targetContext.filesDir.resolve("rs05a-space-descriptor.json")

    private fun createAndPersistSpaceMaterial(): SyncSpaceMaterial {
        val material = SyncSpaceCrypto.create(SPACE_ID, GENERATION, SPACE_PASSWORD)
        descriptorFile().writeBytes(mihon.domain.sync.crypto.SyncSpaceDescriptorCodec.encode(material.descriptor))
        return material
    }

    private fun unlockPersistedSpaceMaterial(): SyncSpaceMaterial {
        val descriptor = mihon.domain.sync.crypto.SyncSpaceDescriptorCodec.decode(
            descriptorFile().readBytes(),
        ).getOrThrow()
        return SyncSpaceCrypto.unlock(descriptor, SPACE_PASSWORD).getOrThrow()
    }

    private fun startLoopbackAuthServer(): MockWebServer {
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.target
                return when {
                    path.startsWith("/login?user=") -> {
                        val user = path.substringAfter("/login?user=")
                        MockResponse.Builder()
                            .code(200)
                            .addHeader("Set-Cookie", "sid=tok-$user; Path=/; HttpOnly; SameSite=Lax; Max-Age=3600")
                            .body("ok:$user")
                            .build()
                    }
                    path == "/protected" -> {
                        val cookie = request.headers["Cookie"].orEmpty()
                        val match = Regex("""(?:^|;\s*)sid=tok-([a-zA-Z0-9_-]+)""").find(cookie)
                        if (match != null) {
                            MockResponse(code = 200, body = "user:${match.groupValues[1]}")
                        } else {
                            MockResponse(code = 401, body = "unauthorized")
                        }
                    }
                    else -> MockResponse(code = 404)
                }
            }
        }
        server.start(java.net.InetAddress.getByName("127.0.0.1"), 0)
        return server
    }

    private class StubLoopbackSource(
        override val id: Long,
        override val baseUrl: String,
    ) : HttpSource() {
        override val name: String = "RS05A Android Loopback"
        override val lang: String = "en"
        override val supportsLatest: Boolean = false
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

    private fun fixtureContracts() = SourceSessionCookieContracts(
        listOf(
            SourceSessionCookieContract(
                "loopback-sid",
                1,
                "fixture.source",
                "a".repeat(64),
                setOf(SOURCE_ID),
                SCOPE_BASE_URL,
                setOf(CookieKey("sid", "127.0.0.1", "/")),
            ),
        ),
    )

    private companion object {
        const val SOURCE_ID = 9051L
        const val SCOPE_BASE_URL = "http://127.0.0.1:80"
        const val SPACE_ID = "rs05a-android-space"
        const val GENERATION = 1L
        const val SPACE_PASSWORD = "rs05a-android-password"
    }
}
