package eu.kanade.tachiyomi.network

import android.webkit.CookieManager
import androidx.test.platform.app.InstrumentationRegistry
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.Cache
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.EventListener
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Calls the production DI clients and actual Bridge -> AndroidCookieJar -> system CookieManager. */
class AndroidHttpCookieGuardInstrumentationTest {
    @Test
    fun partitionedHeaderRejectsCompleteManagedResponseBeforeAnySystemWrite() {
        val network = Injekt.get<NetworkHelper>()
        MockWebServer().also { it.start() }.use { server ->
            val url = server.url("/guard")
            clear(url.toString(), "rs03_guard")
            try {
                for (client in listOf(network.client, network.nonCloudflareClient)) {
                    server.enqueue(
                        MockResponse.Builder()
                            .addHeader("Set-Cookie", "rs03_guard=fixed; HttpOnly; Path=/")
                            .addHeader("Set-Cookie", "rs03_partition=fixed; Secure; Partitioned; Path=/")
                            .body("fixture").build(),
                    )
                    assertThrows(IOException::class.java) {
                        client.newCall(Request.Builder().url(url).build()).execute().close()
                    }
                    assertFalse(
                        "Ordinary member of rejected group must not be written",
                        network.cookieJar.get(url).any {
                            it.name == "rs03_guard"
                        },
                    )
                }
            } finally {
                clear(url.toString(), "rs03_guard")
                clear(url.toString(), "rs03_partition")
            }
        }
    }

    @Test
    fun ordinaryRedirectsAndApplicationResponseRewritesKeepSingleBridgeSemantics() {
        val network = Injekt.get<NetworkHelper>()
        MockWebServer().also { it.start() }.use { server ->
            val url = server.url("/")
            val names = listOf("rs03_hop", "rs03_final", "rs03_forged")
            names.forEach { clear(url.toString(), it) }
            try {
                server.enqueue(
                    MockResponse.Builder().code(302).addHeader("Location", "/final")
                        .addHeader("Set-Cookie", "rs03_hop=Partitioned; Path=/; HttpOnly; SameSite=Lax").build(),
                )
                server.enqueue(
                    MockResponse.Builder().body("ordinary")
                        .addHeader("Set-Cookie", "rs03_final=fixed; Path=/; HttpOnly; SameSite=Strict").build(),
                )
                val client = network.client.newBuilder().addInterceptor { chain ->
                    chain.proceed(chain.request()).newBuilder()
                        .addHeader("Set-Cookie", "rs03_forged=fixed; Partitioned; Path=/").build()
                }.build()
                client.newCall(Request.Builder().url(url).build()).execute().use { assertEquals(200, it.code) }
                val view = network.cookieJar.exportSession(CookieScope("redirect", setOf(url.host)), setOf(url))
                    as AndroidCookieExportResult.Exported
                assertEquals(SessionCookieSameSite.LAX, view.snapshot.cookies.single { it.name == "rs03_hop" }.sameSite)
                assertEquals(
                    SessionCookieSameSite.STRICT,
                    view.snapshot.cookies.single {
                        it.name == "rs03_final"
                    }.sameSite,
                )
                assertFalse(view.snapshot.cookies.any { it.name == "rs03_forged" })
                assertEquals(2, server.requestCount)
            } finally {
                names.forEach { clear(url.toString(), it) }
            }
        }
    }

    @Test fun storedCacheMixedGroupIsRejectedBeforeBridge() = cachedMixedGroup(revalidate = false)

    @Test fun merged304MixedGroupIsRejectedBeforeBridge() = cachedMixedGroup(revalidate = true)

    private fun cachedMixedGroup(revalidate: Boolean) = withCache { cache ->
        val network = Injekt.get<NetworkHelper>()
        MockWebServer().also { it.start() }.use { server ->
            val url = server.url("/cached")
            clear(url.toString(), "rs03_cached")
            try {
                server.enqueue(
                    MockResponse.Builder().body("cached fixture")
                        .addHeader("Cache-Control", "public, max-age=${if (revalidate) 0 else 600}")
                        .addHeader("ETag", "fixed")
                        .addHeader("Set-Cookie", "rs03_cached=fixed; HttpOnly; Path=/")
                        .addHeader("Set-Cookie", "rs03_cache_partition=fixed; Partitioned; Secure; Path=/").build(),
                )
                val privateClient = network.nonCloudflareClient.newBuilder().cache(cache)
                    .cookieJar(CookieJar.NO_COOKIES).build()
                privateClient.newCall(Request.Builder().url(url).build()).execute().use { it.body.string() }
                if (revalidate) server.enqueue(MockResponse.Builder().code(304).build())
                val managed = network.nonCloudflareClient.newBuilder().cache(cache).build()
                assertThrows(IOException::class.java) {
                    managed.newCall(Request.Builder().url(url).build()).execute().close()
                }
                assertFalse(network.cookieJar.get(url).any { it.name == "rs03_cached" })
                assertEquals(if (revalidate) 2 else 1, server.requestCount)
            } finally {
                clear(url.toString(), "rs03_cached")
            }
        }
    }

    @Test
    fun ordinary304AndStoredCachePreserveSystemAttributes() = withCache { cache ->
        val network = Injekt.get<NetworkHelper>()
        MockWebServer().also { it.start() }.use { server ->
            val url = server.url("/ordinary-cache")
            val names = listOf("rs03_cache_old", "rs03_cache_fresh")
            names.forEach { clear(url.toString(), it) }
            try {
                server.enqueue(
                    MockResponse.Builder().body("body").addHeader("Cache-Control", "public, max-age=0")
                        .addHeader("ETag", "fixed")
                        .addHeader("Set-Cookie", "rs03_cache_old=fixed; Path=/; SameSite=Strict").build(),
                )
                server.enqueue(
                    MockResponse.Builder().code(304).addHeader("Cache-Control", "public, max-age=600")
                        .addHeader("Set-Cookie", "rs03_cache_fresh=fixed; Path=/; SameSite=Lax").build(),
                )
                val client = network.nonCloudflareClient.newBuilder().cache(cache).build()
                repeat(3) {
                    client.newCall(Request.Builder().url(url).build()).execute().use {
                        assertEquals("body", it.body.string())
                    }
                }
                assertEquals(2, server.requestCount)
                val result = network.cookieJar.exportSession(CookieScope("cache", setOf(url.host)), setOf(url))
                    as AndroidCookieExportResult.Exported
                assertEquals(
                    SessionCookieSameSite.STRICT,
                    result.snapshot.cookies.single {
                        it.name == names[0]
                    }.sameSite,
                )
                assertEquals(SessionCookieSameSite.LAX, result.snapshot.cookies.single { it.name == names[1] }.sameSite)
            } finally {
                names.forEach { clear(url.toString(), it) }
            }
        }
    }

    @Test
    fun concurrentCallsRejectOnlyTheirOwnMixedGroup() {
        val network = Injekt.get<NetworkHelper>()
        MockWebServer().also { it.start() }.use { server ->
            val arrivals = CountDownLatch(2)
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    arrivals.countDown()
                    check(arrivals.await(10, TimeUnit.SECONDS))
                    return if (request.url.encodedPath == "/blocked") {
                        MockResponse.Builder().body("blocked")
                            .addHeader("Set-Cookie", "rs03_concurrent_blocked=fixed; Path=/")
                            .addHeader("Set-Cookie", "partition=fixed; Partitioned; Path=/").build()
                    } else {
                        MockResponse.Builder().body("ordinary")
                            .addHeader("Set-Cookie", "rs03_concurrent_good=fixed; Path=/; SameSite=Strict").build()
                    }
                }
            }
            val url = server.url("/")
            val names = listOf("rs03_concurrent_good", "rs03_concurrent_blocked", "partition")
            names.forEach { clear(url.toString(), it) }
            val executor = Executors.newFixedThreadPool(2)
            try {
                val rejected = executor.submit<Boolean> {
                    try {
                        network.client.newCall(Request.Builder().url(server.url("/blocked")).build()).execute().close()
                        false
                    } catch (_: IOException) {
                        true
                    }
                }
                val ordinary = executor.submit<Int> {
                    network.client.newCall(Request.Builder().url(server.url("/ordinary")).build()).execute().use {
                        it.code
                    }
                }
                assertTrue(rejected.get(20, TimeUnit.SECONDS))
                assertEquals(200, ordinary.get(20, TimeUnit.SECONDS))
                assertTrue(network.cookieJar.get(url).any { it.name == "rs03_concurrent_good" })
                assertFalse(network.cookieJar.get(url).any { it.name == "rs03_concurrent_blocked" })
            } finally {
                executor.shutdownNow()
                assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS))
                names.forEach { clear(url.toString(), it) }
            }
        }
    }

    @Test
    fun privateNestedAndReconfiguredClientsCannotClaimManagedOwnership() {
        val network = Injekt.get<NetworkHelper>()
        MockWebServer().also { it.start() }.use { server ->
            val url = server.url("/")
            clear(url.toString(), "rs03_boundary")
            var privateWrites = 0
            val privateJar = object : CookieJar {
                override fun loadForRequest(url: HttpUrl): List<Cookie> = emptyList()
                override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
                    privateWrites += cookies.size
                }
            }
            fun enqueue() = server.enqueue(
                MockResponse.Builder().body("fixture")
                    .addHeader("Set-Cookie", "rs03_boundary=fixed; Path=/")
                    .addHeader("Set-Cookie", "private_partition=fixed; Partitioned; Path=/").build(),
            )
            val nested = network.client.newBuilder().cookieJar(privateJar).build()
            try {
                enqueue()
                enqueue()
                val outer = network.client.newBuilder().addInterceptor { chain ->
                    nested.newCall(Request.Builder().url(url).build()).execute().close()
                    chain.proceed(chain.request())
                }.build()
                assertThrows(IOException::class.java) {
                    outer.newCall(Request.Builder().url(url).build()).execute().close()
                }
                assertEquals(2, privateWrites)
                assertFalse(network.cookieJar.get(url).any { it.name == "rs03_boundary" })
                val reordered = network.client.newBuilder().apply {
                    networkInterceptors().add(0, okhttp3.Interceptor { chain -> chain.proceed(chain.request()) })
                }.build()
                val replaced = network.client.newBuilder().eventListener(EventListener.NONE).build()
                val bare = OkHttpClient.Builder().cookieJar(network.cookieJar).build()
                for (client in listOf(reordered, replaced, bare)) {
                    enqueue()
                    client.newCall(Request.Builder().url(url).build()).execute().use { assertEquals(200, it.code) }
                    assertTrue(network.cookieJar.get(url).any { it.name == "rs03_boundary" })
                    clear(url.toString(), "rs03_boundary")
                    clear(url.toString(), "private_partition")
                }
                bare.connectionPool.evictAll()
                bare.dispatcher.executorService.shutdown()
            } finally {
                clear(url.toString(), "rs03_boundary")
                clear(url.toString(), "private_partition")
            }
        }
    }

    private fun withCache(action: (Cache) -> Unit) {
        val directory =
            File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "rs03-${UUID.randomUUID()}")
        try {
            Cache(directory, 1024 * 1024).use(action)
        } finally {
            directory.deleteRecursively()
        }
    }

    private fun clear(url: String, name: String) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val complete = CountDownLatch(1)
        var accepted = false
        instrumentation.runOnMainSync {
            CookieManager.getInstance().setCookie(url, "$name=; Path=/; Max-Age=0") {
                accepted = it
                complete.countDown()
            }
        }
        assertTrue(complete.await(10, TimeUnit.SECONDS))
        assertTrue(accepted)
    }
}
