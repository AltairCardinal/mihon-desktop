package eu.kanade.tachiyomi.network

import android.os.Process
import android.util.AtomicFile
import android.webkit.CookieManager
import androidx.test.platform.app.InstrumentationRegistry
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewFeature
import eu.kanade.tachiyomi.network.SessionApplicationResearch.cookie
import eu.kanade.tachiyomi.network.SessionApplicationResearch.main
import eu.kanade.tachiyomi.network.SessionApplicationResearch.ready
import eu.kanade.tachiyomi.network.SessionApplicationResearch.report
import eu.kanade.tachiyomi.network.SessionApplicationResearch.set
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Provider feasibility probe. Each method runs in a separate process with the same isolated app data. */
class AndroidHotProfileRetirementResearchTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val journal get() = AtomicFile(instrumentation.targetContext.filesDir.resolve("h1-research-routing"))

    @Test
    fun activateNewProfileWhileAnOldRequestIsInFlight() = runBlocking<Unit> {
        verifyEnvironment()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.url.encodedPath != "/delayed") return MockResponse(code = 404)
                    val oldRequest = request.headers["Cookie"].orEmpty().contains("$SID=old")
                    entered.countDown()
                    if (!release.await(15, TimeUnit.SECONDS) || !oldRequest) return MockResponse(code = 409)
                    return MockResponse.Builder().code(200)
                        .addHeader("Set-Cookie", "$SID=late; Path=/; Max-Age=3600; HttpOnly; SameSite=Lax")
                        .build()
                }
            }
            server.start()
            val url = server.url("/")
            val old = newProfile(RETIRED, url, "old")
            val active = newProfile(ACTIVE, url, "new")
            writeRouting(url, active = RETIRED, pendingRetirement = "")
            val oldClient = OkHttpClient.Builder().cookieJar(SessionApplicationResearch.NativeJar { old }).build()
            val response = async(Dispatchers.IO) {
                oldClient.newCall(Request.Builder().url(url.resolve("/delayed")!!).build()).execute().use { it.code }
            }
            try {
                assertTrue("Old profile request should already be in flight", entered.await(15, TimeUnit.SECONDS))
                writeRouting(url, active = ACTIVE, pendingRetirement = RETIRED)
            } finally {
                release.countDown()
            }
            assertEquals(200, response.await())
            main {
                assertTrue(cookie(old, url, SID, "late"))
                assertTrue(cookie(active, url, SID, "new"))
                assertFalse(cookie(active, url, SID, "late"))
                old.flush()
                active.flush()
            }
            report("h1-active-route-persisted", "pid" to Process.myPid())
            // The provider writes named-profile registration independently of CookieManager.flush().
            delay(15_000)
        }
    }

    @Test
    fun expireOnlyTheRetiredProfileMaterialThenInterrupt() = runBlocking<Unit> {
        verifyEnvironment()
        val url = readRouting()
        val retired = existingProfile(RETIRED)
        assertTrue(main { cookie(retired, url, SID, "late") })
        assertTrue(set(retired, url, "$SID=; Path=/; Max-Age=0"))
        main {
            retired.flush()
            assertNoManagedMaterial(retired, url)
            assertTrue(cookie(retired, url, THEME, RETIRED))
        }
        instrumentation.targetContext.filesDir.resolve("h1-research-interrupted-pid")
            .writeText(Process.myPid().toString(), Charsets.UTF_8)
        report("h1-retired-cookie-cleared-before-interruption", "pid" to Process.myPid())
        Process.killProcess(Process.myPid())
        delay(1_000)
        error("The research process did not stop after the checkpoint")
    }

    @Test
    fun restartReadsTheSameRouteAndFindsOnlyTheActiveSession() = runBlocking<Unit> {
        verifyEnvironment()
        val context = instrumentation.targetContext
        val interrupted = context.filesDir.resolve("h1-research-interrupted-pid").readText(Charsets.UTF_8).toInt()
        assertNotEquals("A new app process must recover the pending route", interrupted, Process.myPid())
        val url = readRouting()
        val retired = existingProfile(RETIRED)
        val active = existingProfile(ACTIVE)
        main {
            assertNoManagedMaterial(retired, url)
            assertTrue(cookie(retired, url, THEME, RETIRED))
            assertTrue(cookie(active, url, SID, "new"))
            assertFalse(cookie(active, url, SID, "late"))
            assertTrue(cookie(active, url, THEME, ACTIVE))
        }
        report("h1-retirement-recovered", "pid" to Process.myPid())
    }

    private suspend fun verifyEnvironment() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("rs03cLabel") == "h1-profile-retirement")
        ready()
        assertTrue(main { WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE) })
    }

    private fun newProfile(name: String, url: HttpUrl, value: String): CookieManager {
        val manager = main { ProfileStore.getInstance().getOrCreateProfile(name).cookieManager }
        assertTrue(set(manager, url, "$SID=$value; Path=/; Max-Age=3600; HttpOnly; SameSite=Lax"))
        assertTrue(set(manager, url, "$THEME=$name; Path=/; Max-Age=3600"))
        return manager
    }

    private fun existingProfile(name: String): CookieManager = main {
        val store = ProfileStore.getInstance()
        assertTrue(name in store.allProfileNames)
        requireNotNull(store.getProfile(name)).cookieManager
    }

    private fun assertNoManagedMaterial(manager: CookieManager, url: HttpUrl) {
        assertFalse(manager.getCookie(url.toString()).orEmpty().split(';').any { it.trim().startsWith("$SID=") })
    }

    private fun writeRouting(url: HttpUrl, active: String, pendingRetirement: String) {
        val file = journal
        val stream = file.startWrite()
        try {
            stream.write("$active\n$pendingRetirement\n$url".encodeToByteArray())
            file.finishWrite(stream)
        } catch (error: Exception) {
            file.failWrite(stream)
            throw error
        }
    }

    private fun readRouting(): HttpUrl {
        val (active, pendingRetirement, url) = journal.readFully().decodeToString().split('\n')
        assertEquals(ACTIVE, active)
        assertEquals(RETIRED, pendingRetirement)
        return url.toHttpUrl()
    }

    private companion object {
        const val RETIRED = "mihon_h1_retire"
        const val ACTIVE = "mihon_h1_active"
        const val SID = "mihon_h1_sid"
        const val THEME = "mihon_h1_theme"
    }
}
