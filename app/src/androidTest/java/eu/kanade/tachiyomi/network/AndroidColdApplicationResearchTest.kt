package eu.kanade.tachiyomi.network

import android.webkit.CookieManager
import eu.kanade.tachiyomi.network.SessionApplicationResearch.cookie
import eu.kanade.tachiyomi.network.SessionApplicationResearch.gate
import eu.kanade.tachiyomi.network.SessionApplicationResearch.network
import eu.kanade.tachiyomi.network.SessionApplicationResearch.ready
import eu.kanade.tachiyomi.network.SessionApplicationResearch.report
import eu.kanade.tachiyomi.network.SessionApplicationResearch.set
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import mihon.data.sync.crypto.SyncAeadEngineFactory
import mihon.data.sync.crypto.SyncSpaceCrypto
import mihon.data.sync.http.SyncHttpClient
import mihon.domain.sync.crypto.SyncSpaceMaterial
import mihon.domain.sync.security.SyncSecureStore
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

/** Future inbox admission boundary probe. It does not wire SourceSessionExchangePort or onboarding. */
class AndroidColdApplicationResearchTest {
    @Test fun realUnlockSecureMaterialAndCookieFreeSyncLeaveAColdApplyWindow() = runBlocking<Unit> {
        ready()
        val secure = Injekt.get<SyncSecureStore>()
        assertEquals("eu.kanade.tachiyomi.data.sync.AndroidSyncSecureStore", secure.javaClass.name)
        val key = "rs03e-cold-material-20261117"
        assertTrue("Dedicated research record initially absent", secure.read(key) == null)
        val password = "fixed research password"
        val material = SyncSpaceCrypto.create("00000000-0000-4000-8000-000000003e01", 1, password)
        val unlocked = SyncSpaceCrypto.unlock(material.descriptor, password).getOrThrow()
        val cipher = SyncAeadEngineFactory.create()
        val aad = "rs03e-future-inbox-boundary".encodeToByteArray()
        val fixedPayload = "fixed_cold_session".encodeToByteArray()
        val ciphertext = cipher.encrypt(unlocked.secret!!, fixedPayload, aad)
        // Invoke the existing production codec instead of creating a second storage format.
        val storedType = Class.forName("mihon.data.sync.runtime.StoredSyncMaterial")
        val companion = storedType.getField("Companion").get(null)
        val stored = companion.javaClass.getMethod("from", SyncSpaceMaterial::class.java).invoke(companion, unlocked)!!

        @Suppress("UNCHECKED_CAST")
        val serializer = companion.javaClass.getMethod("serializer").invoke(companion) as KSerializer<Any>
        val raw = Json.encodeToString(serializer, stored)
        assertTrue(secure.compareAndSet(key, null, raw))
        try {
            val persisted = secure.read(key)!!
            val restored = storedType.getMethod(
                "material",
            ).invoke(Json.decodeFromString(serializer, persisted)) as SyncSpaceMaterial
            assertTrue(restored.secret == unlocked.secret)
            val decrypted = cipher.decrypt(restored.secret!!, ciphertext, aad)
            assertTrue(decrypted.contentEquals(fixedPayload))
            report(
                "production-material-roundtrip",
                "passwordUnlockSucceeded" to true,
                "secureStore" to secure.javaClass.simpleName,
                "productionCodecUsed" to true,
                "materialReadSucceeded" to true,
                "futurePayloadDecrypted" to true,
            )
            gate("after-unlock-and-secure-read")
            MockWebServer().also { it.start() }.use { server ->
                val auth = "rs03e_cold_auth"
                val shadow = "rs03e_sync_shadow"
                val sentinel = "rs03e_sync_sentinel"
                val syncHadCookie = java.util.concurrent.atomic.AtomicBoolean(false)
                server.dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse = if (request.url.encodedPath ==
                        "/sync"
                    ) {
                        syncHadCookie.set(!request.headers["Cookie"].isNullOrEmpty())
                        MockResponse.Builder().addHeader("Cache-Control", "no-store").body("fixed sync response")
                            .addHeader("Set-Cookie", "$shadow=fixed; Path=/; Max-Age=3600").build()
                    } else {
                        val accepted = request.headers["Cookie"].orEmpty().contains(
                            "$auth=" + decrypted.decodeToString(),
                        )
                        MockResponse.Builder().addHeader(
                            "Cache-Control",
                            "no-store",
                        ).code(if (accepted) 200 else 401).body("fixed source response").build()
                    }
                }
                val url = server.url("/")
                val native = CookieManager.getInstance()
                assertTrue(set(native, url, "$auth=; Path=/; Max-Age=0"))
                assertTrue(set(native, url, "$shadow=; Path=/; Max-Age=0"))
                assertTrue(set(native, url, "$sentinel=fixed; Path=/; Max-Age=3600"))
                assertTrue(cookie(native, url, sentinel, "fixed"))
                try {
                    val sync = SyncHttpClient(network.client, setOf(url.host))
                    val response = sync.execute(Request.Builder().url(server.url("/sync")).build())
                    assertEquals(200, response.code)
                    assertTrue(response.body.isNotEmpty())
                    assertTrue(!syncHadCookie.get())
                    assertTrue(!native.getCookie(url.toString()).orEmpty().contains(shadow))
                    gate("after-production-sync-full-body")
                    report(
                        "production-sync-cookie-isolation",
                        "http" to response.code,
                        "bodyConsumed" to true,
                        "requestHadCookie" to syncHadCookie.get(),
                        "nativeResponseCookieWritten" to false,
                        "nativeSentinelExisted" to true,
                    )
                    val cookie = SessionCookie(
                        auth, decrypted.decodeToString(), url.host, true, "/",
                        (System.currentTimeMillis() / 1000 + 3600) * 1000, false, true,
                        SessionCookieSameSite.LAX, partitionKnowledge = CookiePartitionKnowledge.UNPARTITIONED,
                    )
                    val result = network.sessions.applyPatch(CookieScope("rs03e-cold", setOf(url.host)), listOf(cookie))
                    report(
                        "future-inbox-apply-boundary",
                        "result" to result.name,
                        "formalExchangeConnected" to false,
                        "sessions" to network.sessions.status.name,
                    )
                    assertEquals(AndroidCookieImportResult.Applied, result)
                    network.client.newCall(Request.Builder().url(server.url("/who")).build()).execute().use { actual ->
                        actual.body.string()
                        report(
                            "actual-production-managed-new-group",
                            "http" to actual.code,
                            "nativeMatchesDecryptedPayload" to cookie(native, url, auth, decrypted.decodeToString()),
                        )
                        assertEquals(200, actual.code)
                    }
                    gate("after-first-managed-new-group-request")
                } finally {
                    set(native, url, "$auth=; Path=/; Max-Age=0")
                    set(native, url, "$shadow=; Path=/; Max-Age=0")
                    set(native, url, "$sentinel=; Path=/; Max-Age=0")
                    SessionApplicationResearch.main { native.flush() }
                }
            }
        } finally {
            assertTrue(secure.compareAndSet(key, raw, null))
            report("cold-research-cleanup", "dedicatedMaterialRemoved" to (secure.read(key) == null))
        }
    }
}
