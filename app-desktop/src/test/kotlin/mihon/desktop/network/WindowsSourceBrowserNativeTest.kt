package mihon.desktop.network

import com.sun.jna.Pointer
import com.sun.net.httpserver.HttpServer
import eu.kanade.tachiyomi.network.DesktopCookieJar
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mihon.desktop.platform.DesktopPlatformPaths
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tachiyomi.domain.source.service.AuthenticatedCookie
import tachiyomi.domain.source.service.AuthenticatedSession
import tachiyomi.domain.source.service.SourceLoginRequest
import tachiyomi.domain.source.service.SourceLoginSession
import java.net.InetSocketAddress
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger

@Tag("native-window")
class WindowsSourceBrowserNativeTest {
    private fun paths(root: Path) = DesktopPlatformPaths.resolve(
        "Windows",
        root.toString(),
        mapOf("APPDATA" to root.toString(), "LOCALAPPDATA" to root.toString()),
    )

    @Test
    fun `missing bridge fails explicitly without opening a profile`(@TempDir root: Path) = runBlocking {
        val result = WindowsSourceBrowserHost.open(paths(root), visible = false, resourceDirectory = root.toFile())
        assertEquals(
            WindowsSourceBrowserHost.Reason.NativeMissing,
            (result as WindowsSourceBrowserHost.OpenResult.Unavailable).reason,
        )
        assertTrue(!root.resolve("Mihon/source-browser").toFile().exists())
    }

    @Test
    fun `native profile lock and invalid owner release allow later reopening`(@TempDir root: Path) = runBlocking {
        val paths = paths(root)
        val failed = WindowsSourceBrowserHost.open(paths, ownerWindow = Pointer.createConstant(-1), visible = false)
        assertEquals(
            WindowsSourceBrowserHost.Reason.InitializationFailed,
            (failed as WindowsSourceBrowserHost.OpenResult.Unavailable).reason,
        )
        val host = assertInstanceOf(
            WindowsSourceBrowserHost.OpenResult.Opened::class.java,
            WindowsSourceBrowserHost.open(paths, visible = false),
        ).host
        try {
            assertEquals(root.resolve("Mihon/source-browser/webview2").toFile().canonicalFile, host.profileDirectory)
            assertTrue(host.cookies().isEmpty())
            val busy = WindowsSourceBrowserHost.open(paths, visible = false)
            assertEquals(
                WindowsSourceBrowserHost.Reason.ProfileBusy,
                (busy as WindowsSourceBrowserHost.OpenResult.Unavailable).reason,
            )
            val other = assertInstanceOf(
                WindowsSourceBrowserHost.OpenResult.Opened::class.java,
                WindowsSourceBrowserHost.open(paths(root.resolve("second")), visible = false),
            ).host
            try {
                assertTrue(other.cookies().isEmpty())
            } finally {
                other.close()
            }
        } finally {
            host.close()
        }
        val reopened = assertInstanceOf(
            WindowsSourceBrowserHost.OpenResult.Opened::class.java,
            WindowsSourceBrowserHost.open(paths, visible = false),
        ).host
        reopened.close()
    }

    @Test
    fun `initialization cancellation closes its native profile before returning`(@TempDir root: Path) = runBlocking {
        val paths = paths(root)
        var delivered: WindowsSourceBrowserHost? = null
        val opening = async(start = CoroutineStart.UNDISPATCHED) {
            val result = WindowsSourceBrowserHost.open(paths, visible = false)
            if (result is WindowsSourceBrowserHost.OpenResult.Opened) delivered = result.host
        }
        delay(5)
        opening.cancelAndJoin()
        delivered?.close()
        val reopened = assertInstanceOf(
            WindowsSourceBrowserHost.OpenResult.Opened::class.java,
            WindowsSourceBrowserHost.open(paths, visible = false),
        ).host
        reopened.close()
    }

    @Test
    fun `native form login restores the same managed HTTP request`(@TempDir root: Path) = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val submissions = AtomicInteger()
        server.createContext("/") { exchange ->
            if (exchange.requestURI.path == "/login") {
                val html = "<form action='/session' method='post'><input name='account' value='fixture'></form>" +
                    "<script>document.forms[0].requestSubmit()</script>"
                exchange.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
                exchange.sendResponseHeaders(200, html.toByteArray().size.toLong())
                exchange.responseBody.use { it.write(html.toByteArray()) }
                return@createContext
            }
            if (exchange.requestURI.path == "/session") {
                check(exchange.requestMethod == "POST")
                check(exchange.requestBody.use { it.readAllBytes().decodeToString() } == "account=fixture")
                submissions.incrementAndGet()
                exchange.responseHeaders.add(
                    "Set-Cookie",
                    "session=fixture-secret; Path=/api; HttpOnly; Max-Age=3600; SameSite=Lax",
                )
                exchange.responseHeaders.add("Set-Cookie", "other=another-secret; Path=/other; HttpOnly")
                exchange.responseHeaders.add("Location", "/done")
                exchange.sendResponseHeaders(302, -1)
                exchange.close()
                return@createContext
            }
            val authenticated = exchange.requestHeaders.getFirst("Cookie")?.contains("session=fixture-secret") == true
            val body = if (authenticated) "authenticated" else "unauthorized"
            exchange.sendResponseHeaders(if (authenticated) 200 else 401, body.length.toLong())
            exchange.responseBody.use { it.write(body.toByteArray()) }
        }
        server.start()
        try {
            val url = "http://127.0.0.1:${server.address.port}/api/protected".toHttpUrl()
            val jar = DesktopCookieJar(root.resolve("cookies.json").toFile())
            val client = OkHttpClient.Builder().cookieJar(jar).build()
            val request = Request.Builder().url(url).build()
            fun status() = client.newCall(request).execute().use { it.code }
            assertEquals(401, status())
            val paths = DesktopPlatformPaths.resolve(
                "Windows",
                root.toString(),
                mapOf(
                    "APPDATA" to root.toString(),
                    "LOCALAPPDATA" to root.toString(),
                ),
            )
            val opened = WindowsSourceBrowserHost.open(paths, visible = false)
            val host = assertInstanceOf(WindowsSourceBrowserHost.OpenResult.Opened::class.java, opened).host
            val pid = host.state().browserPid
            try {
                host.navigate(url.resolve("/login")!!)
                withTimeout(20_000) { while (submissions.get() == 0 || host.cookies().size < 2) delay(25) }
                val cookies = host.cookies()
                assertEquals(
                    setOf("/api", "/other"),
                    cookies.map {
                        it.path
                    }.toSet(),
                    "Profile enumeration must include paths absent from the current URL",
                )
                assertTrue(cookies.all { it.httpOnly && it.hostOnly })
                assertTrue(cookies.single { it.name == "session" }.expiresAt!! > System.currentTimeMillis())
                assertEquals(null, cookies.single { it.name == "other" }.expiresAt)
                // This fixture owns the complete isolated profile. General delta/merge belongs to SB-02.
                val complete = AuthenticatedSession(
                    cookies.map {
                        AuthenticatedCookie(
                            it.name,
                            it.value,
                            it.domain,
                            it.hostOnly,
                            it.path,
                            it.expiresAt,
                            it.secure,
                            it.httpOnly,
                        )
                    },
                )
                val adapter =
                    DesktopBrowserLoginAdapter(
                        DesktopBrowserOpener { _, ticket ->
                            ticket.complete(complete)
                        },
                        DesktopBrowserLoginCompletion(),
                    )
                SourceLoginSession(
                    adapter,
                    DesktopAuthenticatedSessionCommitter(jar),
                ).login(SourceLoginRequest(url, setOf("session"), 30_000))
                assertEquals(200, status(), "Native login must return the HttpOnly session to the production jar")
                assertEquals(1, submissions.get())
            } finally {
                host.close()
                host.close()
            }
            withTimeout(15_000) { while (ProcessHandle.of(pid).map { it.isAlive }.orElse(false)) delay(50) }
            assertEquals(200, status(), "Native login must return the HttpOnly session to the production jar")
        } finally {
            server.stop(0)
        }
    }
}
