package mihon.desktop.network

import com.sun.net.httpserver.HttpServer
import eu.kanade.tachiyomi.network.CookieScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mihon.desktop.di.inMemoryDesktopPreferenceStore
import mihon.desktop.di.initDesktopDIForTest
import mihon.desktop.platform.DesktopNetworkHelper
import okhttp3.CacheControl
import okhttp3.EventListener
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.Isolated
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@Isolated
class SourceBrowserCookieClearHttpTest {
    @Test
    fun `a cached pre-clear Set-Cookie cannot restore the cleared site on a new call`(
        @TempDir root: File,
    ) = runBlocking {
        val requests = java.util.concurrent.atomic.AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            requests.incrementAndGet()
            exchange.responseHeaders.add("Cache-Control", "public, max-age=600")
            exchange.responseHeaders.add("Set-Cookie", "sid=cached-login; SameSite=Strict; Path=/")
            val body = "cached fixture".toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        val context = initDesktopDIForTest(root, inMemoryDesktopPreferenceStore())
        try {
            val helper = Injekt.get<DesktopNetworkHelper>()
            val url = "http://127.0.0.1:${server.address.port}/".toHttpUrl()
            val client = helper.client.newBuilder().proxy(Proxy.NO_PROXY).build()
            val request = Request.Builder().url(url).build()
            client.newCall(request).execute().use { it.body.string() }
            assertEquals(
                "cached-login",
                helper.cookieJar.snapshot(CookieScope("site", setOf(url.host))).cookies.single().value,
            )
            helper.cookieJar.clearDomains(setOf("unrelated.invalid"))
            helper.cookieJar.receiveSetCookie(url, listOf("sid=local-later; SameSite=Strict; Path=/"))
            client.newCall(request.newBuilder().cacheControl(CacheControl.FORCE_CACHE).build()).execute().use {
                it.body.string()
            }
            assertEquals(
                "cached-login",
                helper.cookieJar.snapshot(CookieScope("site", setOf(url.host))).cookies.single().value,
                "Clearing an unrelated site must not change this site's existing cached Cookie semantics",
            )
            helper.cookieJar.clearDomains(setOf(url.host))
            client.newCall(request.newBuilder().cacheControl(CacheControl.FORCE_CACHE).build()).execute().use {
                assertTrue(it.cacheResponse != null && it.networkResponse == null, "Actual cache replay is required")
                assertEquals(200, it.code)
                it.body.string()
            }
            assertEquals(1, requests.get())
            assertTrue(
                helper.cookieJar.snapshot(CookieScope("site", setOf(url.host))).cookies.isEmpty(),
                "Cached login must not reverse explicit clearing",
            )
            val withoutCacheEvents = client.newBuilder().eventListener(EventListener.NONE).build()
            withoutCacheEvents.newCall(
                request.newBuilder().cacheControl(CacheControl.FORCE_CACHE).build(),
            ).execute().use {
                assertTrue(it.cacheResponse != null && it.networkResponse == null)
                it.body.string()
            }
            assertEquals(1, requests.get())
            assertTrue(
                helper.cookieJar.snapshot(CookieScope("site", setOf(url.host))).cookies.isEmpty(),
                "A missing cache observer must not grant old authentication headers a fresh epoch",
            )
        } finally {
            context.closeAndJoin()
            server.stop(0)
        }
    }

    @Test
    fun `fresh network cookies from a real 304 remain usable after clearing cached login`(
        @TempDir root: File,
    ) = runBlocking {
        val requests = java.util.concurrent.atomic.AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            requests.incrementAndGet()
            val conditional = exchange.requestHeaders.getFirst("If-None-Match") != null
            exchange.responseHeaders.add("ETag", "\"clear-fixture\"")
            exchange.responseHeaders.add("Cache-Control", "max-age=0")
            exchange.responseHeaders.add(
                "Set-Cookie",
                "sid=${if (conditional) "fresh-304" else "old-cache"}; SameSite=Strict; Path=/",
            )
            val body = "revalidate fixture".toByteArray()
            exchange.sendResponseHeaders(if (conditional) 304 else 200, if (conditional) -1 else body.size.toLong())
            if (conditional) exchange.close() else exchange.responseBody.use { it.write(body) }
        }
        server.start()
        val context = initDesktopDIForTest(root, inMemoryDesktopPreferenceStore())
        try {
            val helper = Injekt.get<DesktopNetworkHelper>()
            val url = "http://127.0.0.1:${server.address.port}/".toHttpUrl()
            val client = helper.client.newBuilder().proxy(Proxy.NO_PROXY).build()
            val request = Request.Builder().url(url).build()
            client.newCall(request).execute().use { it.body.string() }
            helper.cookieJar.clearDomains(setOf(url.host))
            client.newCall(request).execute().use {
                assertEquals(304, it.networkResponse?.code, "Actual conditional network validation must run")
                assertTrue(it.cacheResponse != null)
                it.body.string()
            }
            assertEquals(2, requests.get())
            assertEquals(
                "fresh-304",
                helper.cookieJar.snapshot(CookieScope("site", setOf(url.host))).cookies.single().value,
            )
        } finally {
            context.closeAndJoin()
            server.stop(0)
        }
    }

    @Test
    fun `a managed response started before clear cannot restore cookies after the clear epoch`(
        @TempDir root: File,
    ) = runBlocking {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val late = exchange.requestURI.path == "/late"
            if (late) {
                entered.countDown()
                check(release.await(15, TimeUnit.SECONDS)) { "Fixture release was not reached" }
            }
            exchange.responseHeaders.add(
                "Set-Cookie",
                "sid=${if (late) "old-response" else "fresh-response"}; SameSite=Strict; Path=/",
            )
            exchange.sendResponseHeaders(200, -1)
            exchange.close()
        }
        server.start()
        val context = initDesktopDIForTest(root, inMemoryDesktopPreferenceStore())
        try {
            val helper = Injekt.get<DesktopNetworkHelper>()
            val url = "http://127.0.0.1:${server.address.port}/".toHttpUrl()
            val unrelated = "https://unrelated.invalid/".toHttpUrl()
            val scope = CookieScope("cleared", setOf(url.host))
            helper.cookieJar.receiveSetCookie(url, listOf("sid=before; SameSite=Strict; Path=/"))
            helper.cookieJar.receiveSetCookie(unrelated, listOf("kept=other; SameSite=Strict; Path=/"))
            val client = helper.client.newBuilder().proxy(Proxy.NO_PROXY).build()
            val late = async(Dispatchers.IO) {
                client.newCall(Request.Builder().url(url.resolve("/late")!!).build()).execute().use { it.code }
            }
            try {
                assertTrue(entered.await(10, TimeUnit.SECONDS), "Real HTTP must be in flight before clearing")
                val before = helper.cookieJar.snapshot(scope)
                helper.cookieJar.clearDomains(setOf(url.host))
                val cleared = helper.cookieJar.snapshot(scope)
                assertTrue(cleared.epoch != before.epoch)
                assertTrue(cleared.cookies.isEmpty())
                release.countDown()
                assertEquals(200, withTimeout(10_000) { late.await() })
                assertTrue(
                    helper.cookieJar.snapshot(scope).cookies.isEmpty(),
                    "Late response must not restore a cleared login",
                )
                assertEquals(
                    200,
                    client.newCall(Request.Builder().url(url.resolve("/fresh")!!).build()).execute().use {
                        it.code
                    },
                )
                assertEquals("fresh-response", helper.cookieJar.snapshot(scope).cookies.single().value)
                assertEquals(
                    "other",
                    helper.cookieJar.snapshot(CookieScope("other", setOf(unrelated.host))).cookies.single().value,
                )
            } finally {
                release.countDown()
                withTimeout(10_000) { late.await() }
            }
        } finally {
            release.countDown()
            context.closeAndJoin()
            server.stop(0)
        }
    }
}
