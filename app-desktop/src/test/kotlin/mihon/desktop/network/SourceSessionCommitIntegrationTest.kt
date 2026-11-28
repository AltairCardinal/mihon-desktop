package mihon.desktop.network

import com.sun.net.httpserver.HttpServer
import eu.kanade.tachiyomi.network.CookieApplyResult
import eu.kanade.tachiyomi.network.CookiePartitionKnowledge
import eu.kanade.tachiyomi.network.CookieScope
import eu.kanade.tachiyomi.network.SessionCookie
import eu.kanade.tachiyomi.network.SessionCookieSameSite
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mihon.desktop.di.inMemoryDesktopPreferenceStore
import mihon.desktop.di.initDesktopDIForTest
import mihon.desktop.platform.DesktopNetworkHelper
import mihon.desktop.platform.DesktopPlatformPaths
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.Isolated
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger

@Tag("native-window")
@Isolated
class SourceSessionCommitIntegrationTest {
    @Test
    fun `failed native projection gates real HTTP until restart recovery projects the durable group`(
        @TempDir root: Path,
    ) = runBlocking {
        val protectedRequests = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val isProtected = exchange.requestURI.path == "/protected"
            if (isProtected) protectedRequests.incrementAndGet()
            val authorized = exchange.requestHeaders.getFirst("Cookie").orEmpty().split(';').any {
                it.trim() ==
                    "sid=browser-persisted"
            }
            exchange.sendResponseHeaders(if (!isProtected || authorized) 200 else 401, -1)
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
            val url = "http://127.0.0.1:${server.address.port}/protected".toHttpUrl()
            val scope = CookieScope("restart-fixture", setOf(url.host))
            val first = initDesktopDIForTest(paths.configDir, inMemoryDesktopPreferenceStore())
            try {
                val helper = Injekt.get<DesktopNetworkHelper>()
                helper.cookieJar.receiveSetCookie(
                    url,
                    listOf("sid=before; Max-Age=3600; HttpOnly; SameSite=Lax; Path=/"),
                )
                val base = helper.cookieJar.snapshot(scope)
                val ephemeral =
                    SessionCookie(
                        "ephemeral",
                        "SESSION_CANARY_NOT_PERSISTED",
                        url.host,
                        true,
                        "/",
                        null,
                        false,
                        true,
                        SessionCookieSameSite.LAX,
                        partitionKnowledge = CookiePartitionKnowledge.UNPARTITIONED,
                    )
                val web = base.copy(cookies = base.cookies.map { it.copy(value = "browser-persisted") } + ephemeral)
                val host = assertInstanceOf(
                    WindowsSourceBrowserHost.OpenResult.Opened::class.java,
                    WindowsSourceBrowserHost.open(paths, visible = false),
                ).host
                val port = WindowsCookieProjectionPort(host)
                try {
                    host.navigate(
                        url.resolve("/before")!!,
                        listOf(
                            WindowsSourceBrowserHost.Cookie(
                                "sid",
                                "before",
                                url.host,
                                "/",
                                base.cookies.single().expiresAt,
                                false,
                                true,
                                1,
                                partitionState = WindowsSourceBrowserHost.CookiePartitionState.Unpartitioned,
                            ),
                            WindowsSourceBrowserHost.Cookie(
                                "ephemeral",
                                ephemeral.value,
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
                } finally {
                    host.close()
                }
                helper.sourceSessionApplier.bindProjection(port).use {
                    assertInstanceOf(
                        CookieApplyResult.Pending::class.java,
                        helper.sourceSessionApplier.apply(base, web),
                    )
                    val client = helper.client.newBuilder().proxy(Proxy.NO_PROXY).build()
                    assertThrows(IOException::class.java) { code(client, url.toString()) }
                    assertEquals(0, protectedRequests.get(), "Pending projection must stop actual network admission")
                    assertFalse(
                        paths.configDir.resolve("cookies.json").readText(Charsets.UTF_8).contains(ephemeral.value),
                    )
                }
            } finally {
                first.closeAndJoin()
            }
            val second = initDesktopDIForTest(paths.configDir, inMemoryDesktopPreferenceStore())
            try {
                val helper = Injekt.get<DesktopNetworkHelper>()
                val client = helper.client.newBuilder().proxy(Proxy.NO_PROXY).build()
                assertThrows(IOException::class.java) { code(client, url.toString()) }
                assertEquals(0, protectedRequests.get())
                val host = assertInstanceOf(
                    WindowsSourceBrowserHost.OpenResult.Opened::class.java,
                    WindowsSourceBrowserHost.open(paths, visible = false),
                ).host
                try {
                    helper.sourceSessionApplier.bindProjection(WindowsCookieProjectionPort(host)).use {
                        assertInstanceOf(CookieApplyResult.Applied::class.java, helper.sourceSessionApplier.recover())
                    }
                    assertEquals(200, code(client, url.toString()))
                    assertEquals(
                        mapOf("sid" to "browser-persisted"),
                        helper.cookieJar.snapshot(scope).cookies.associate {
                            it.name to
                                it.value
                        },
                    )
                    assertEquals(mapOf("sid" to "browser-persisted"), host.cookies().associate { it.name to it.value })
                } finally {
                    host.close()
                }
            } finally {
                second.closeAndJoin()
            }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `real DI browser return preserves concurrent HTTP cookies in master and native projection`(
        @TempDir root: Path,
    ) = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val route = exchange.requestURI.path
            if (route ==
                "/refresh"
            ) {
                exchange.responseHeaders.add("Set-Cookie", "refresh=http-current; SameSite=Strict; Path=/")
            }
            val cookies = exchange.requestHeaders.getFirst("Cookie").orEmpty().split(';').map(String::trim).toSet()
            val allowed = route != "/protected" || cookies.containsAll(setOf("sid=browser-new", "refresh=http-current"))
            exchange.sendResponseHeaders(if (allowed) 200 else 401, -1)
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
            val context = initDesktopDIForTest(paths.configDir, inMemoryDesktopPreferenceStore())
            try {
                val helper = Injekt.get<DesktopNetworkHelper>()
                val applier = Injekt.get<DesktopSourceSessionApplier>()
                assertSame(
                    helper.sourceSessionApplier,
                    applier,
                    "DI must retain one workflow owner for this actual managed jar",
                )
                val client = helper.client.newBuilder().proxy(Proxy.NO_PROXY).build()
                val url = "http://127.0.0.1:${server.address.port}/protected".toHttpUrl()
                helper.cookieJar.receiveSetCookie(url, listOf("sid=before; SameSite=Lax; Path=/"))
                val base = helper.cookieJar.snapshot(CookieScope("fixture", setOf(url.host)))
                assertEquals(401, code(client, url.toString()))
                val host = assertInstanceOf(
                    WindowsSourceBrowserHost.OpenResult.Opened::class.java,
                    WindowsSourceBrowserHost.open(paths, visible = false),
                ).host
                try {
                    host.navigate(
                        url.resolve("/login")!!,
                        listOf(
                            WindowsSourceBrowserHost.Cookie(
                                "sid",
                                "browser-new",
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
                    assertEquals(200, code(client, url.resolve("/refresh")!!.toString()))
                    val web = assertInstanceOf(
                        WindowsSourceBrowserHost.CookieCaptureResult.Complete::class.java,
                        host.captureCookies(base),
                    ).snapshot
                    applier.bindProjection(WindowsCookieProjectionPort(host)).use {
                        val result = applier.apply(base, web)
                        assertEquals(
                            200,
                            code(client, url.toString()),
                            "The same protected request must authenticate after the actual shared transaction",
                        )
                        assertInstanceOf(CookieApplyResult.Applied::class.java, result)
                    }
                    assertEquals(
                        mapOf("sid" to "browser-new", "refresh" to "http-current"),
                        host.cookies().associate {
                            it.name to
                                it.value
                        },
                    )
                    assertEquals(mapOf("sid" to 1, "refresh" to 2), host.cookies().associate { it.name to it.sameSite })
                    assertEquals(
                        mapOf("sid" to "Lax", "refresh" to "Strict"),
                        helper.cookieJar.get(url).associate {
                            it.name to
                                it.sameSite
                        },
                    )
                } finally {
                    host.close()
                }
            } finally {
                context.closeAndJoin()
            }
        } finally {
            server.stop(0)
        }
    }

    private fun code(client: OkHttpClient, url: String) = client.newCall(
        Request.Builder().url(url).build(),
    ).execute().use {
        it.code
    }
}
