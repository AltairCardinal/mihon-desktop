package eu.kanade.tachiyomi.network

import android.webkit.CookieManager
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class AndroidCookieImportInstrumentationTest {
    @Test
    fun productionImportChangesActualManagedHttpFrom401To200() = runBlocking {
        val network = Injekt.get<NetworkHelper>()
        withTimeout(10_000) { while (network.sessions.status != AndroidCookieSessionStatus.Ready) delay(10) }
        MockWebServer().also { it.start() }.use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = MockResponse.Builder()
                    .code(if (request.headers["Cookie"].orEmpty().contains("rs03_import=fixed")) 200 else 401)
                    .body("fixture").build()
            }
            val url = server.url("/")
            clear(url.toString())
            try {
                network.client.newCall(Request.Builder().url(url).build()).execute().use { assertEquals(401, it.code) }
                val expiry = (System.currentTimeMillis() / 1000 + 3600) * 1000
                val cookie = SessionCookie(
                    "rs03_import", "fixed", url.host, true, "/", expiry, false, true,
                    SessionCookieSameSite.LAX, partitionKnowledge = CookiePartitionKnowledge.UNPARTITIONED,
                )
                assertEquals(
                    AndroidCookieImportResult.Applied,
                    network.sessions.applyPatch(CookieScope("import", setOf(url.host)), listOf(cookie)),
                )
                network.client.newCall(Request.Builder().url(url).build()).execute().use { assertEquals(200, it.code) }
            } finally {
                clear(url.toString())
            }
        }
    }

    private fun clear(url: String) {
        val done = CountDownLatch(1)
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            CookieManager.getInstance().setCookie(url, "rs03_import=; Path=/; Max-Age=0") { done.countDown() }
        }
        assertTrue(done.await(10, TimeUnit.SECONDS))
    }
}
