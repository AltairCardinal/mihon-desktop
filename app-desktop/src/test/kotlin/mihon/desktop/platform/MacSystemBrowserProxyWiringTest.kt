package mihon.desktop.platform

import mihon.desktop.network.SourceBrowserContextResult
import mihon.desktop.network.SourceBrowserRoute
import mihon.desktop.settings.GlobalNetworkMode
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.Isolated
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI

@Isolated
class MacSystemBrowserProxyWiringTest {
    @Test
    fun `non Windows system provider feeds production browser context and invalidates it`(@TempDir root: File) {
        var current = true
        val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved("127.0.0.1", 19876))
        val selector = object : ProxySelector(), SystemBrowserProxySelector {
            override fun select(uri: URI): List<Proxy> = listOf(proxy)
            override fun connectFailed(uri: URI?, address: SocketAddress?, error: IOException?) = Unit
            override fun browserSnapshot(target: URI?) = object : SystemBrowserProxySnapshot {
                override val proxy = proxy
                override fun isCurrent() = current
            }
        }
        DesktopNetworkHelper(
            root.resolve("cache"),
            root.resolve("cookies"),
            globalMode = GlobalNetworkMode.SYSTEM,
            systemProxySelector = selector,
        ).use { helper ->
            val result = helper.browserNetworkContext(
                7,
                helper.client,
                Headers.headersOf(),
                "https://fixture.invalid/login".toHttpUrl(),
            )
            val ready = assertInstanceOf(SourceBrowserContextResult.Ready::class.java, result)
            assertEquals(SourceBrowserRoute.HttpProxy("127.0.0.1", 19876), ready.context.route)
            assertEquals(proxy, helper.client.proxySelector.select(URI("https://fixture.invalid/")).single())
            current = false
            assertFalse(ready.context.isCurrent())
        }
    }

    @Test
    fun `Mac fixed HTTP system route reaches actual proxy and tracks configuration changes`(@TempDir root: File) {
        MockWebServer().use { proxyServer ->
            proxyServer.start(InetAddress.getByName("127.0.0.1"), 0)
            proxyServer.enqueue(MockResponse.Builder().body("proxied").build())
            var settings = settings(proxyServer.port)
            val selector = MacSystemProxySelector(fixedSelector(proxyServer.port)) { settings }
            DesktopNetworkHelper(
                root.resolve("cache"),
                root.resolve("cookies"),
                globalMode = GlobalNetworkMode.SYSTEM,
                systemProxySelector = selector,
            ).use { helper ->
                val url = "http://fixture.invalid/protected".toHttpUrl()
                val result = helper.browserNetworkContext(7, helper.client, Headers.headersOf(), url)
                val ready = assertInstanceOf(SourceBrowserContextResult.Ready::class.java, result)
                assertEquals(SourceBrowserRoute.HttpProxy("127.0.0.1", proxyServer.port), ready.context.route)
                helper.client.newCall(Request.Builder().url(url).build()).execute().use { response ->
                    assertEquals("proxied", response.body.string())
                }
                assertEquals("http://fixture.invalid/protected", proxyServer.takeRequest().target)
                assertTrue(ready.context.isCurrent())
                settings = settings.copy(httpsPort = proxyServer.port + 1)
                assertFalse(ready.context.isCurrent())
                assertNull(selector.browserSnapshot())
            }
        }
    }

    @Test
    fun `Mac complex policies and JVM proxy overrides keep their existing selector`() {
        val base = settings(19876)
        for (unsupported in listOf(
            base.copy(scoped = true),
            base.copy(automatic = true),
            base.copy(bypass = true),
            base.copy(socksEnabled = true),
            base.copy(httpsEnabled = false),
            base.copy(httpEnabled = false),
            base.copy(httpsHost = "other.invalid"),
            base.copy(httpPort = 0),
        )) {
            val selector = MacSystemProxySelector(fixedSelector(19876)) { unsupported }
            assertNull(selector.browserSnapshot())
            assertEquals(
                fixedSelector(19876).select(URI("https://fixture.invalid/")),
                selector.select(URI("https://fixture.invalid/")),
            )
        }
        val key = "http.proxyHost"
        val previous = System.getProperty(key)
        try {
            System.setProperty(key, "jvm.invalid")
            val selector = MacSystemProxySelector(fixedSelector(19876)) { base }
            assertNull(selector.browserSnapshot())
            assertEquals(
                fixedSelector(19876).select(URI("https://fixture.invalid/")),
                selector.select(URI("https://fixture.invalid/")),
            )
        } finally {
            if (previous == null) System.clearProperty(key) else System.setProperty(key, previous)
        }
    }

    @Test
    fun `actual destination exception is rejected by production browser entry`(@TempDir root: File) {
        val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved("127.0.0.1", 19876))
        val fallback = object : ProxySelector() {
            override fun select(uri: URI) = listOf(if (uri.host == "fixture.invalid") Proxy.NO_PROXY else proxy)
            override fun connectFailed(uri: URI?, address: SocketAddress?, error: IOException?) = Unit
        }
        val selector = MacSystemProxySelector(fallback) { settings(19876) }
        assertTrue(selector.browserSnapshot() != null)
        DesktopNetworkHelper(
            root.resolve("cache"),
            root.resolve("cookies"),
            globalMode = GlobalNetworkMode.SYSTEM,
            systemProxySelector = selector,
        ).use { helper ->
            assertInstanceOf(
                SourceBrowserContextResult.Unsupported::class.java,
                helper.browserNetworkContext(
                    7,
                    helper.client,
                    Headers.headersOf(),
                    "https://fixture.invalid/".toHttpUrl(),
                ),
            )
        }
    }

    @Test
    fun `route changes invalidate a snapshot and ordinary requests do not read OS settings`() {
        var reads = 0
        var proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved("127.0.0.1", 19876))
        val fallback = object : ProxySelector() {
            override fun select(uri: URI) = listOf(proxy)
            override fun connectFailed(uri: URI?, address: SocketAddress?, error: IOException?) = Unit
        }
        val selector = MacSystemProxySelector(fallback) {
            reads++
            settings(19876)
        }
        val target = URI("https://fixture.invalid/")
        selector.select(target)
        assertEquals(0, reads)
        val snapshot = selector.browserSnapshot(target)!!
        assertTrue(snapshot.isCurrent())
        proxy = Proxy.NO_PROXY
        assertFalse(snapshot.isCurrent())
        assertEquals(listOf(Proxy.NO_PROXY), selector.select(target))
    }

    private fun fixedSelector(port: Int) = object : ProxySelector() {
        override fun select(
            uri: URI,
        ) = listOf(Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved("127.0.0.1", port)))
        override fun connectFailed(uri: URI?, address: SocketAddress?, error: IOException?) = Unit
    }

    private fun settings(port: Int) = MacSystemProxySettings(
        true, "127.0.0.1", port, true, "127.0.0.1", port,
        automatic = false, bypass = false, socksEnabled = false, fingerprint = listOf(1),
    )
}
