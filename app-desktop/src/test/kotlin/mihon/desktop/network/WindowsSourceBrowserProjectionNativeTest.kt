package mihon.desktop.network

import com.sun.net.httpserver.HttpServer
import eu.kanade.tachiyomi.network.CookieCoverage
import eu.kanade.tachiyomi.network.CookiePartitionKnowledge
import eu.kanade.tachiyomi.network.CookieProjectionResult
import eu.kanade.tachiyomi.network.CookieScope
import eu.kanade.tachiyomi.network.CookieSnapshot
import eu.kanade.tachiyomi.network.SessionCookie
import eu.kanade.tachiyomi.network.SessionCookieSameSite
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mihon.desktop.platform.DesktopPlatformPaths
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.lang.management.ManagementFactory
import java.net.InetSocketAddress
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

@Tag("native-window")
class WindowsSourceBrowserProjectionNativeTest {
    @Test
    fun `revoked projection lease queued on the real host monitor performs no native writes`(
        @TempDir root: Path,
    ) = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            exchange.sendResponseHeaders(200, -1)
            exchange.close()
        }
        server.start()
        try {
            val paths = DesktopPlatformPaths.resolve(
                "Windows",
                root.toString(),
                mapOf(
                    "APPDATA" to root.toString(),
                    "LOCALAPPDATA" to root.toString(),
                ),
            )
            val host = assertInstanceOf(
                WindowsSourceBrowserHost.OpenResult.Opened::class.java,
                WindowsSourceBrowserHost.open(paths, visible = false),
            ).host
            try {
                val url = "http://127.0.0.1:${server.address.port}/".toHttpUrl()
                host.navigate(
                    url,
                    listOf(
                        WindowsSourceBrowserHost.Cookie(
                            "sid",
                            "before",
                            url.host,
                            "/",
                            null,
                            false,
                            true,
                            1,
                            partitionState = WindowsSourceBrowserHost.CookiePartitionState.Unpartitioned,
                        ),
                    ),
                )
                withTimeout(20_000) { while (host.state().navigations == 0) delay(25) }
                val scope = CookieScope("lease", setOf(url.host))
                val target = CookieSnapshot(
                    scope,
                    0,
                    "lease",
                    System.currentTimeMillis(),
                    listOf(
                        SessionCookie(
                            "sid",
                            "late",
                            url.host,
                            true,
                            "/",
                            null,
                            false,
                            true,
                            SessionCookieSameSite.LAX,
                            partitionKnowledge = CookiePartitionKnowledge.UNPARTITIONED,
                        ),
                    ),
                    CookieCoverage.FullDomains(scope.allowedHosts),
                )
                val active = AtomicBoolean(true)
                val port = WindowsCookieProjectionPort(host).withLease(active::get)
                val worker = AtomicLong()
                val threads = ManagementFactory.getThreadMXBean()
                val old = synchronized(host) {
                    val request = async(Dispatchers.IO) {
                        worker.set(Thread.currentThread().threadId())
                        port.replaceScope("old-owner", target)
                    }
                    val deadline = System.nanoTime() + 3_000_000_000L
                    var blocked = false
                    while (!blocked && System.nanoTime() < deadline) {
                        val info = worker.get().takeIf { it != 0L }?.let(threads::getThreadInfo)
                        blocked = info?.threadState == Thread.State.BLOCKED &&
                            info.lockInfo?.identityHashCode == System.identityHashCode(host)
                        if (!blocked) Thread.sleep(5)
                    }
                    try {
                        assertTrue(blocked, "The production projection must be queued on this exact Host monitor")
                    } finally {
                        active.set(false)
                    }
                    request
                }
                assertEquals(CookieProjectionResult.RetryableFailure, old.await())
                assertEquals(
                    "before",
                    host.cookies().single().value,
                    "A retired queue entry must not overwrite the next owner's native group",
                )
                var admissions = 0
                val expiresAfterEnumeration = WindowsCookieProjectionPort(host).withLease { ++admissions == 1 }
                assertEquals(
                    CookieProjectionResult.RetryableFailure,
                    expiresAfterEnumeration.replaceScope("before-write", target),
                )
                assertEquals(2, admissions)
                assertEquals("before", host.cookies().single().value)
                val next = target.copy(cookies = target.cookies.map { it.copy(value = "current") })
                assertEquals(
                    CookieProjectionResult.Applied,
                    WindowsCookieProjectionPort(host).replaceScope("current-owner", next),
                )
                assertEquals("current", host.cookies().single().value)
            } finally {
                host.close()
            }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `scope projection exactly replaces all paths and is idempotent without touching another site`(
        @TempDir root: Path,
    ) = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            exchange.sendResponseHeaders(200, -1)
            exchange.close()
        }
        server.start()
        try {
            val paths = DesktopPlatformPaths.resolve(
                osName = "Windows",
                userHome = root.toString(),
                env = mapOf("APPDATA" to root.toString(), "LOCALAPPDATA" to root.toString()),
            )
            val host = assertInstanceOf(
                WindowsSourceBrowserHost.OpenResult.Opened::class.java,
                WindowsSourceBrowserHost.open(paths, visible = false),
            ).host
            try {
                val url = "http://127.0.0.1:${server.address.port}/".toHttpUrl()
                val scope = CookieScope("local-native", setOf(url.host))
                fun cookie(name: String, value: String, path: String = "/", domain: String = url.host) =
                    WindowsSourceBrowserHost.Cookie(
                        name,
                        value,
                        domain,
                        path,
                        null,
                        false,
                        true,
                        1,
                        partitionState = WindowsSourceBrowserHost.CookiePartitionState.Unpartitioned,
                    )
                val other = cookie("other", "keep", domain = "elsewhere.invalid")
                val parentOnly = cookie("host-parent", "keep-parent", domain = "example.com")
                val sharedParent = cookie("shared-parent", "remove-shared", domain = ".example.com")
                host.navigate(
                    url,
                    listOf(
                        cookie("sid", "old"),
                        cookie("obsolete", "old-path", "/other"),
                        other,
                        parentOnly,
                        sharedParent,
                    ),
                )
                withTimeout(20_000) { while (host.state().navigations == 0) delay(25) }
                val desired = listOf(cookie("sid", "new"), cookie("sid", "api", "/api"))
                host.replaceCookies(scope, desired)
                fun values(
                    items: List<WindowsSourceBrowserHost.Cookie>,
                ) = items.associate {
                    Triple(it.name, it.domain, it.path) to
                        it.value
                }
                val expected = values(desired + listOf(other, parentOnly, sharedParent))
                assertEquals(
                    expected,
                    values(host.cookies()),
                    "Projection must delete missing paths and replace existing values",
                )
                host.replaceCookies(scope, desired)
                assertEquals(expected, values(host.cookies()), "Retry must converge to the same complete scope")
                assertThrows(IllegalArgumentException::class.java) {
                    runBlocking { host.replaceCookies(scope, desired + cookie("invalid name", "rejected")) }
                }
                assertEquals(expected, values(host.cookies()), "Validate the entire batch before deleting any Cookie")
                val port = WindowsCookieProjectionPort(host)
                val unknown =
                    SessionCookie(
                        "sid",
                        "unrepresentable",
                        url.host,
                        true,
                        "/",
                        null,
                        false,
                        true,
                        SessionCookieSameSite.UNKNOWN,
                        partitionKnowledge = CookiePartitionKnowledge.UNPARTITIONED,
                    )
                val unsupported =
                    CookieSnapshot(
                        scope,
                        0,
                        "fixture",
                        System.currentTimeMillis(),
                        listOf(unknown),
                        CookieCoverage.FullDomains(scope.allowedHosts),
                    )
                assertEquals(CookieProjectionResult.Unrepresentable, port.replaceScope("unknown", unsupported))
                assertEquals(
                    CookieProjectionResult.Unrepresentable,
                    port.replaceScope(
                        "unspecified",
                        unsupported.copy(
                            cookies = listOf(
                                unknown.copy(
                                    sameSite = SessionCookieSameSite.UNSPECIFIED,
                                    partitionKnowledge = CookiePartitionKnowledge.UNKNOWN,
                                ),
                            ),
                        ),
                    ),
                )
                assertEquals(
                    CookieProjectionResult.Unrepresentable,
                    port.replaceScope(
                        "partition",
                        unsupported.copy(
                            cookies = listOf(
                                unknown.copy(
                                    sameSite = SessionCookieSameSite.NONE,
                                    secure = true,
                                    partitionKey = "https://top.example",
                                    partitionKnowledge = CookiePartitionKnowledge.PARTITIONED,
                                ),
                            ),
                        ),
                    ),
                )
                assertEquals(
                    expected,
                    values(host.cookies()),
                    "Unsupported attributes must not mutate even the first native Cookie",
                )
                host.replaceCookies(scope, emptyList())
                assertEquals(values(listOf(other, parentOnly, sharedParent)), values(host.cookies()))
                host.replaceCookies(CookieScope("child", setOf("reader.example.com")), emptyList())
                assertEquals(
                    values(listOf(other, parentOnly)),
                    values(host.cookies()),
                    "A child scope includes its shared parent Cookie but never a hostOnly parent",
                )
            } finally {
                host.close()
            }
        } finally {
            server.stop(0)
        }
    }
}
