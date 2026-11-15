package mihon.desktop.network

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mihon.desktop.platform.DesktopPlatformPaths
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.InetSocketAddress
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

@Tag("native-window")
class WindowsSourceBrowserNetworkNativeTest {
    @Test
    fun `native UA and origin headers reach document asset and XHR without leaking on redirect`(
        @TempDir root: Path,
    ) = runBlocking {
        val requests = ConcurrentHashMap<String, Map<String, String>>()
        val foreignHeaders = CopyOnWriteArrayList<Map<String, String>>()
        val foreign = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        foreign.createContext("/") { exchange ->
            foreignHeaders += exchange.requestHeaders.entries.associate { it.key.lowercase() to it.value.first() }
            exchange.sendResponseHeaders(200, -1)
            exchange.close()
        }
        foreign.start()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            requests[exchange.requestURI.path] =
                exchange.requestHeaders.entries.associate { it.key.lowercase() to it.value.first() }
            if (exchange.requestURI.path == "/redirect") {
                exchange.responseHeaders.add("Location", "http://127.0.0.1:${foreign.address.port}/")
                exchange.sendResponseHeaders(302, -1)
                exchange.close()
            } else {
                val body = if (exchange.requestURI.path == "/") {
                    "<html><img src='/asset'>" +
                        "<script>fetch('/xhr?ua='+encodeURIComponent(navigator.userAgent))</script></html>"
                } else {
                    "fixture"
                }
                if (exchange.requestURI.path ==
                    "/xhr"
                ) {
                    requests["script-ua"] = mapOf("query" to exchange.requestURI.rawQuery)
                }
                exchange.responseHeaders.add("Content-Type", "text/html")
                val bytes = body.toByteArray()
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
        }
        server.start()
        try {
            val url = "http://127.0.0.1:${server.address.port}/".toHttpUrl()
            val context =
                SourceBrowserNetworkContext(
                    "SB03 fixture/3",
                    Headers.headersOf("Authorization", "FIXTURE", "X-Source", "BOUND"),
                    setOf(url),
                    SourceBrowserRoute.Direct,
                )
            val host = assertInstanceOf(
                WindowsSourceBrowserHost.OpenResult.Opened::class.java,
                WindowsSourceBrowserHost.open(paths(root), visible = false, networkContext = context),
            ).host
            try {
                host.navigate(url)
                withTimeout(20_000) {
                    while (!requests.keys.containsAll(setOf("/", "/asset", "/xhr", "script-ua"))) delay(25)
                }
                for (path in listOf("/", "/asset", "/xhr")) {
                    assertEquals("SB03 fixture/3", requests.getValue(path)["user-agent"])
                    assertEquals("FIXTURE", requests.getValue(path)["authorization"])
                    assertEquals("BOUND", requests.getValue(path)["x-source"])
                }
                assertTrue(requests.getValue("script-ua").getValue("query").contains("SB03%20fixture%2F3"))
                host.navigate(url.resolve("/redirect")!!)
                withTimeout(20_000) { while (foreignHeaders.isEmpty()) delay(25) }
                assertEquals(null, foreignHeaders.first()["authorization"])
                assertEquals(null, foreignHeaders.first()["x-source"])
            } finally {
                host.close()
            }
        } finally {
            server.stop(0)
            foreign.stop(0)
        }
    }

    @Test
    fun `explicit HTTP proxy carries document XHR and asset including loopback destinations`(
        @TempDir root: Path,
    ) = runBlocking {
        val direct = CopyOnWriteArrayList<String>()
        val proxied = CopyOnWriteArrayList<String>()
        fun serve(records: MutableList<String>): HttpServer {
            val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            server.createContext("/") { exchange ->
                records += exchange.requestURI.path
                val bytes = (
                    if (exchange.requestURI.path == "/") {
                        "<html><img src='/asset'><script>fetch('/xhr')</script></html>"
                    } else {
                        "fixture"
                    }
                    ).toByteArray()
                exchange.responseHeaders.add("Content-Type", "text/html")
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            server.start()
            return server
        }
        val origin = serve(direct)
        val proxy = serve(proxied)
        try {
            val url = "http://127.0.0.1:${origin.address.port}/".toHttpUrl()
            val context =
                SourceBrowserNetworkContext(
                    "SB03 proxy/3",
                    Headers.headersOf(),
                    setOf(url),
                    SourceBrowserRoute.HttpProxy("127.0.0.1", proxy.address.port),
                )
            val host = assertInstanceOf(
                WindowsSourceBrowserHost.OpenResult.Opened::class.java,
                WindowsSourceBrowserHost.open(paths(root), visible = false, networkContext = context),
            ).host
            try {
                host.navigate(url)
                withTimeout(20_000) {
                    while (!direct.containsAll(listOf("/", "/xhr", "/asset")) &&
                        !proxied.containsAll(listOf("/", "/xhr", "/asset"))
                    ) {
                        delay(25)
                    }
                }
                assertEquals(emptyList<String>(), direct, "Explicit proxy must not silently bypass loopback")
                assertTrue(proxied.containsAll(listOf("/", "/xhr", "/asset")))
            } finally {
                host.close()
            }
        } finally {
            origin.stop(0)
            proxy.stop(0)
        }
    }

    private fun paths(root: Path) = DesktopPlatformPaths.resolve(
        "Windows",
        root.toString(),
        mapOf("APPDATA" to root.toString(), "LOCALAPPDATA" to root.toString()),
    )
}
