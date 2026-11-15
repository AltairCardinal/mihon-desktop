package mihon.desktop.network

import com.sun.jna.Pointer
import com.sun.net.httpserver.HttpServer
import eu.kanade.tachiyomi.network.DesktopCookieJar
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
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
import java.io.File
import java.lang.management.ManagementFactory
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

@Tag("native-window")
class WindowsSourceBrowserNativeTest {
    private fun paths(root: Path) = DesktopPlatformPaths.resolve(
        "Windows",
        root.toString(),
        mapOf("APPDATA" to root.toString(), "LOCALAPPDATA" to root.toString()),
    )

    @Test
    fun `navigation cancelled while waiting for its host lock sends no HTTP request`(
        @TempDir root: Path,
    ) = runBlocking {
        val requests = AtomicInteger()
        val firstRequest = CompletableDeferred<Unit>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            requests.incrementAndGet()
            firstRequest.complete(Unit)
            exchange.sendResponseHeaders(200, -1)
            exchange.close()
        }
        server.start()
        try {
            val host = assertInstanceOf(
                WindowsSourceBrowserHost.OpenResult.Opened::class.java,
                WindowsSourceBrowserHost.open(paths(root), visible = false),
            ).host
            try {
                val worker = AtomicLong()
                val threads = ManagementFactory.getThreadMXBean()
                val navigation = synchronized(host) {
                    val running = async(Dispatchers.IO) {
                        worker.set(Thread.currentThread().threadId())
                        host.navigate("http://127.0.0.1:${server.address.port}/cancelled".toHttpUrl())
                    }
                    val deadline = System.nanoTime() + 3_000_000_000
                    var blocked = false
                    while (!blocked && System.nanoTime() < deadline) {
                        val info = worker.get().takeIf { it > 0 }?.let(threads::getThreadInfo)
                        blocked = info?.threadState == Thread.State.BLOCKED &&
                            info.lockInfo?.identityHashCode == System.identityHashCode(host)
                        if (!blocked) Thread.sleep(5)
                    }
                    try {
                        assertTrue(blocked, "The actual native worker must be blocked on this host's monitor")
                    } finally {
                        running.cancel()
                    }
                    running
                }
                navigation.join()
                withTimeoutOrNull(250) { firstRequest.await() }
                assertEquals(
                    0,
                    requests.get(),
                    "Cancellation before acquiring the host lock must prevent the real HTTP navigation",
                )
                assertEquals(0, host.state().navigations)
            } finally {
                host.close()
            }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `initial native navigation waits for seeded cookies`(@TempDir root: Path) = runBlocking {
        val firstStatus = CompletableDeferred<Int>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/protected") { exchange ->
            val status = if (exchange.requestHeaders.getFirst("Cookie")?.contains("seeded=seed-secret") ==
                true
            ) {
                200
            } else {
                401
            }
            firstStatus.complete(status)
            exchange.sendResponseHeaders(status, -1)
            exchange.close()
        }
        server.start()
        try {
            val host = assertInstanceOf(
                WindowsSourceBrowserHost.OpenResult.Opened::class.java,
                WindowsSourceBrowserHost.open(paths(root), visible = false),
            ).host
            try {
                val url = "http://127.0.0.1:${server.address.port}/api/protected".toHttpUrl()
                val expiry = System.currentTimeMillis() + 3_600_000
                val seeded = WindowsSourceBrowserHost.Cookie(
                    "seeded",
                    "seed-secret",
                    url.host,
                    "/api",
                    null,
                    false,
                    true,
                    1,
                    partitionState = WindowsSourceBrowserHost.CookiePartitionState.Unpartitioned,
                )
                val invalid = WindowsSourceBrowserHost.Cookie(
                    "invalid name",
                    "secret",
                    url.host,
                    "/api",
                    null,
                    false,
                    false,
                    1,
                    partitionState = WindowsSourceBrowserHost.CookiePartitionState.Unpartitioned,
                )
                val invalidResult = runCatching { host.navigate(url, listOf(seeded, invalid)) }
                assertInstanceOf(IllegalArgumentException::class.java, invalidResult.exceptionOrNull())
                assertTrue(
                    host.cookies().isEmpty(),
                    "The entire input batch must be validated before its first native write",
                )
                assertTrue(!firstStatus.isCompleted, "Invalid input must not start navigation")
                val rejected = WindowsSourceBrowserHost.Cookie(
                    "__Host-rejected",
                    "secret",
                    ".source.test",
                    "/not-root",
                    null,
                    true,
                    true,
                    1,
                    partitionState = WindowsSourceBrowserHost.CookiePartitionState.Unpartitioned,
                )
                val rejectedResult = runCatching { host.navigate(url, listOf(seeded, rejected)) }
                assertInstanceOf(IllegalStateException::class.java, rejectedResult.exceptionOrNull())
                assertEquals(null, withTimeoutOrNull(250) { firstStatus.await() })
                assertTrue(!firstStatus.isCompleted, "A native rejection must not start navigation")
                assertEquals(0, host.state().navigations)
                assertTrue(host.cookies().none { it.name == "__Host-rejected" })
                host.navigate(
                    url,
                    listOf(
                        seeded,
                        WindowsSourceBrowserHost.Cookie(
                            "parent",
                            "parent-secret",
                            ".source.test",
                            "/account",
                            expiry,
                            true,
                            true,
                            0,
                            partitionState = WindowsSourceBrowserHost.CookiePartitionState.Unpartitioned,
                        ),
                        WindowsSourceBrowserHost.Cookie(
                            "strict",
                            "strict-secret",
                            url.host,
                            "/strict",
                            expiry,
                            true,
                            false,
                            2,
                            partitionState = WindowsSourceBrowserHost.CookiePartitionState.Unpartitioned,
                        ),
                        WindowsSourceBrowserHost.Cookie(
                            "expired",
                            "old-secret",
                            url.host,
                            "/api",
                            System.currentTimeMillis() - 10_000,
                            false,
                            false,
                            1,
                            partitionState = WindowsSourceBrowserHost.CookiePartitionState.Unpartitioned,
                        ),
                    ),
                )
                assertEquals(
                    200,
                    withTimeout(15_000) {
                        firstStatus.await()
                    },
                    "The first real WebView request must use the seeded session",
                )
                val actual = host.cookies()
                assertEquals(setOf("seeded", "parent", "strict"), actual.map { it.name }.toSet())
                val session = actual.single { it.name == "seeded" }
                assertTrue(session.hostOnly && session.httpOnly && !session.secure)
                assertEquals(null, session.expiresAt)
                assertEquals("/api", session.path)
                assertEquals(1, session.sameSite)
                val parent = actual.single { it.name == "parent" }
                assertTrue(!parent.hostOnly && parent.httpOnly && parent.secure)
                assertEquals(".source.test", parent.domain)
                assertEquals("/account", parent.path)
                assertEquals(0, parent.sameSite)
                assertTrue(abs(parent.expiresAt!! - expiry) < 1000)
                val strict = actual.single { it.name == "strict" }
                assertTrue(strict.hostOnly && strict.secure && !strict.httpOnly)
                assertEquals(2, strict.sameSite)
                val jar = DesktopCookieJar()
                val request = Request.Builder().url(url).build()
                val client = OkHttpClient.Builder().cookieJar(jar).build()
                assertEquals(401, client.newCall(request).execute().use { it.code })
                DesktopAuthenticatedSessionCommitter(jar).commit(
                    SourceLoginRequest(url, setOf("seeded"), 30_000),
                    AuthenticatedSession(
                        actual.filter { it.domain == url.host }.map {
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
                    ),
                )
                assertEquals(200, client.newCall(request).execute().use { it.code })
                assertTrue(jar.get(url.resolve("/strict")!!).none { it.name == "strict" })
                assertTrue(jar.get("https://127.0.0.1/strict".toHttpUrl()).any { it.name == "strict" })
            } finally {
                host.close()
            }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `old ABI and missing ABI exports fail before runtime or profile access`(@TempDir root: Path) = runBlocking {
        val fixtures = File(checkNotNull(System.getProperty("mihon.sourceBrowser.testFixtures.dir")))
        for (name in listOf("abi1", "abi2", "abi3", "abi4", "abi5", "abi6", "abi7", "missing-abi", "abi8-incomplete")) {
            val resources = root.resolve(name).toFile().apply { mkdirs() }
            Files.copy(fixtures.resolve("$name.dll").toPath(), resources.resolve("mihon-source-browser.dll").toPath())
            val result = WindowsSourceBrowserHost.open(
                paths(root.resolve("profile-$name")),
                resourceDirectory = resources,
                visible = false,
            )
            assertEquals(
                WindowsSourceBrowserHost.Reason.AbiMismatch,
                (result as WindowsSourceBrowserHost.OpenResult.Unavailable).reason,
            )
            assertTrue(!root.resolve("profile-$name/Mihon/source-browser").toFile().exists())
        }
    }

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
