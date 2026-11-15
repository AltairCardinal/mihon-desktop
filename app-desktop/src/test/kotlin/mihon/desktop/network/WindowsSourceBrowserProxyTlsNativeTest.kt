package mihon.desktop.network

import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.WString
import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mihon.desktop.platform.DesktopNetworkHelper
import mihon.desktop.platform.DesktopPlatformPaths
import mihon.desktop.platform.WindowsBrowserProxySettings
import mihon.desktop.platform.WindowsSystemProxySelector
import mihon.desktop.platform.WindowsUserProxySettings
import mihon.desktop.settings.DesktopProxyRuntimeConfig
import mihon.desktop.settings.GlobalNetworkMode
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.Isolated
import java.io.File
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.ServerSocket
import java.net.Socket
import java.security.KeyStore
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

@Tag("native-window")
@Isolated
class WindowsSourceBrowserProxyTlsNativeTest {
    @Test
    fun `explicit HTTP proxy carries real HTTPS CONNECT for native and managed requests`(@TempDir root: File) =
        runBlocking { compare(root, system = false) }

    @Test
    fun `supported System snapshot fixes the same CONNECT route as the production selector`(@TempDir root: File) =
        runBlocking { compare(root, system = true) }

    private suspend fun compare(root: File, system: Boolean) {
        TlsOrigin().use { origin ->
            ConnectProxy(origin.port).use { proxy ->
                var manualSettings = WindowsUserProxySettings(true, "http://127.0.0.1:${proxy.port}", "")
                var browserSettings = WindowsBrowserProxySettings(false, "", manualSettings.proxyServer, "")
                val selector = WindowsSystemProxySelector(
                    ProxySelector.getDefault(),
                    { manualSettings },
                    browserSettingsProvider = { browserSettings },
                )
                DesktopNetworkHelper(
                    root.resolve("cache"),
                    root.resolve("cookies.json"),
                    proxyConfig = if (system) {
                        null
                    } else {
                        DesktopProxyRuntimeConfig(
                            Proxy.Type.HTTP,
                            "127.0.0.1",
                            proxy.port,
                        )
                    },
                    globalMode = if (system) GlobalNetworkMode.SYSTEM else GlobalNetworkMode.MANUAL,
                    systemProxySelector = selector,
                ).use { helper ->
                    val client = helper.client.newBuilder()
                        .sslSocketFactory(origin.clientTls.socketFactory, origin.trust)
                        .build()
                    val headers = Headers.headersOf("User-Agent", "SB03 CONNECT fixture", "X-Source", "BOUND")
                    val url = "${origin.origin}/native".toHttpUrl()
                    val context = assertInstanceOf(
                        SourceBrowserContextResult.Ready::class.java,
                        // Trust-only TLS fixture adapter; custom source TLS remains unsupported in production.
                        helper.browserNetworkContext(17, helper.client, headers, url),
                    ).context
                    assertEquals(SourceBrowserRoute.HttpProxy("127.0.0.1", proxy.port), context.route)
                    val managedPaths = listOf("/managed", "/managed-asset", "/managed-xhr")
                    for (path in managedPaths) {
                        client.newCall(
                            Request.Builder().url("${origin.origin}$path").headers(headers).build(),
                        ).execute().use { assertEquals(200, it.code) }
                    }
                    val beforeNative = proxy.accepted.size
                    assertTrue(beforeNative > 0, "The managed client must perform actual CONNECT")
                    val api = Native.load(
                        File(fixtures(), "browser/mihon-source-browser.dll").path,
                        ProxyTlsTestApi::class.java,
                    )
                    val host = assertInstanceOf(
                        WindowsSourceBrowserHost.OpenResult.Opened::class.java,
                        WindowsSourceBrowserHost.open(
                            paths(root),
                            visible = false,
                            resourceDirectory = File(fixtures(), "browser"),
                            networkContext = context,
                        ),
                    ).host
                    try {
                        assertEquals(
                            0,
                            api.sb_test_tls_policy(
                                WString(origin.origin),
                                WString(origin.apiOrigin),
                                WString(origin.pem),
                            ),
                        )
                        host.navigate(url)
                        withTimeout(20_000) {
                            while (!origin.requests.keys.containsAll(setOf("/native", "/asset", "/xhr"))) delay(25)
                        }
                        assertTrue(
                            proxy.accepted.size > beforeNative,
                            "WebView2 must create its own actual CONNECT tunnel",
                        )
                        for (path in managedPaths + listOf("/native", "/asset", "/xhr")) {
                            assertEquals("SB03 CONNECT fixture", origin.requests.getValue(path)["user-agent"])
                            assertEquals("BOUND", origin.requests.getValue(path)["x-source"])
                        }
                        assertTrue(origin.scriptUa.contains("SB03%20CONNECT%20fixture"))
                        assertTrue(context.isCurrent())
                        if (system) {
                            manualSettings = manualSettings.copy(proxyServer = "http://127.0.0.1:1")
                            browserSettings = browserSettings.copy(proxyServer = manualSettings.proxyServer)
                            org.junit.jupiter.api.Assertions.assertFalse(context.isCurrent())
                        }
                    } finally {
                        try {
                            api.sb_test_tls_remove()
                        } finally {
                            host.close()
                        }
                    }
                }
            }
        }
    }

    private class ConnectProxy(private val tlsPort: Int) : AutoCloseable {
        private val listener = ServerSocket().apply { bind(InetSocketAddress("127.0.0.1", 0)) }
        private val sockets = ConcurrentHashMap.newKeySet<Socket>()
        private val workers = Executors.newCachedThreadPool { runnable ->
            Thread(runnable, "SB03-local-connect").apply { isDaemon = true }
        }
        val accepted = CopyOnWriteArrayList<String>()
        val port: Int = listener.localPort

        init {
            workers.execute {
                while (!listener.isClosed) {
                    val incoming = runCatching { listener.accept() }.getOrNull() ?: break
                    sockets += incoming
                    workers.execute {
                        runCatching { tunnel(incoming) }
                        incoming.close()
                    }
                }
            }
        }

        private fun tunnel(incoming: Socket) {
            incoming.soTimeout = 10_000
            val input = incoming.getInputStream()
            val head = StringBuilder()
            while (head.length < 8192 && !head.endsWith("\r\n\r\n")) {
                val next = input.read()
                if (next < 0) return
                head.append(next.toChar())
            }
            val authority = head.lineSequence().first().split(' ').takeIf { it.size == 3 && it[0] == "CONNECT" }?.get(1)
            if (authority !in setOf("sb01.localhost:$tlsPort", "api.sb01.localhost:$tlsPort")) {
                incoming.getOutputStream().write(
                    "HTTP/1.1 502 Local fixture only\r\nContent-Length: 0\r\n\r\n".toByteArray(),
                )
                return
            }
            accepted += authority!!
            Socket("127.0.0.1", tlsPort).use { upstream ->
                sockets += upstream
                incoming.getOutputStream().apply {
                    write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray())
                    flush()
                }
                workers.execute {
                    runCatching { upstream.getInputStream().copyTo(incoming.getOutputStream()) }
                    runCatching { incoming.shutdownOutput() }
                }
                input.copyTo(upstream.getOutputStream())
            }
        }

        override fun close() {
            listener.close()
            sockets.forEach { runCatching { it.close() } }
            workers.shutdownNow()
            assertTrue(workers.awaitTermination(5, TimeUnit.SECONDS), "Local tunnel workers must exit")
        }
    }

    private class TlsOrigin : AutoCloseable {
        private val store = KeyStore.getInstance("PKCS12").apply {
            File(fixtures(), "tls-fixture.p12").inputStream().use { load(it, "local-test-fixture".toCharArray()) }
        }
        private val certificate = store.getCertificate("fixture") as X509Certificate
        val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
            init(
                KeyStore.getInstance(KeyStore.getDefaultType()).apply {
                    load(null, null)
                    setCertificateEntry("fixture", certificate)
                },
            )
        }.trustManagers.filterIsInstance<X509TrustManager>().single()
        val clientTls = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }
        private val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
            init(store, "local-test-fixture".toCharArray())
        }.keyManagers
        private val server = HttpsServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            httpsConfigurator = HttpsConfigurator(SSLContext.getInstance("TLS").apply { init(keys, null, null) })
        }
        val port = server.address.port
        val origin = "https://sb01.localhost:$port"
        val apiOrigin = "https://api.sb01.localhost:$port"
        val requests = ConcurrentHashMap<String, Map<String, String>>()

        @Volatile var scriptUa = ""
        val pem = "-----BEGIN CERTIFICATE-----\n" +
            Base64.getMimeEncoder(64, byteArrayOf(10)).encodeToString(certificate.encoded) +
            "\n-----END CERTIFICATE-----\n"

        init {
            server.createContext("/") { exchange ->
                requests[exchange.requestURI.path] = exchange.requestHeaders.entries.associate {
                    it.key.lowercase() to it.value.first()
                }
                if (exchange.requestURI.path == "/xhr") scriptUa = exchange.requestURI.rawQuery.orEmpty()
                val body = if (exchange.requestURI.path == "/native") {
                    "<html><img src='/asset'><script>fetch('/xhr?ua='+encodeURIComponent(navigator.userAgent))</script></html>"
                } else {
                    "fixture"
                }
                val bytes = body.toByteArray()
                exchange.responseHeaders.add("Content-Type", "text/html")
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            server.start()
        }

        override fun close() {
            server.stop(0)
        }
    }

    private fun paths(root: File) = DesktopPlatformPaths.resolve(
        "Windows",
        root.path,
        mapOf("APPDATA" to root.path, "LOCALAPPDATA" to root.path),
    )

    companion object {
        private fun fixtures() = File(requireNotNull(System.getProperty("mihon.sourceBrowser.testFixtures.dir")))
    }
}

@Suppress("ktlint:standard:function-naming")
private interface ProxyTlsTestApi : Library {
    fun sb_test_tls_policy(origin1: WString, origin2: WString, pem: WString): Int
    fun sb_test_tls_remove(): Int
}
