package mihon.desktop.network

import com.sun.net.httpserver.HttpServer
import eu.kanade.tachiyomi.network.CookiePartitionKnowledge
import eu.kanade.tachiyomi.network.CookieScope
import eu.kanade.tachiyomi.network.SessionCookieSameSite
import kotlinx.coroutines.runBlocking
import mihon.desktop.di.inMemoryDesktopPreferenceStore
import mihon.desktop.di.initDesktopDIForTest
import mihon.desktop.platform.DesktopNetworkHelper
import okhttp3.CacheControl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import org.junit.jupiter.api.Assertions.assertAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.Isolated
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.atomic.AtomicInteger

@Isolated
class DesktopCookieHttpKnowledgeTest {
    @Test
    fun `partitioned response rejects its complete batch before saving ordinary cookies`(
        @TempDir root: File,
    ) = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            exchange.responseHeaders.add("Set-Cookie", "ordinary=one; Path=/")
            exchange.responseHeaders.add("Set-Cookie", "isolated=two; Partitioned; Path=/")
            exchange.sendResponseHeaders(200, -1)
            exchange.close()
        }
        server.start()
        try {
            val context = initDesktopDIForTest(root, inMemoryDesktopPreferenceStore())
            try {
                val helper = Injekt.get<DesktopNetworkHelper>()
                val url = "http://127.0.0.1:${server.address.port}/".toHttpUrl()
                val client = helper.client.newBuilder().proxy(Proxy.NO_PROXY).build()
                assertThrows(IOException::class.java) {
                    client.newCall(Request.Builder().url(url).build()).execute().close()
                }
                assertEquals(
                    emptyList<Any>(),
                    helper.cookieJar.snapshot(CookieScope("partition", setOf(url.host))).cookies,
                )
            } finally {
                context.closeAndJoin()
            }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `unmanaged nested client and reordered network chain cannot claim raw attribute knowledge`(
        @TempDir root: File,
    ) = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            exchange.responseHeaders.add("Set-Cookie", "sid=one; Path=/")
            exchange.sendResponseHeaders(200, -1)
            exchange.close()
        }
        server.start()
        try {
            val context = initDesktopDIForTest(root, inMemoryDesktopPreferenceStore())
            try {
                val helper = Injekt.get<DesktopNetworkHelper>()
                val url = "http://127.0.0.1:${server.address.port}/".toHttpUrl()
                val nested = okhttp3.OkHttpClient.Builder().proxy(
                    Proxy.NO_PROXY,
                ).cookieJar(helper.client.cookieJar).build()
                val client = helper.client.newBuilder().proxy(Proxy.NO_PROXY).apply {
                    networkInterceptors().add(
                        0,
                        okhttp3.Interceptor { chain ->
                            nested.newCall(Request.Builder().url(url).build()).execute().close()
                            chain.proceed(chain.request())
                        },
                    )
                }.build()
                client.newCall(Request.Builder().url(url).build()).execute().close()
                val cookie = helper.cookieJar.snapshot(CookieScope("nested", setOf(url.host))).cookies.single()
                assertEquals(CookiePartitionKnowledge.UNKNOWN, cookie.partitionKnowledge)
                assertEquals(SessionCookieSameSite.UNKNOWN, cookie.sameSite)
                helper.cookieJar.clear()
                val rewritten = helper.client.newBuilder().proxy(Proxy.NO_PROXY).addInterceptor { chain ->
                    chain.proceed(chain.request()).newBuilder()
                        .header("Set-Cookie", "sid=forged; SameSite=Strict; Path=/").build()
                }.build()
                rewritten.newCall(Request.Builder().url(url).build()).execute().close()
                val retained = helper.cookieJar.snapshot(CookieScope("rewritten", setOf(url.host))).cookies.single()
                assertEquals("one", retained.value)
                assertEquals(CookiePartitionKnowledge.UNKNOWN, retained.partitionKnowledge)
                assertEquals(SessionCookieSameSite.UNKNOWN, retained.sameSite)
                nested.connectionPool.evictAll()
                nested.dispatcher.executorService.shutdown()
            } finally {
                context.closeAndJoin()
            }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `managed redirects preserve explicit absent SameSite and unpartitioned knowledge`(
        @TempDir root: File,
    ) = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/start") { exchange ->
            exchange.responseHeaders.add("Set-Cookie", "hop=one; Path=/")
            exchange.responseHeaders.add("Location", "/final")
            exchange.sendResponseHeaders(302, -1)
            exchange.close()
        }
        server.createContext("/final") { exchange ->
            exchange.responseHeaders.add("Set-Cookie", "sid=two; SameSite=Strict; Max-Age=3600; Path=/")
            exchange.sendResponseHeaders(200, -1)
            exchange.close()
        }
        server.start()
        try {
            val context = initDesktopDIForTest(root, inMemoryDesktopPreferenceStore())
            try {
                val helper = Injekt.get<DesktopNetworkHelper>()
                val url = "http://127.0.0.1:${server.address.port}/start".toHttpUrl()
                helper.client.newBuilder().proxy(
                    Proxy.NO_PROXY,
                ).build().newCall(Request.Builder().url(url).build()).execute().use {
                    assertEquals(200, it.code)
                }
                val cookies = helper.cookieJar.snapshot(CookieScope("redirect", setOf(url.host))).cookies.associateBy {
                    it.name
                }
                assertEquals(SessionCookieSameSite.UNSPECIFIED, cookies.getValue("hop").sameSite)
                assertEquals(CookiePartitionKnowledge.UNPARTITIONED, cookies.getValue("hop").partitionKnowledge)
                assertEquals(SessionCookieSameSite.STRICT, cookies.getValue("sid").sameSite)
                assertEquals(CookiePartitionKnowledge.UNPARTITIONED, cookies.getValue("sid").partitionKnowledge)
            } finally {
                context.closeAndJoin()
            }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `managed cache and conditional 304 retain raw attributes without a second value mutation`(
        @TempDir root: File,
    ) = runBlocking {
        val requests = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            requests.incrementAndGet()
            val conditional = exchange.requestHeaders.getFirst("If-None-Match") != null
            exchange.responseHeaders.add("ETag", "\"v1\"")
            exchange.responseHeaders.add("Cache-Control", if (conditional) "max-age=600" else "max-age=0")
            exchange.responseHeaders.add(
                "Set-Cookie",
                if (conditional) "sid=fresh; SameSite=Strict; Path=/" else "sid=old; Path=/",
            )
            val body = "cache fixture".toByteArray()
            exchange.sendResponseHeaders(if (conditional) 304 else 200, if (conditional) -1 else body.size.toLong())
            if (!conditional) exchange.responseBody.use { it.write(body) } else exchange.close()
        }
        server.start()
        try {
            val context = initDesktopDIForTest(root, inMemoryDesktopPreferenceStore())
            try {
                val helper = Injekt.get<DesktopNetworkHelper>()
                val url = "http://127.0.0.1:${server.address.port}/".toHttpUrl()
                val client = helper.client.newBuilder().proxy(Proxy.NO_PROXY).build()
                val request = Request.Builder().url(url).build()
                val scope = CookieScope("cache", setOf(url.host))
                val beforeRevision = helper.cookieJar.snapshot(scope).revision
                client.newCall(request).execute().use { response ->
                    assertEquals(200, response.code)
                    assertEquals(200, response.networkResponse?.code)
                    response.body.string()
                    assertEquals(beforeRevision + 2, helper.cookieJar.snapshot(scope).revision)
                }
                client.newCall(request).execute().use { response ->
                    assertEquals(200, response.code)
                    assertEquals(304, response.networkResponse?.code, "Second request must actually revalidate")
                    assertNotNull(response.cacheResponse, "The 304 must merge with a real cached response")
                    response.body.string()
                    val revalidated = helper.cookieJar.snapshot(scope)
                    val diagnostics = "After actual 304: Set-Cookie=${response.headers.values("Set-Cookie")}; " +
                        "cacheHeaders=${response.cacheResponse?.headers}; " +
                        "networkHeaders=${response.networkResponse?.headers}"
                    assertAll(
                        { assertEquals("fresh", revalidated.cookies.single().value, diagnostics) },
                        {
                            assertEquals(
                                SessionCookieSameSite.STRICT,
                                revalidated.cookies.single().sameSite,
                                diagnostics,
                            )
                        },
                        {
                            assertEquals(
                                CookiePartitionKnowledge.UNPARTITIONED,
                                revalidated.cookies.single().partitionKnowledge,
                            )
                        },
                        { assertEquals(beforeRevision + 4, revalidated.revision, diagnostics) },
                    )
                }
                val cachedRequest = request.newBuilder().cacheControl(CacheControl.FORCE_CACHE).build()
                val cacheReplayDiagnostics = client.newCall(cachedRequest).execute().use { response ->
                    assertEquals(
                        200,
                        response.code,
                        "Cache-only response: network=${response.networkResponse?.code}, " +
                            "cache=${response.cacheResponse?.code}",
                    )
                    assertNotNull(response.cacheResponse, "Cache-only consumption must have a real stored response")
                    assertNull(response.networkResponse, "Cache-only consumption must not make a network request")
                    // This real stale cache entry supplies the original response header.
                    // Cookie knowledge must describe the actual header consumed by Bridge.
                    assertEquals(listOf("sid=old; Path=/"), response.headers.values("Set-Cookie"))
                    response.body.string()
                    "After cache-only consumption: Set-Cookie=${response.headers.values("Set-Cookie")}; " +
                        "cacheHeaders=${response.cacheResponse?.headers}; " +
                        "networkHeaders=${response.networkResponse?.headers}"
                }
                assertEquals(2, requests.get(), "Cache-only consumption must leave the real network count unchanged")
                val snapshot = helper.cookieJar.snapshot(scope)
                val cookie = snapshot.cookies.single()
                assertAll(
                    { assertEquals(beforeRevision + 6, snapshot.revision, cacheReplayDiagnostics) },
                    { assertEquals("old", cookie.value, cacheReplayDiagnostics) },
                    { assertEquals(SessionCookieSameSite.UNSPECIFIED, cookie.sameSite) },
                    { assertEquals(CookiePartitionKnowledge.UNPARTITIONED, cookie.partitionKnowledge) },
                )
            } finally {
                context.closeAndJoin()
            }
        } finally {
            server.stop(0)
        }
    }
}
