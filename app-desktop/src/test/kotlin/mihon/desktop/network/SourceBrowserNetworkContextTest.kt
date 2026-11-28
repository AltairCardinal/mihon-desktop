package mihon.desktop.network

import eu.kanade.tachiyomi.source.online.HttpSource
import io.mockk.every
import io.mockk.mockk
import mihon.desktop.platform.DesktopNetworkHelper
import mihon.desktop.platform.browser.DesktopSourceBrowserPurpose
import mihon.desktop.settings.DesktopAppPreferences
import mihon.desktop.settings.DesktopProxyRuntimeConfig
import mihon.desktop.settings.DohProvider
import mihon.desktop.settings.GlobalNetworkMode
import mihon.desktop.settings.PluginNetworkMode
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.CookieJar
import okhttp3.Dns
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import java.io.File
import java.net.Proxy
import java.util.concurrent.TimeUnit

class SourceBrowserNetworkContextTest {
    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `browse shares the real plugin HTTP cookie jar when only its interceptors differ`(@TempDir root: File) {
        val preferences = DesktopAppPreferences(InMemoryPreferenceStore())
        DesktopNetworkHelper(
            root.resolve("cache"),
            root.resolve("cookies.json"),
            globalMode = GlobalNetworkMode.DIRECT,
            appPreferences = preferences,
        ).use { helper ->
            MockWebServer().use { server ->
                server.start()
                helper.bindSourceOwner { "fixture.plugin" }
                val target = server.url("/library")
                val custom = helper.clientForSource(7).newBuilder()
                    .addInterceptor { chain ->
                        chain.proceed(chain.request().newBuilder().header("X-Plugin-API", "fixture").build())
                    }
                    .build()
                val source = mockk<HttpSource> {
                    every { baseUrl } returns server.url("/").toString().trimEnd('/')
                    every { client } returns custom
                    every { headers } returns Headers.headersOf(
                        "User-Agent",
                        "Plugin fixture",
                        "Cookie",
                        "plugin-static=fixture",
                        "Authorization",
                        "Bearer fixture",
                    )
                }
                val runtime = DesktopSourceBrowserEntryRuntime(mockk(), mockk(), helper)
                val context = ready(runtime.networkContext(7, source, target))
                assertFalse(context.isolatedBrowse, "A custom interceptor must not disconnect the managed cookie jar")
                assertEquals(SourceBrowserRoute.Direct, context.route)
                assertEquals("Plugin fixture", context.userAgent)
                assertEquals(setOf(server.url("/")), context.allowedOrigins)
                assertEquals(0, context.headersFor(target).size)
                val otherOrigin = target.newBuilder().host("unrelated.invalid").build()
                assertTrue(ready(runtime.networkContext(7, source, otherOrigin)).isolatedBrowse)
                assertEquals(
                    SourceBrowserContextResult.Unsupported(SourceBrowserContextFailure.SourceClientUnsupported),
                    runtime.networkContext(7, source, target, DesktopSourceBrowserPurpose.LoginRecovery),
                )

                val request = Request.Builder().url(target).build()
                helper.cookieJar.receiveSetCookie(target, listOf("sid=browser-fixture; Path=/"))
                helper.cookieJar.receiveSetCookie(otherOrigin, listOf("other=kept; Path=/"))
                server.enqueue(MockResponse())
                custom.newCall(request).execute().close()
                assertEquals("sid=browser-fixture", server.takeRequest(5, TimeUnit.SECONDS)?.headers?.get("Cookie"))
                helper.cookieJar.clearDomains(setOf(target.host))
                server.enqueue(MockResponse())
                custom.newCall(request).execute().close()
                val cleared = requireNotNull(server.takeRequest(5, TimeUnit.SECONDS))
                assertNull(cleared.headers["Cookie"])
                assertEquals("fixture", cleared.headers["X-Plugin-API"])
                assertEquals("other", custom.cookieJar.loadForRequest(otherOrigin).single().name)
            }
        }
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `standalone browse accepts a custom DNS cookie jar and interceptors without copying plugin headers`(
        @TempDir root: File,
    ) {
        DesktopNetworkHelper(
            root.resolve("cache"),
            root.resolve("cookies.json"),
            globalMode = GlobalNetworkMode.DIRECT,
        ).use { helper ->
            val url = "https://example.com/library".toHttpUrl()
            val custom = helper.client.newBuilder()
                .dns(Dns { Dns.SYSTEM.lookup(it) })
                .cookieJar(CookieJar.NO_COOKIES)
                .addInterceptor { it.proceed(it.request()) }
                .build()
            val headers = Headers.headersOf(
                "User-Agent", "Extension fixture",
                "Cookie", "session=fixture",
                "Authorization", "Bearer fixture",
            )
            assertEquals(
                SourceBrowserContextResult.Unsupported(SourceBrowserContextFailure.SourceClientUnsupported),
                helper.browserNetworkContext(7, custom, headers, url),
            )
            val runtime = DesktopSourceBrowserEntryRuntime(mockk(), mockk(), helper)
            val source = mockk<HttpSource> {
                every { baseUrl } returns "https://example.com"
                every { client } returns custom
                every { this@mockk.headers } returns headers
            }
            val context = ready(runtime.networkContext(7, source, url))
            assertTrue(context.isolatedBrowse)
            assertEquals(SourceBrowserRoute.Direct, context.route)
            assertEquals("Extension fixture", context.userAgent)
            assertEquals(0, context.headersFor(url).size)
            assertEquals(
                SourceBrowserContextResult.Unsupported(SourceBrowserContextFailure.SourceClientUnsupported),
                runtime.networkContext(7, source, url, DesktopSourceBrowserPurpose.LoginRecovery),
            )
            val otherProxy = custom.newBuilder().proxy(
                Proxy(Proxy.Type.HTTP, java.net.InetSocketAddress("127.0.0.1", 9999)),
            ).build()
            assertEquals(
                SourceBrowserContextResult.Unsupported(SourceBrowserContextFailure.SourceClientUnsupported),
                runtime.networkContext(7, source.also { every { it.client } returns otherProxy }, url),
            )
        }
    }

    @Test
    fun `frontend URL never grants API authorization headers to a different origin`(@TempDir root: File) {
        DesktopNetworkHelper(
            root.resolve("cache"),
            root.resolve("cookies.json"),
            globalMode = GlobalNetworkMode.DIRECT,
        ).use { helper ->
            val api = "https://api.example.com/".toHttpUrl()
            val frontend = "https://reader.example.com/manga".toHttpUrl()
            val context = ready(
                helper.browserNetworkContext(
                    7,
                    helper.client,
                    Headers.headersOf("User-Agent", "Fixture", "Authorization", "API_ONLY"),
                    frontend,
                    headerOrigin = api,
                ),
            )
            assertEquals(0, context.headersFor(frontend).size)
            assertEquals("API_ONLY", context.headersFor(api.resolve("/xhr")!!)["Authorization"])
            assertEquals(setOf(api), context.allowedOrigins)
        }
    }

    @Test
    fun `direct context freezes UA and restricts source headers to exact origin`(@TempDir root: File) {
        DesktopNetworkHelper(
            root.resolve("cache"),
            root.resolve("cookies.json"),
            globalMode = GlobalNetworkMode.DIRECT,
        ).use { helper ->
            val target = "https://reader.example.com/account".toHttpUrl()
            val headers = Headers.headersOf(
                "User-Agent",
                "Source fixture/2",
                "Authorization",
                "FIXTURE",
                "X-Source",
                "fixture",
            )
            val context = ready(helper.browserNetworkContext(7, helper.client, headers, target))
            assertEquals("Source fixture/2", context.userAgent)
            assertEquals(SourceBrowserRoute.Direct, context.route)
            assertEquals("FIXTURE", context.headersFor(target.resolve("/xhr")!!)["Authorization"])
            assertEquals("fixture", context.headersFor(target.resolve("/asset")!!)["X-Source"])
            for (other in listOf(
                "https://other.example.com/",
                "http://reader.example.com/",
                "https://reader.example.com:444/",
            )) {
                assertEquals(0, context.headersFor(other.toHttpUrl()).size)
            }
            assertEquals(setOf("https://reader.example.com/".toHttpUrl()), context.allowedOrigins)
            assertTrue(context.isCurrent())
            assertFalse(context.toString().contains("FIXTURE"))
        }
    }

    @Test
    fun `plugin HTTP override wins over global and policy edits invalidate context`(@TempDir root: File) {
        val preferences = DesktopAppPreferences(InMemoryPreferenceStore())
        preferences.pluginNetworkMode("fixture.plugin").set(PluginNetworkMode.MANUAL)
        preferences.pluginProxyUrl("fixture.plugin").set("http://127.0.0.1:7777")
        DesktopNetworkHelper(
            root.resolve("cache"),
            root.resolve("cookies.json"),
            globalMode = GlobalNetworkMode.DIRECT,
            appPreferences = preferences,
        ).use { helper ->
            helper.bindSourceOwner { "fixture.plugin" }
            val context =
                ready(
                    helper.browserNetworkContext(
                        7,
                        helper.clientForSource(7),
                        Headers.headersOf(),
                        "https://fixture.invalid/".toHttpUrl(),
                    ),
                )
            assertEquals(SourceBrowserRoute.HttpProxy("127.0.0.1", 7777), context.route)
            assertTrue(context.isCurrent())
            preferences.pluginProxyUrl("fixture.plugin").set("http://127.0.0.1:8888")
            assertFalse(context.isCurrent())
        }
    }

    @Test
    fun `explicit SOCKS and DoH never degrade to direct`(@TempDir root: File) {
        val url = "https://fixture.invalid/".toHttpUrl()
        DesktopNetworkHelper(
            root.resolve("socks-cache"),
            root.resolve("socks.json"),
            globalMode = GlobalNetworkMode.MANUAL,
            proxyConfig = DesktopProxyRuntimeConfig(Proxy.Type.SOCKS, "127.0.0.1", 9999),
        ).use { helper ->
            assertEquals(
                SourceBrowserContextResult.Unsupported(SourceBrowserContextFailure.SocksUnsupported),
                helper.browserNetworkContext(7, helper.client, Headers.headersOf(), url),
            )
        }
        DesktopNetworkHelper(
            root.resolve("doh-cache"),
            root.resolve("doh.json"),
            dohProvider = DohProvider.GOOGLE,
            globalMode = GlobalNetworkMode.DIRECT,
        ).use { helper ->
            assertEquals(
                SourceBrowserContextResult.Unsupported(SourceBrowserContextFailure.DohUnsupported),
                helper.browserNetworkContext(7, helper.client, Headers.headersOf(), url),
            )
        }
    }

    @Test
    fun `unmanaged client and transport headers cannot masquerade as managed browser context`(@TempDir root: File) {
        DesktopNetworkHelper(
            root.resolve("cache"),
            root.resolve("cookies.json"),
            globalMode = GlobalNetworkMode.DIRECT,
        ).use { helper ->
            val url = "https://fixture.invalid/".toHttpUrl()
            val changed = helper.client.newBuilder().proxy(
                Proxy(Proxy.Type.HTTP, java.net.InetSocketAddress("127.0.0.1", 9999)),
            ).build()
            assertEquals(
                SourceBrowserContextResult.Unsupported(SourceBrowserContextFailure.SourceClientUnsupported),
                helper.browserNetworkContext(7, changed, Headers.headersOf(), url),
            )
            assertEquals(
                SourceBrowserContextResult.Unsupported(SourceBrowserContextFailure.InvalidHeaders),
                helper.browserNetworkContext(
                    7,
                    helper.client,
                    Headers.headersOf("Proxy-Authorization", "FIXTURE"),
                    url,
                ),
            )
        }
    }

    private fun ready(value: SourceBrowserContextResult) =
        assertInstanceOf(SourceBrowserContextResult.Ready::class.java, value).context
}
