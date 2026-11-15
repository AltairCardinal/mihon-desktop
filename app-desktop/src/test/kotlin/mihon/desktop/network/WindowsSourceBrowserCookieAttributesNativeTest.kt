package mihon.desktop.network

import com.sun.net.httpserver.HttpServer
import eu.kanade.tachiyomi.network.CookieCoverage
import eu.kanade.tachiyomi.network.CookiePartitionKnowledge
import eu.kanade.tachiyomi.network.CookieProjectionResult
import eu.kanade.tachiyomi.network.CookieScope
import eu.kanade.tachiyomi.network.CookieSnapshot
import eu.kanade.tachiyomi.network.SessionCookie
import eu.kanade.tachiyomi.network.SessionCookieSameSite
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mihon.desktop.platform.DesktopPlatformPaths
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.jupiter.api.Assertions.assertAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.InetSocketAddress
import java.nio.file.Path

@Tag("native-window")
class WindowsSourceBrowserCookieAttributesNativeTest {
    @Test
    fun `unknown seed partition knowledge is rejected before any Cookie write or navigation`(
        @TempDir root: Path,
    ) = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val requests = java.util.concurrent.atomic.AtomicInteger()
        server.createContext("/") { exchange ->
            requests.incrementAndGet()
            exchange.sendResponseHeaders(200, -1)
            exchange.close()
        }
        server.start()
        try {
            val paths = DesktopPlatformPaths.resolve(
                "Windows",
                root.toString(),
                mapOf("APPDATA" to root.toString(), "LOCALAPPDATA" to root.toString()),
            )
            val host = assertInstanceOf(
                WindowsSourceBrowserHost.OpenResult.Opened::class.java,
                WindowsSourceBrowserHost.open(paths, visible = false),
            ).host
            try {
                val failure = runCatching {
                    host.navigate(
                        "http://127.0.0.1:${server.address.port}/".toHttpUrl(),
                        listOf(
                            WindowsSourceBrowserHost.Cookie(
                                "unknown",
                                "must-not-write",
                                "127.0.0.1",
                                "/",
                                null,
                                false,
                                true,
                                1,
                            ),
                        ),
                    )
                }.exceptionOrNull()
                delay(150)
                val cookies = host.cookies()
                val state = host.state()
                assertAll(
                    { assertInstanceOf(IllegalArgumentException::class.java, failure) },
                    { assertTrue(cookies.none { it.name == "unknown" }) },
                    { assertEquals(0, state.navigations) },
                    { assertEquals(0, requests.get()) },
                )
            } finally {
                host.close()
            }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `complete native capture declares actual domain coverage rather than leaving an empty capability scaffold`(
        @TempDir root: Path,
    ) = runBlocking {
        val paths = DesktopPlatformPaths.resolve(
            "Windows",
            root.toString(),
            mapOf("APPDATA" to root.toString(), "LOCALAPPDATA" to root.toString()),
        )
        val host = assertInstanceOf(
            WindowsSourceBrowserHost.OpenResult.Opened::class.java,
            WindowsSourceBrowserHost.open(paths, visible = false),
        ).host
        try {
            val scope = CookieScope("capture", setOf("example.com"))
            val base =
                CookieSnapshot(scope, 7, "base-epoch", 0, emptyList(), CookieCoverage.FullDomains(scope.allowedHosts))
            val result = assertInstanceOf(
                WindowsSourceBrowserHost.CookieCaptureResult.Complete::class.java,
                host.captureCookies(base),
            )
            assertEquals(base.revision, result.snapshot.revision)
            assertEquals(base.epoch, result.snapshot.epoch)
            assertEquals(CookieCoverage.FullDomains(scope.allowedHosts), result.snapshot.coverage)
            assertEquals(emptyList<SessionCookie>(), result.snapshot.cookies)
        } finally {
            host.close()
        }
    }

    @Test
    fun `projection preserves explicitly unspecified SameSite instead of rejecting or inventing Lax`(
        @TempDir root: Path,
    ) = runBlocking {
        val paths = DesktopPlatformPaths.resolve(
            "Windows",
            root.toString(),
            mapOf("APPDATA" to root.toString(), "LOCALAPPDATA" to root.toString()),
        )
        val host = assertInstanceOf(
            WindowsSourceBrowserHost.OpenResult.Opened::class.java,
            WindowsSourceBrowserHost.open(paths, visible = false),
        ).host
        try {
            val scope = CookieScope("unspecified", setOf("example.com"))
            val snapshot = CookieSnapshot(
                scope,
                0,
                "native",
                System.currentTimeMillis(),
                listOf(
                    SessionCookie(
                        "sid", "no-same-site", "example.com", true, "/", null, false, true,
                        SessionCookieSameSite.UNSPECIFIED,
                        partitionKnowledge = CookiePartitionKnowledge.UNPARTITIONED,
                    ),
                ),
                CookieCoverage.FullDomains(scope.allowedHosts),
            )
            assertEquals(CookieProjectionResult.Applied, WindowsCookieProjectionPort(host).replaceScope("op", snapshot))
            val cookie = host.cookies().single { it.name == "sid" }
            assertEquals(-1, cookie.sameSite)
            assertEquals(true, cookie.hostOnly)
        } finally {
            host.close()
        }
    }

    @Test
    fun `actual HTTP Cookie without SameSite remains unspecified in the native profile`(
        @TempDir root: Path,
    ) = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            exchange.responseHeaders.add("Set-Cookie", "unspecified=actual-response; Path=/; HttpOnly")
            exchange.sendResponseHeaders(200, -1)
            exchange.close()
        }
        server.start()
        try {
            val paths = DesktopPlatformPaths.resolve(
                "Windows",
                root.toString(),
                mapOf("APPDATA" to root.toString(), "LOCALAPPDATA" to root.toString()),
            )
            val host = assertInstanceOf(
                WindowsSourceBrowserHost.OpenResult.Opened::class.java,
                WindowsSourceBrowserHost.open(paths, visible = false),
            ).host
            try {
                host.navigate("http://127.0.0.1:${server.address.port}/".toHttpUrl())
                withTimeout(20_000) { while (host.state().navigations == 0) delay(25) }
                val cookie = host.cookies().single { it.name == "unspecified" }
                assertEquals("actual-response", cookie.value)
                assertEquals(-1, cookie.sameSite)
                assertEquals(WindowsSourceBrowserHost.CookiePartitionState.Unpartitioned, cookie.partitionState)
            } finally {
                host.close()
            }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `actual partitioned HTTP Cookie is retained and rejects complete export and destructive projection`(
        @TempDir root: Path,
    ) = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            exchange.responseHeaders.add(
                "Set-Cookie",
                "partitioned=retained; Path=/; Secure; SameSite=None; Partitioned",
            )
            exchange.sendResponseHeaders(200, -1)
            exchange.close()
        }
        server.start()
        try {
            val paths = DesktopPlatformPaths.resolve(
                "Windows",
                root.toString(),
                mapOf("APPDATA" to root.toString(), "LOCALAPPDATA" to root.toString()),
            )
            val host = assertInstanceOf(
                WindowsSourceBrowserHost.OpenResult.Opened::class.java,
                WindowsSourceBrowserHost.open(paths, visible = false),
            ).host
            try {
                val url = "http://127.0.0.1:${server.address.port}/".toHttpUrl()
                host.navigate(url)
                withTimeout(20_000) { while (host.state().navigations == 0) delay(25) }
                val partitioned = host.cookies().single { it.name == "partitioned" }
                assertEquals(WindowsSourceBrowserHost.CookiePartitionState.Partitioned, partitioned.partitionState)
                val scope = CookieScope("partitioned", setOf(url.host))
                val base =
                    CookieSnapshot(scope, 0, "native", 0, emptyList(), CookieCoverage.FullDomains(scope.allowedHosts))
                assertEquals(WindowsSourceBrowserHost.CookieCaptureResult.NeedsAdapter, host.captureCookies(base))
                assertEquals(
                    CookieProjectionResult.Unrepresentable,
                    WindowsCookieProjectionPort(host).replaceScope("op", base),
                )
                assertEquals("retained", host.cookies().single { it.name == "partitioned" }.value)
            } finally {
                host.close()
            }
        } finally {
            server.stop(0)
        }
    }
}
