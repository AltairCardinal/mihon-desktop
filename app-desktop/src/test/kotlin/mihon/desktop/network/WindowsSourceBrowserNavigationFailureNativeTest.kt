package mihon.desktop.network

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import mihon.desktop.platform.DesktopPlatformPaths
import mihon.desktop.platform.browser.WindowsSourceBrowserPlatformHost
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.Isolated
import java.io.File
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@Tag("native-window")
@Isolated
class WindowsSourceBrowserNavigationFailureNativeTest {
    @Test
    fun `HTTP forbidden document completes navigation and remains available to the browser`(@TempDir root: File) =
        runBlocking {
            val releaseImage = CountDownLatch(1)
            val executor = Executors.newVirtualThreadPerTaskExecutor()
            val site = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            site.executor = executor
            site.createContext("/") { exchange ->
                val body = "<!doctype html><title>Access verification</title><img src='/held.png'>".toByteArray()
                exchange.responseHeaders.set("Content-Type", "text/html")
                exchange.sendResponseHeaders(403, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
            site.createContext("/held.png") { exchange ->
                releaseImage.await(10, TimeUnit.SECONDS)
                exchange.sendResponseHeaders(204, -1)
                exchange.close()
            }
            site.start()
            try {
                val url = "http://127.0.0.1:${site.address.port}/".toHttpUrl()
                val host = opened(root, url)
                try {
                    host.navigate(url)
                    val response = withTimeoutOrNull(4_000) {
                        var state = host.state()
                        while (state.navigationHttpStatus == 0) {
                            delay(25)
                            state = host.state()
                        }
                        state
                    }
                    assertEquals(403, response?.navigationHttpStatus, "The main response status is available before a slow image finishes")
                    assertEquals(0, response?.navigations)
                    releaseImage.countDown()
                    val completed = withTimeoutOrNull(5_000) {
                        while (host.state().navigations == 0) delay(25)
                        host.state()
                    }
                    assertTrue(completed != null, "A real HTTP error page must be presented without loading forever")
                    assertEquals(403, host.state().navigationHttpStatus)
                    assertFalse(WindowsSourceBrowserPlatformHost(host).state().navigationFailed)
                } finally {
                    releaseImage.countDown()
                    host.close()
                }
            } finally {
                site.stop(0)
                executor.close()
            }
        }

    @Test
    fun `connection refusal reaches the platform failure state and a new navigation recovers`(@TempDir root: File) =
        runBlocking {
            val unusedPort = ServerSocket(0).use { it.localPort }
            val url = "http://127.0.0.1:$unusedPort/".toHttpUrl()
            val host = opened(root, url)
            val platform = WindowsSourceBrowserPlatformHost(host)
            try {
                host.navigate(url)
                val failed = withTimeoutOrNull(5_000) {
                    while (!platform.state().navigationFailed) delay(25)
                    platform.state()
                }
                assertTrue(failed != null, "Real connection refusal must reach the production platform state promptly")
                assertEquals(0, host.state().navigationHttpStatus)
                assertEquals(0, platform.state().navigations)
                val site = HttpServer.create(InetSocketAddress("127.0.0.1", unusedPort), 0)
                site.createContext("/") { exchange ->
                    val body = "<!doctype html><title>Recovered</title>".toByteArray()
                    exchange.responseHeaders.set("Content-Type", "text/html")
                    exchange.sendResponseHeaders(200, body.size.toLong())
                    exchange.responseBody.use { it.write(body) }
                }
                site.start()
                try {
                    host.navigate(url)
                    val recovered = withTimeoutOrNull(5_000) {
                        while (platform.state().navigations == 0) delay(25)
                        platform.state()
                    }
                    assertTrue(recovered != null)
                    assertFalse(platform.state().navigationFailed)
                    assertEquals(200, host.state().navigationHttpStatus)
                } finally {
                    site.stop(0)
                }
            } finally {
                host.close()
            }
        }

    private suspend fun opened(root: File, url: okhttp3.HttpUrl): WindowsSourceBrowserHost {
        val paths = DesktopPlatformPaths.resolve(
            "Windows",
            root.path,
            mapOf("APPDATA" to root.path, "LOCALAPPDATA" to root.path),
        )
        return assertInstanceOf(
            WindowsSourceBrowserHost.OpenResult.Opened::class.java,
            WindowsSourceBrowserHost.open(
                paths,
                visible = false,
                networkContext = SourceBrowserNetworkContext(
                    "Navigation failure fixture/1",
                    Headers.headersOf(),
                    setOf(url),
                    SourceBrowserRoute.Direct,
                ),
            ),
        ).host
    }
}
