package eu.kanade.tachiyomi.data.sync

import android.webkit.CookieManager
import androidx.test.platform.app.InstrumentationRegistry
import eu.kanade.domain.extension.interactor.TrustExtension
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.extension.ExtensionManager
import eu.kanade.tachiyomi.extension.util.ExtensionLoader
import eu.kanade.tachiyomi.network.AndroidCookieSessionStatus
import eu.kanade.tachiyomi.network.AndroidCookieSessions
import eu.kanade.tachiyomi.network.CookieKey
import eu.kanade.tachiyomi.network.CookiePartitionKnowledge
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
import mihon.data.sync.session.SourceSessionPlatformAdapter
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
import mihon.domain.sync.session.SourceSessionSourceIdentity
import mihon.domain.sync.session.SourceSessionSourceTrust
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.Request
import okhttp3.Response
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import tachiyomi.domain.source.service.SourceManager
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.security.MessageDigest
import kotlin.coroutines.resume

class AndroidSourceSessionBidirectionalInstrumentationTest {

    @Test
    fun zerobywSignedPluginReceivesAndClearsRememberedLogin(): Unit = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("sourceSessionFixture") == "zerobyw-cookie")
        awaitCookieSessionsReady()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val owner = "eu.kanade.tachiyomi.extension.zh.zerobyw"
        val signer = "9add655a78e96c4ec7a53ef89dccb557cb5d767489fac5e785d671a5a75d4da2"
        val id = 8_743_284_448_117_690_086L
        val origin = "https://www.zerobyw33.com:443"
        val apk = File(checkNotNull(context.externalCacheDir), "tachiyomi-zh.zerobyw-v1.6.2.apk")
        assertEquals(80731L, apk.length())
        val digest = MessageDigest.getInstance("SHA-256").digest(apk.readBytes()).joinToString("") { "%02x".format(it) }
        assertEquals("9734ea8bd07b8c76a70fbd29ba888fa0ccf7d2b672b8f8089e5ca043040b06e3", digest)
        check(ExtensionLoader.getExtensionPackageInfoFromPkgName(context, owner) == null)
        val trusted = Injekt.get<SourcePreferences>().trustedExtensions()
        val wasSet = trusted.isSet()
        val previous = trusted.get()
        val salt = "W6vj_2132_saltkey"
        val auth = "W6vj_2132_auth"
        val attrs = "; Secure; HttpOnly; Path=/; SameSite=Lax"
        var installed = false
        try {
            Injekt.get<TrustExtension>().trust(owner, 106002L, signer)
            installed = ExtensionLoader.installPrivateExtensionFile(context, apk)
            assertTrue(installed)
            val adapter = Injekt.get<SourceSessionPlatformAdapter>()
            val candidate = withTimeout(15_000) {
                val manager = Injekt.get<SourceManager>()
                while (manager.get(id) == null) delay(25)
                adapter.candidates("space", 1L).single { it.scope.source.sourceId == id }
            }
            assertTrue(candidate.adapterSupported && candidate.scope.source in candidate.trustedSources)
            setNativeCookie(origin, "$salt=visitor$attrs; Max-Age=3600")
            val empty = checkNotNull(adapter.capture(candidate))
            assertTrue(empty.cookies.isEmpty())
            val visitor = empty.rawPreimageCookies.single()
            val target = listOf(visitor.copy(value = "account-salt"), visitor.copy(name = auth, value = "account"))
            assertTrue(adapter.apply(candidate, target, listOf(visitor), false) is PlatformSessionApplyOutcome.Applied)
            val received = checkNotNull(adapter.capture(candidate)).cookies
            assertEquals(setOf(auth, salt), received.map { it.name }.toSet())
            assertTrue(received.all { it.httpOnly && it.secure && it.hostOnly })
            assertTrue(adapter.apply(candidate, emptyList(), received, true) is PlatformSessionApplyOutcome.Applied)
            assertTrue(checkNotNull(adapter.capture(candidate)).rawPreimageCookies.isEmpty())
        } finally {
            setNativeCookie(origin, "$auth=$attrs; Max-Age=0")
            setNativeCookie(origin, "$salt=$attrs; Max-Age=0")
            if (installed) ExtensionLoader.uninstallPrivateExtension(context, owner)
            if (wasSet) trusted.set(previous) else trusted.delete()
        }
    }

    @Test
    fun declaredCookieCanBeSyncedAndRevokedAlongsideAnUnrelatedPartitionedCookie(): Unit = runBlocking {
        awaitCookieSessionsReady()
        val origin = "https://declared-cookie-sync.test:443"
        val key = CookieKey("sid", "declared-cookie-sync.test", "/")
        val source = StubLoopbackSource(SOURCE_ID, origin)
        val signer = "a".repeat(64)
        val contract = SourceSessionCookieContract(
            "precise-cookie",
            1,
            "fixture.source",
            signer,
            setOf(source.id),
            origin,
            setOf(key),
        )
        val adapter = AndroidSourceSessionPlatformAdapter(
            cookieJar = Injekt.get<NetworkHelper>().cookieJar,
            sourceProvider = { listOf(source) },
            trustResolver = {
                SourceSessionSourceTrust(SourceSessionSourceIdentity(it.id, "fixture.source", signer), true, "v1")
            },
            contracts = SourceSessionCookieContracts(listOf(contract)),
        )
        val candidate = adapter.candidates("space", 1L).single()
        try {
            setNativeCookie(origin, "sid=local; Path=/; Secure; HttpOnly; SameSite=Lax; Max-Age=3600")
            setNativeCookie(origin, "neighbor=stay; Path=/; Secure; SameSite=None; Partitioned; Max-Age=3600")
            val native = CookieManager.getInstance()
            assertTrue(native.getCookie(origin).orEmpty().contains("neighbor=stay"))

            val captured = checkNotNull(adapter.capture(candidate))
            val managed = captured.cookies.single()
            assertEquals(key, managed.key)
            assertEquals(CookiePartitionKnowledge.UNPARTITIONED, managed.partitionKnowledge)
            assertEquals(listOf(managed), captured.rawPreimageCookies)

            val applied = adapter.apply(candidate, listOf(managed.copy(value = "remote")), listOf(managed), false)
            assertTrue("Expected an exact cold patch, got $applied", applied is PlatformSessionApplyOutcome.Applied)
            assertTrue(native.getCookie(origin).orEmpty().contains("neighbor=stay"))
            val updated = checkNotNull(adapter.capture(candidate)).cookies.single()
            assertEquals("remote", updated.value)

            val cleared = adapter.apply(candidate, emptyList(), listOf(updated), true)
            assertTrue("Expected exact revocation, got $cleared", cleared is PlatformSessionApplyOutcome.Applied)
            assertTrue(native.getCookie(origin).orEmpty().contains("neighbor=stay"))
            assertTrue(checkNotNull(adapter.capture(candidate)).cookies.isEmpty())

            setNativeCookie(origin, "sid=unsafe; Path=/; Secure; SameSite=None; Partitioned; Max-Age=3600")
            assertTrue(native.getCookie(origin).orEmpty().contains("sid=unsafe"))
            assertNull(adapter.capture(candidate))
        } finally {
            setNativeCookie(origin, "sid=; Path=/; Secure; Max-Age=0")
            setNativeCookie(origin, "sid=; Path=/; Secure; SameSite=None; Partitioned; Max-Age=0")
            setNativeCookie(origin, "neighbor=; Path=/; Secure; SameSite=None; Partitioned; Max-Age=0")
        }
    }

    @Test
    fun nhentaiNetProductionScopeKeepsNativeCookieDomainShape(): Unit = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("sourceSessionFixture") == "nhentai-cookie")
        awaitCookieSessionsReady()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val origin = "https://nhentai.net:443"
        val owner = "eu.kanade.tachiyomi.extension.all.nhentai"
        val signer = "a5e2027162d4b7294d54fd069af923eee4078cc097765d3a0d84a747d3a8356e"
        val aliases = setOf(
            7_309_872_737_163_460_316L,
            3_122_156_392_225_024_195L,
            4_726_175_775_739_752_699L,
            2_203_215_402_871_965_477L,
        )
        val apk = File(checkNotNull(context.externalCacheDir), "tachiyomi-all.nhentai-v1.6.1.apk")
        assertEquals(59_571L, apk.length())
        val digest = MessageDigest.getInstance("SHA-256").digest(apk.readBytes()).joinToString("") { "%02x".format(it) }
        assertEquals("bdb25b67940c6732353d26072c4b3526cc57369b9e94a22478862d0c7cdd5dbf", digest)
        check(ExtensionLoader.getExtensionPackageInfoFromPkgName(context, owner) == null) {
            "Expected an isolated profile without an existing nHentai.net extension"
        }
        val trusted = Injekt.get<SourcePreferences>().trustedExtensions()
        val wasSet = trusted.isSet()
        val originalTrust = trusted.get()
        var installed = false

        val bare = "; Secure; Path=/; SameSite=Lax"
        val domain = "$bare; Domain=nhentai.net"
        try {
            Injekt.get<TrustExtension>().trust(owner, 106001L, signer)
            installed = ExtensionLoader.installPrivateExtensionFile(context, apk)
            assertTrue(installed)
            val sourceManager = Injekt.get<SourceManager>()
            val extensionManager = Injekt.get<ExtensionManager>()
            withTimeout(15_000) {
                while (true) {
                    val sources = extensionManager.installedExtensionsFlow.value
                        .singleOrNull { it.pkgName == owner }?.sources.orEmpty()
                    if (sources.map { it.id }.toSet() == aliases && sources.all { sourceManager.get(it.id) === it }) {
                        break
                    }
                    delay(25)
                }
            }
            val adapter = Injekt.get<SourceSessionPlatformAdapter>()
            val candidates = adapter.candidates("space", 1L).filter { it.scope.source.sourceId in aliases }
            assertTrue(candidates.size == aliases.size && candidates.all { it.adapterSupported })
            assertTrue(candidates.all { it.trustedSources == it.scope.sharingSources })
            assertEquals(1, candidates.map(adapter::canonicalScopeKey).toSet().size)
            val candidate = candidates.first()
            val receivingAlias = candidates.last()
            setNativeCookie(origin, "refresh_token=fixture-local$bare; Max-Age=3600")
            for ((hostOnly, attributes) in listOf(true to bare, false to domain)) {
                setNativeCookie(origin, "access_token=fixture-local$attributes; Max-Age=3600")
                val original = checkNotNull(adapter.capture(candidate)).cookies.single()
                assertEquals(hostOnly, original.hostOnly)
                assertEquals(
                    PlatformSessionApplyOutcome.LocalNewerOrConflict,
                    adapter.apply(
                        receivingAlias,
                        listOf(original.copy(hostOnly = !hostOnly)),
                        listOf(original),
                        false,
                    ),
                )
                val outcome = adapter.apply(
                    receivingAlias,
                    listOf(original.copy(value = "fixture-remote")),
                    listOf(original),
                    false,
                )
                assertTrue(
                    "Expected native exact domain replacement, got $outcome",
                    outcome is PlatformSessionApplyOutcome.Applied,
                )
                val replaced = checkNotNull(adapter.capture(receivingAlias)).cookies.single()
                assertEquals("fixture-remote", replaced.value)
                assertEquals(hostOnly, replaced.hostOnly)
                val cleared = adapter.apply(candidate, emptyList(), listOf(replaced), true)
                assertTrue(
                    "Expected native exact domain revocation, got $cleared",
                    cleared is PlatformSessionApplyOutcome.Applied,
                )
                assertTrue(checkNotNull(adapter.capture(candidate)).cookies.isEmpty())
            }
            assertTrue(CookieManager.getInstance().getCookie(origin).orEmpty().contains("refresh_token=fixture-local"))
            setNativeCookie(origin, "access_token=fixture-host$bare; Max-Age=3600")
            setNativeCookie(origin, "access_token=fixture-domain$domain; Max-Age=3600")
            assertNull(adapter.capture(candidate))
        } finally {
            setNativeCookie(origin, "access_token=$bare; Max-Age=0")
            setNativeCookie(origin, "access_token=$domain; Max-Age=0")
            setNativeCookie(origin, "refresh_token=$bare; Max-Age=0")
            if (installed) ExtensionLoader.uninstallPrivateExtension(context, owner)
            if (wasSet) trusted.set(originalTrust) else trusted.delete()
        }
    }

    @Test
    fun phase4_productionDiHasNoImplicitCookieDeclarations() {
        val adapter = Injekt.get<SourceSessionPlatformAdapter>()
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

    private suspend fun setNativeCookie(origin: String, header: String) = withContext(Dispatchers.Main) {
        suspendCancellableCoroutine<Unit> { continuation ->
            val native = CookieManager.getInstance()
            native.setCookie(origin, header) { accepted ->
                assertTrue(accepted)
                native.flush()
                if (continuation.isActive) continuation.resume(Unit)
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
