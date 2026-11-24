package eu.kanade.tachiyomi.network

import android.os.Handler
import android.os.Looper
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class AndroidCookieChangesInstrumentationTest {
    @Test fun hostClearInvalidatesAnEarlierCapture() = runBlocking {
        ready()
        MockWebServer().also { it.start() }.use { server ->
            val url = server.url("/")
            seed(url)
            val watch = AndroidCookieChanges.watch(
                CookieScope("clear-stale", setOf(url.host)),
                CookieKey("rs03c", url.host, "/"),
                url,
            )!!
            val before = AndroidCookieChanges.begin(watch)
            eu.kanade.tachiyomi.ui.webview.clearSourceBrowserCookies(Injekt.get(), url)
            assertEquals(
                AndroidCookieObservation.Stale,
                AndroidCookieChanges.collect(
                    watch,
                    before,
                    Injekt.get<NetworkHelper>().cookieJar,
                ),
            )
        }
    }

    @Test fun deepPageHostClearVerifiesTheDeclaredKey() = runBlocking {
        ready()
        MockWebServer().also { it.start() }.use { server ->
            val url = server.url("/")
            seed(url)
            val watch = AndroidCookieChanges.watch(
                CookieScope("clear-exact", setOf(url.host)),
                CookieKey("rs03c", url.host, "/"),
                url,
            )!!
            eu.kanade.tachiyomi.ui.webview.clearSourceBrowserCookies(Injekt.get(), server.url("/catalog/item"))
            val result = AndroidCookieChanges.collect(
                watch,
                AndroidCookieChanges.begin(watch),
                Injekt.get<NetworkHelper>().cookieJar,
            )
            assertTrue(result is AndroidCookieObservation.Observed)
            assertEquals(
                AndroidCookieObservationKind.ExplicitDelete,
                (result as AndroidCookieObservation.Observed).kind,
            )
            val jar = Injekt.get<NetworkHelper>().cookieJar
            server.enqueue(
                MockResponse.Builder().body("fixture")
                    .addHeader("Set-Cookie", "rs03c=later; Path=/; Max-Age=3600; HttpOnly; SameSite=Lax").build(),
            )
            Injekt.get<NetworkHelper>().client.newCall(Request.Builder().url(url).build()).execute().close()
            withTimeout(10_000) {
                while (AndroidCookieChanges.collect(watch, AndroidCookieChanges.begin(watch), jar) ==
                    AndroidCookieObservation.Busy
                ) {
                    delay(10)
                }
            }
            assertTrue(AndroidCookieChanges.events(watch).events.any { it.explicitDelete })
        }
    }

    @Test fun realHiddenFormReturnMarksDirtyWithoutAuthenticatingAnAccount() = runBlocking {
        ready()
        val network = Injekt.get<NetworkHelper>()
        MockWebServer().also { it.start() }.use { server ->
            val url = server.url("/")
            set(url, "rs03c=; Path=/; Max-Age=0")
            set(url, "cf_clearance=; Path=/; Max-Age=0")
            val watch = AndroidCookieChanges.watch(
                CookieScope("form-return", setOf(url.host)),
                CookieKey("rs03c", url.host, "/"),
                url,
            )!!
            val original = AndroidCookieChanges.begin(watch)
            val calls = AtomicInteger()
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.method == "POST") {
                        return MockResponse.Builder().body("signed in")
                            .addHeader("Set-Cookie", "rs03c=fixed; Path=/; HttpOnly; SameSite=Lax; Max-Age=3600")
                            .addHeader("Set-Cookie", "cf_clearance=fixed; Path=/; Max-Age=3600").build()
                    }
                    if (request.headers["Cookie"].orEmpty().contains("rs03c=fixed")) {
                        return MockResponse.Builder()
                            .body("authorized").build()
                    }
                    val html = "<div id=\"challenge-error-title\">fixture</div>" +
                        "<form method=post action=/login><button>test session</button></form>" +
                        "<script>document.forms[0].submit()</script>"
                    calls.incrementAndGet()
                    return MockResponse.Builder().code(403).addHeader("Server", "cloudflare").body(html).build()
                }
            }
            network.client.newCall(Request.Builder().url(url).build()).execute().use { assertEquals(200, it.code) }
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            assertTrue(calls.get() >= 2)
            assertTrue(
                AndroidCookieChanges.events(watch).events.any {
                    it.origin == AndroidCookieChangeOrigin.WebViewReturn
                },
            )
            assertEquals(
                AndroidCookieObservation.Stale,
                AndroidCookieChanges.collect(
                    watch,
                    original,
                    network.cookieJar,
                ),
            )
            val result = AndroidCookieChanges.collect(
                watch,
                AndroidCookieChanges.begin(watch),
                network.cookieJar,
            ) as AndroidCookieObservation.Observed
            assertEquals(AndroidCookieObservationKind.Present, result.kind)
            assertEquals("Unknown", result.account)
        }
    }

    @Test fun productionHttpSaveMarksDirtyAndIsRecapturedFromNative() = runBlocking {
        val network = Injekt.get<NetworkHelper>()
        withTimeout(10_000) { while (network.sessions.status != AndroidCookieSessionStatus.Ready) delay(10) }
        MockWebServer().also { it.start() }.use { server ->
            val url = server.url("/")
            val watch = AndroidCookieChanges.watch(
                CookieScope("changes-http", setOf(url.host)),
                CookieKey("rs03c", url.host, "/"),
                url,
            )!!
            server.enqueue(
                MockResponse.Builder().body("fixture")
                    .addHeader("Set-Cookie", "rs03c=fixed; Path=/; HttpOnly; SameSite=Lax; Max-Age=3600").build(),
            )
            network.client.newCall(Request.Builder().url(url).build()).execute().close()
            val native = network.cookieJar.exportSession(watch.scope, setOf(url)) as AndroidCookieExportResult.Exported
            assertTrue(
                native.snapshot.cookies.any {
                    it.name == "rs03c" &&
                        it.value == "fixed"
                },
            )
            assertTrue(
                AndroidCookieChanges.events(watch).events.any {
                    it.origin == AndroidCookieChangeOrigin.JarWrite
                },
            )
            val captured = AndroidCookieChanges.collect(watch, AndroidCookieChanges.begin(watch), network.cookieJar)
            assertTrue(captured is AndroidCookieObservation.Observed)
            assertEquals(AndroidCookieObservationKind.Present, (captured as AndroidCookieObservation.Observed).kind)
            assertEquals("Unknown", captured.account)
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                android.webkit.CookieManager.getInstance().setCookie(url.toString(), "rs03c=; Path=/; Max-Age=0")
            }
        }
    }

    @Test fun absentUnauthorizedAndExpiredAreNotExplicitDeletes() = runBlocking {
        ready()
        val network = Injekt.get<NetworkHelper>()
        MockWebServer().also { it.start() }.use { server ->
            val url = server.url("/")
            set(url, "rs03c=; Path=/; Max-Age=0")
            val watch = AndroidCookieChanges.watch(
                CookieScope("non-revoke", setOf(url.host)),
                CookieKey("rs03c", url.host, "/"),
                url,
            )!!
            server.enqueue(MockResponse.Builder().code(401).build())
            network.client.newCall(Request.Builder().url(url).build()).execute().close()
            fun observed() = AndroidCookieChanges.collect(
                watch,
                AndroidCookieChanges.begin(watch),
                network.cookieJar,
            ) as AndroidCookieObservation.Observed
            assertEquals(AndroidCookieObservationKind.Absent, observed().kind)
            set(url, "rs03c=fixed; Path=/; Max-Age=1")
            assertEquals(AndroidCookieObservationKind.Present, observed().kind)
            delay(1500)
            assertEquals(AndroidCookieObservationKind.Expired, observed().kind)
            set(url, "deep=fixed; Path=/private; Max-Age=3600")
            val uncovered = AndroidCookieChanges.watch(
                CookieScope("uncovered", setOf(url.host)),
                CookieKey("deep", url.host, "/private"),
                server.url("/elsewhere"),
            )!!
            val missing = AndroidCookieChanges.collect(
                uncovered,
                AndroidCookieChanges.begin(uncovered),
                network.cookieJar,
            ) as AndroidCookieObservation.Observed
            assertEquals(AndroidCookieObservationKind.Absent, missing.kind)
            val old = AndroidCookieChanges.begin(watch)
            InstrumentationRegistry.getInstrumentation().runOnMainSync { network.cookieJar.removeAll() }
            server.enqueue(
                MockResponse.Builder().body("fixture")
                    .addHeader("Set-Cookie", "rs03c=later; Path=/; Max-Age=3600; HttpOnly; SameSite=Lax").build(),
            )
            Injekt.get<NetworkHelper>().client.newCall(Request.Builder().url(url).build()).execute().close()
            assertEquals(AndroidCookieObservation.Stale, AndroidCookieChanges.collect(watch, old, network.cookieJar))
            withTimeout(10_000) {
                while (AndroidCookieChanges.collect(
                        watch,
                        AndroidCookieChanges.begin(watch),
                        network.cookieJar,
                    ) == AndroidCookieObservation.Busy
                ) {
                    delay(10)
                }
            }
            assertEquals(AndroidCookieObservationKind.Present, observed().kind)
        }
    }

    @Test fun actualScreenModelDeepClearVerifiesTheDeclaredKey() = runBlocking {
        ready()
        MockWebServer().also { it.start() }.use { server ->
            val url = server.url("/")
            seed(url)
            val watch = AndroidCookieChanges.watch(
                CookieScope("screen-model-clear", setOf(url.host)),
                CookieKey("rs03c", url.host, "/"),
                url,
            )!!
            val model = eu.kanade.tachiyomi.ui.webview.WebViewScreenModel(null)
            model.clearCookies(
                InstrumentationRegistry.getInstrumentation().targetContext,
                server.url("/catalog/item").toString(),
            ).join()
            val jar = Injekt.get<NetworkHelper>().cookieJar
            var observed: AndroidCookieObservation
            withTimeout(10_000) {
                do {
                    observed = AndroidCookieChanges.collect(watch, AndroidCookieChanges.begin(watch), jar)
                    if (observed == AndroidCookieObservation.Busy) delay(10)
                } while (observed == AndroidCookieObservation.Busy)
            }
            assertEquals(
                AndroidCookieObservationKind.ExplicitDelete,
                (
                    AndroidCookieChanges.collect(watch, AndroidCookieChanges.begin(watch), jar)
                        as AndroidCookieObservation.Observed
                    ).kind,
            )
            model.onDispose()
            AndroidCookieChanges.close(watch)
        }
    }

    @Test fun copyMangaWebViewClearRemovesRootDomainToken() = runBlocking {
        ready()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val website = "https://www.copy4000.com/".toHttpUrl()
        val chapter = website.resolve("/comic/example")!!
        val api = "https://api.copy4000.com/".toHttpUrl()
        val otherPath = website.resolve("/private/")!!
        val manager = android.webkit.CookieManager.getInstance()
        val model = eu.kanade.tachiyomi.ui.webview.WebViewScreenModel(null)
        fun pairs(url: HttpUrl) = manager.getCookie(url.toString()).orEmpty().split("; ").toSet()
        try {
            set(website, "token=website-fixture; Domain=copy4000.com; Path=/; Max-Age=2592000")
            set(chapter, "token=chapter-fixture; Path=/comic; Secure; HttpOnly; Max-Age=3600")
            set(api, "token=sibling-fixture; Path=/; Max-Age=3600")
            set(otherPath, "recovery=private-fixture; Domain=copy4000.com; Path=/private/; Max-Age=3600")
            set(website, "partition=local-fixture; Path=/; Secure; SameSite=None; Partitioned; Max-Age=3600")
            assertTrue("token=website-fixture" in pairs(chapter))
            assertTrue("token=chapter-fixture" in pairs(chapter))
            assertTrue("token=website-fixture" in pairs(api))
            assertTrue("partition=local-fixture" in pairs(chapter))

            model.clearCookies(context, chapter.toString()).join()

            assertFalse("Website token still visible from the chapter", "token=website-fixture" in pairs(chapter))
            assertFalse("Host-only token still visible from the chapter", "token=chapter-fixture" in pairs(chapter))
            assertFalse("Website token still visible from sibling origin", "token=website-fixture" in pairs(api))
            assertTrue("token=sibling-fixture" in pairs(api))
            assertTrue("recovery=private-fixture" in pairs(otherPath))
            assertTrue("partition=local-fixture" in pairs(chapter))
        } finally {
            model.onDispose()
            set(website, "token=; Domain=copy4000.com; Path=/; Max-Age=0")
            set(chapter, "token=; Path=/comic; Secure; HttpOnly; Max-Age=0")
            set(api, "token=; Path=/; Max-Age=0")
            set(otherPath, "recovery=; Domain=copy4000.com; Path=/private/; Max-Age=0")
            set(website, "partition=; Path=/; Secure; SameSite=None; Partitioned; Max-Age=0")
        }
    }

    @Test fun disjointSiteHostOnlyWriteDoesNotCancelClearAndSameHostWriteSupersedesIt() = runBlocking {
        ready()
        val network = Injekt.get<NetworkHelper>()
        val jar = network.cookieJar
        MockWebServer().also { it.start() }.use { serverA ->
            MockWebServer().also { it.start() }.use { serverB ->
                val urlA = "http://127.0.0.1:${serverA.port}/".toHttpUrl()
                val urlB = "http://localhost:${serverB.port}/".toHttpUrl()
                set(urlA, "rs03c_a=from_a; Path=/; HttpOnly; SameSite=Lax; Max-Age=3600")
                set(urlB, "rs03c_b=; Path=/; Max-Age=0")
                val watchA = AndroidCookieChanges.watch(
                    CookieScope("disjoint-clear-a", setOf(urlA.host)),
                    CookieKey("rs03c_a", urlA.host, "/"),
                    urlA,
                )!!
                val watchB = AndroidCookieChanges.watch(
                    CookieScope("disjoint-clear-b", setOf(urlB.host)),
                    CookieKey("rs03c_b", urlB.host, "/"),
                    urlB,
                )!!
                try {
                    val mainEntered = CountDownLatch(1)
                    val mainRelease = CountDownLatch(1)
                    Handler(Looper.getMainLooper()).post {
                        mainEntered.countDown()
                        mainRelease.await(10, TimeUnit.SECONDS)
                    }
                    assertTrue(mainEntered.await(5, TimeUnit.SECONDS))

                    val clearA = async(Dispatchers.Default) {
                        eu.kanade.tachiyomi.ui.webview.clearSourceBrowserCookies(network, urlA)
                    }
                    withTimeout(5_000) {
                        while (AndroidCookieChanges.collect(watchA, AndroidCookieChanges.begin(watchA), jar) !=
                            AndroidCookieObservation.Busy
                        ) {
                            delay(5)
                        }
                    }

                    serverB.enqueue(
                        MockResponse.Builder()
                            .body("site-b")
                            .addHeader(
                                "Set-Cookie",
                                "rs03c_b=from_b; Path=/; HttpOnly; SameSite=Lax; Max-Age=3600",
                            )
                            .build(),
                    )
                    val writeB = async(Dispatchers.IO) {
                        network.client.newCall(Request.Builder().url(urlB).build()).execute().use { it.code }
                    }
                    withTimeout(5_000) {
                        while (AndroidCookieChanges.collect(watchB, AndroidCookieChanges.begin(watchB), jar) !=
                            AndroidCookieObservation.Busy
                        ) {
                            delay(5)
                        }
                    }

                    mainRelease.countDown()
                    clearA.await()
                    assertEquals(200, writeB.await())

                    var observedA: AndroidCookieObservation
                    var observedB: AndroidCookieObservation
                    withTimeout(10_000) {
                        do {
                            observedA = AndroidCookieChanges.collect(watchA, AndroidCookieChanges.begin(watchA), jar)
                            observedB = AndroidCookieChanges.collect(watchB, AndroidCookieChanges.begin(watchB), jar)
                            if (observedA == AndroidCookieObservation.Busy ||
                                observedB == AndroidCookieObservation.Busy
                            ) {
                                delay(10)
                            }
                        } while (observedA == AndroidCookieObservation.Busy ||
                            observedB == AndroidCookieObservation.Busy
                        )
                    }

                    assertEquals(
                        AndroidCookieObservationKind.ExplicitDelete,
                        (observedA as AndroidCookieObservation.Observed).kind,
                    )
                    val presentB = observedB as AndroidCookieObservation.Observed
                    assertEquals(AndroidCookieObservationKind.Present, presentB.kind)
                    assertEquals("from_b", presentB.cookie?.value)
                    assertTrue(AndroidCookieChanges.events(watchA).events.any { it.explicitDelete })
                    assertFalse(AndroidCookieChanges.events(watchB).events.any { it.explicitDelete })

                    serverB.enqueue(MockResponse.Builder().body("ok").build())
                    network.client.newCall(Request.Builder().url(urlB).build()).execute().close()
                    serverB.takeRequest()
                    val verifyB = serverB.takeRequest()
                    assertTrue(verifyB.headers["Cookie"].orEmpty().contains("rs03c_b=from_b"))

                    // Intersecting newer write on the same host supersedes the in-flight clear.
                    set(urlA, "rs03c_a=before_clear; Path=/; HttpOnly; SameSite=Lax; Max-Age=3600")
                    val mainEntered2 = CountDownLatch(1)
                    val mainRelease2 = CountDownLatch(1)
                    Handler(Looper.getMainLooper()).post {
                        mainEntered2.countDown()
                        mainRelease2.await(10, TimeUnit.SECONDS)
                    }
                    assertTrue(mainEntered2.await(5, TimeUnit.SECONDS))

                    val clearASuperseded = async(Dispatchers.Default) {
                        runCatching {
                            eu.kanade.tachiyomi.ui.webview.clearSourceBrowserCookies(network, urlA)
                        }
                    }
                    withTimeout(5_000) {
                        while (AndroidCookieChanges.collect(watchA, AndroidCookieChanges.begin(watchA), jar) !=
                            AndroidCookieObservation.Busy
                        ) {
                            delay(5)
                        }
                    }
                    val duringClear = AndroidCookieChanges.begin(watchA)

                    serverA.enqueue(
                        MockResponse.Builder()
                            .body("site-a-new")
                            .addHeader(
                                "Set-Cookie",
                                "rs03c_a=newer_a; Path=/; HttpOnly; SameSite=Lax; Max-Age=3600",
                            )
                            .build(),
                    )
                    val writeA = async(Dispatchers.IO) {
                        network.client.newCall(Request.Builder().url(urlA).build()).execute().use { it.code }
                    }
                    withTimeout(5_000) {
                        while (AndroidCookieChanges.collect(watchA, duringClear, jar) !=
                            AndroidCookieObservation.Stale
                        ) {
                            delay(5)
                        }
                    }

                    mainRelease2.countDown()
                    val clearFailure = clearASuperseded.await().exceptionOrNull()
                    assertTrue(
                        "Same-host newer write must supersede in-flight clear",
                        clearFailure is IOException,
                    )
                    assertEquals(200, writeA.await())

                    var settledA: AndroidCookieObservation
                    withTimeout(10_000) {
                        do {
                            settledA = AndroidCookieChanges.collect(watchA, AndroidCookieChanges.begin(watchA), jar)
                            if (settledA == AndroidCookieObservation.Busy) delay(10)
                        } while (settledA == AndroidCookieObservation.Busy)
                    }
                    val finalA = settledA as AndroidCookieObservation.Observed
                    assertEquals(AndroidCookieObservationKind.Present, finalA.kind)
                    assertEquals("newer_a", finalA.cookie?.value)
                } finally {
                    set(urlA, "rs03c_a=; Path=/; Max-Age=0")
                    set(urlB, "rs03c_b=; Path=/; Max-Age=0")
                    AndroidCookieChanges.close(watchA)
                    AndroidCookieChanges.close(watchB)
                }
            }
        }
    }

    private suspend fun ready() {
        withTimeout(10_000) {
            while (Injekt.get<NetworkHelper>().sessions.status != AndroidCookieSessionStatus.Ready) delay(10)
        }
    }
    private fun seed(url: HttpUrl) = set(url, "rs03c=fixed; Path=/; HttpOnly; SameSite=Lax; Max-Age=3600")
    private fun set(url: HttpUrl, line: String) {
        val done = CountDownLatch(1)
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            android.webkit.CookieManager.getInstance().setCookie(
                url.toString(),
                line,
            ) { done.countDown() }
        }
        assertTrue(done.await(10, TimeUnit.SECONDS))
    }
}
