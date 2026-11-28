package mihon.desktop.extension

import android.app.Application
import android.content.Context
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.window.launchApplication
import eu.kanade.tachiyomi.core.security.SecurityPreferences
import eu.kanade.tachiyomi.network.CookiePartitionKnowledge
import eu.kanade.tachiyomi.network.CookieScope
import eu.kanade.tachiyomi.network.SessionCookieSameSite
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mihon.desktop.DesktopUiDependencies
import mihon.desktop.LocalDesktopUiDependencies
import mihon.desktop.di.inMemoryDesktopPreferenceStore
import mihon.desktop.di.initDesktopDIForTest
import mihon.desktop.network.DesktopSourceBrowserEntryRuntime
import mihon.desktop.network.SourceBrowserContextFailure
import mihon.desktop.network.SourceBrowserContextResult
import mihon.desktop.network.SourceBrowserRoute
import mihon.desktop.network.WindowsSourceBrowserHost
import mihon.desktop.platform.DesktopNetworkHelper
import mihon.desktop.platform.DesktopPlatformPaths
import mihon.desktop.platform.browser.DesktopSourceBrowserController
import mihon.desktop.platform.browser.DesktopSourceBrowserPurpose
import mihon.desktop.security.DesktopAppLock
import mihon.desktop.settings.DesktopAppPreferences
import mihon.desktop.settings.GlobalNetworkMode
import mihon.desktop.ui.browser.DesktopSourceBrowserRuntimeHost
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.Isolated
import tachiyomi.domain.source.service.SourceManager
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.net.InetAddress
import java.net.Proxy
import java.nio.file.FileSystems
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

@Isolated
@Tag("real-source-account")
@EnabledOnOs(OS.WINDOWS)
class RealZerobywBrowserCompatibilityTest {
    @Test
    fun `verified Zero uses HTTPS for a fresh install and preserves a custom override`(@TempDir root: File) {
        withSource(root, beforeLoad = {
            Injekt.get<Application>().getSharedPreferences(
                "source_$SOURCE_ID",
                Context.MODE_PRIVATE,
            ).edit().clear().commit()
        }) { source, _ ->
            assertEquals("https://www.zerobyw33.com", source.baseUrl)
            setBaseUrl("https://custom.example")
            Injekt.get<DesktopExtensionManager>().loadAll()
            val reloaded = Injekt.get<DesktopExtensionManager>().getSource(SOURCE_ID) as HttpSource
            assertEquals("https://custom.example", reloaded.baseUrl)
        }
    }

    @Test
    fun `installed Zerobyw resolves browser context from the real work detail URL`(@TempDir root: File) =
        withSource(root) { source, browser ->
            val manga = SManga.create().apply { url = DETAIL_PATH }
            for (origin in listOf("http://www.zerobyw33.com", "http://zerobyw33.com")) {
                setBaseUrl(origin)
                val target = source.getMangaUrl(manga).toHttpUrl()
                assertEquals("$origin$DETAIL_PATH", target.toString())

                val helper = Injekt.get<DesktopNetworkHelper>()
                assertEquals(
                    SourceBrowserContextResult.Unsupported(SourceBrowserContextFailure.SourceClientUnsupported),
                    helper.browserNetworkContext(SOURCE_ID, source.client, source.headers, target),
                )
                val context = assertInstanceOf(
                    SourceBrowserContextResult.Ready::class.java,
                    browser.networkContext(SOURCE_ID, source, target),
                ).context
                assertEquals(SourceBrowserRoute.Direct, context.route)
                assertEquals(setOf(origin.toHttpUrl()), context.allowedOrigins)
                assertEquals(source.headers["User-Agent"], context.userAgent)
                assertEquals(
                    SourceBrowserContextResult.Unsupported(SourceBrowserContextFailure.SourceClientUnsupported),
                    browser.networkContext(SOURCE_ID, source, target, DesktopSourceBrowserPurpose.LoginRecovery),
                )

                val otherHost = if (target.host.startsWith("www.")) {
                    target.host.removePrefix("www.")
                } else {
                    "www.${target.host}"
                }
                assertEquals(
                    SourceBrowserContextResult.Unsupported(SourceBrowserContextFailure.SourceClientUnsupported),
                    browser.networkContext(SOURCE_ID, source, target.newBuilder().host(otherHost).build()),
                )
            }
        }

    @Test
    fun `same plugin metadata and interceptor classes do not admit an unknown jar`(@TempDir root: File) =
        withSource(root, changeBytes = true) { source, browser ->
            val target = source.getMangaUrl(SManga.create().apply { url = DETAIL_PATH }).toHttpUrl()
            assertEquals(
                SourceBrowserContextResult.Unsupported(SourceBrowserContextFailure.SourceClientUnsupported),
                browser.networkContext(SOURCE_ID, source, target),
            )
        }

    @Test
    @EnabledIfEnvironmentVariable(named = "ZERO_BROWSER_NATIVE_RESOURCES", matches = ".+")
    fun `actual Windows system policy carries the Zerobyw detail URL to WebView2`(@TempDir root: File) =
        withSource(root, networkMode = GlobalNetworkMode.SYSTEM) { source, browser ->
            MockWebServer().use { server ->
                server.start(InetAddress.getByName("127.0.0.1"), 0)
                setBaseUrl(server.url("/").toString().removeSuffix("/"))
                val target = source.getMangaUrl(SManga.create().apply { url = DETAIL_PATH }).toHttpUrl()
                assertEquals(server.url(DETAIL_PATH), target)
                assertEquals(
                    Proxy.NO_PROXY,
                    source.client.proxySelector.select(target.toUri()).single(),
                    "The current Windows settings must bypass this loopback test site",
                )
                val context = assertInstanceOf(
                    SourceBrowserContextResult.Ready::class.java,
                    browser.networkContext(SOURCE_ID, source, target),
                ).context
                val resources = File(requireNotNull(System.getenv("ZERO_BROWSER_NATIVE_RESOURCES")))
                check(resources.resolve("mihon-source-browser.dll").isFile) { "Missing WebView2 bridge in $resources" }
                server.enqueue(MockResponse(body = "<!doctype html><title>Zerobyw detail fixture</title>"))
                val host = assertInstanceOf(
                    WindowsSourceBrowserHost.OpenResult.Opened::class.java,
                    WindowsSourceBrowserHost.open(
                        Injekt.get<DesktopPlatformPaths>(),
                        visible = false,
                        resourceDirectory = resources,
                        networkContext = context,
                    ),
                ).host
                try {
                    host.navigate(target, isCurrent = context.isCurrent)
                    val request = checkNotNull(server.takeRequest(20, TimeUnit.SECONDS)) {
                        "WebView2 sent no request to the loopback detail site"
                    }
                    assertEquals("GET", request.method)
                    assertEquals(target, request.url)
                    assertEquals(context.userAgent, request.headers["User-Agent"])
                } finally {
                    host.close()
                }
            }
        }

    @Test
    @EnabledIfEnvironmentVariable(named = "ZERO_BROWSER_NATIVE_RESOURCES", matches = ".+")
    fun `browser writes and clears cookies alongside unseeded legacy records`(@TempDir root: File) {
        root.resolve("cookies.json").writeText(
            """
            {"127.0.0.1":[{"name":"legacy","value":"original","domain":"127.0.0.1","path":"/",
            "expiresAt":253402300799000,"secure":false,"httpOnly":true,"hostOnly":true}]}
            """.trimIndent(),
            Charsets.UTF_8,
        )
        withSource(root, networkMode = GlobalNetworkMode.SYSTEM) { source, browser ->
            MockWebServer().use { server ->
                server.start(InetAddress.getByName("127.0.0.1"), 0)
                setBaseUrl(server.url("/").toString().removeSuffix("/"))
                val target = source.getMangaUrl(SManga.create().apply { url = DETAIL_PATH }).toHttpUrl()
                val requests = LinkedBlockingQueue<RecordedRequest>()
                val observedBrowserCookies = LinkedBlockingQueue<String>()
                val collectingManagedCookie = AtomicBoolean(true)
                server.dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        if (collectingManagedCookie.get()) {
                            return MockResponse.Builder().code(200)
                                .addHeader("Cache-Control", "no-store")
                                .addHeader("Set-Cookie", "known=seed; Path=/")
                                .body("managed cookie fixture").build()
                        }
                        if (request.url.encodedPath == "/cookie-observed") {
                            observedBrowserCookies.add(request.headers["Cookie"].orEmpty())
                            return MockResponse(code = 204)
                        }
                        if (request.url != target) return MockResponse(code = 404)
                        requests.add(request)
                        return MockResponse.Builder().code(200)
                            .addHeader("Content-Type", "text/html")
                            .addHeader("Cache-Control", "no-store")
                            .addHeader("Set-Cookie", "fromBrowser=new; Path=/; SameSite=Lax")
                            .body("<!doctype html><title>Zerobyw detail fixture</title>" +
                                "<script>fetch('/cookie-observed')</script>").build()
                    }
                }
                val helper = Injekt.get<DesktopNetworkHelper>()
                val jar = helper.cookieJar
                helper.clientForSource(SOURCE_ID).newCall(Request.Builder().url(target).build()).execute().use {
                    assertEquals(200, it.code)
                }
                collectingManagedCookie.set(false)
                val cookieScope = CookieScope("zero-legacy-fixture", setOf(target.host))
                val original = jar.snapshot(cookieScope)
                val legacy = original.cookies.single { it.name == "legacy" }
                assertEquals(SessionCookieSameSite.UNKNOWN, legacy.sameSite)
                assertEquals(CookiePartitionKnowledge.UNKNOWN, legacy.partitionKnowledge)
                val known = original.cookies.single { it.name == "known" }
                assertEquals(SessionCookieSameSite.UNSPECIFIED, known.sameSite)
                assertEquals(CookiePartitionKnowledge.UNPARTITIONED, known.partitionKnowledge)
                val resources = requireNotNull(System.getenv("ZERO_BROWSER_NATIVE_RESOURCES"))
                val resourceProperty = "mihon.sourceBrowser.resources.dir"
                val savedResource = System.setProperty(resourceProperty, resources)
                val controller = Injekt.get<DesktopSourceBrowserController>()
                val dependencies = DesktopUiDependencies.fromInjekt()
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                val app = scope.launchApplication {
                    CompositionLocalProvider(LocalDesktopUiDependencies provides dependencies) {
                        DesktopSourceBrowserRuntimeHost(
                            controller,
                            Injekt.get<DesktopAppLock>(),
                            Injekt.get<SecurityPreferences>(),
                            Injekt.get<DesktopAppPreferences>(),
                            visible = false,
                        )
                    }
                }
                try {
                    repeat(2) { visit ->
                        val opened = withTimeout(30_000) { browser.open(SOURCE_ID, source, target.toString()) }
                        assertTrue(
                            opened.isSuccess,
                            "Mounted browser failed before navigation: ${controller.feedback.value}",
                        )
                        val request = checkNotNull(requests.poll(5, TimeUnit.SECONDS))
                        assertEquals(target, request.url)
                        val sent = request.headers["Cookie"].orEmpty().split("; ").toSet()
                        assertEquals(
                            if (visit ==
                                0
                            ) {
                                setOf("known=seed")
                            } else {
                                setOf("known=seed", "fromBrowser=new")
                            },
                            sent,
                        )
                        val received = checkNotNull(observedBrowserCookies.poll(5, TimeUnit.SECONDS))
                        assertTrue("fromBrowser=new" in received.split("; "))
                        if (visit == 0) {
                            controller.returnToApp()
                            withTimeout(20_000) { controller.activeSession.first { it == null } }
                            val stored = jar.snapshot(cookieScope).cookies.associateBy { it.name }
                            assertEquals(legacy, stored["legacy"])
                            assertEquals(known, stored["known"])
                            assertEquals("new", stored["fromBrowser"]?.value)
                            assertEquals(SessionCookieSameSite.LAX, stored["fromBrowser"]?.sameSite)
                        } else {
                            val confirmation = controller.prepareClear(
                                requireNotNull(controller.activeSession.value),
                            ).getOrThrow()
                            controller.confirmClear(confirmation).getOrThrow()
                            withTimeout(20_000) { controller.activeSession.first { it == null } }
                            assertTrue(jar.snapshot(cookieScope).cookies.isEmpty())
                        }
                    }
                } finally {
                    controller.closeAndJoin()
                    app.cancel()
                    withTimeout(10_000) { app.join() }
                    scope.cancel()
                    if (savedResource == null) {
                        System.clearProperty(resourceProperty)
                    } else {
                        System.setProperty(resourceProperty, savedResource)
                    }
                }
            }
        }
    }

    private fun withSource(
        root: File,
        changeBytes: Boolean = false,
        networkMode: GlobalNetworkMode = GlobalNetworkMode.DIRECT,
        beforeLoad: () -> Unit = {},
        test: suspend (HttpSource, DesktopSourceBrowserEntryRuntime) -> Unit,
    ) = runBlocking<Unit> {
        Sb07RealExtensionFixture.isolatePreferences()
        val previousInjekt = Injekt
        val preferences = inMemoryDesktopPreferenceStore()
        DesktopAppPreferences(preferences).globalNetworkMode.set(networkMode)
        val profile = initDesktopDIForTest(root, preferences)
        try {
            beforeLoad()
            installFixture(Injekt.get<DesktopPlatformPaths>().extensionsDir, changeBytes)
            Injekt.get<DesktopExtensionManager>().loadAll()
            val source = Injekt.get<SourceManager>().get(SOURCE_ID) as HttpSource
            test(source, Injekt.get<DesktopSourceBrowserEntryRuntime>())
        } finally {
            setBaseUrl(null)
            profile.closeAndJoin()
            Injekt = previousInjekt
        }
    }

    private fun setBaseUrl(url: String?) {
        val preferences = Injekt.get<Application>().getSharedPreferences("source_$SOURCE_ID", Context.MODE_PRIVATE)
        // Initialize the source's preference schema so its constructor preserves the test override.
        preferences.edit().putString("defaultBaseUrl", "http://www.zerobyw33.com")
            .putString("overrideBaseUrl", url).apply()
    }

    private fun installFixture(directory: File, changeBytes: Boolean) {
        val original = File(
            checkNotNull(System.getenv("ZERO_BROWSER_JAR")) { "Set ZERO_BROWSER_JAR to the installed Zerobyw 1.6.2 JAR" },
        )
        assertEquals(
            SHA256,
            MessageDigest.getInstance("SHA-256").digest(original.readBytes()).joinToString("") { "%02x".format(it) },
        )
        val runtime = original.copyTo(directory.resolve("$PACKAGE.jar"))
        if (changeBytes) {
            FileSystems.newFileSystem(runtime.toPath()).use { jar ->
                Files.writeString(jar.getPath("/unknown-artifact-marker"), "changed")
            }
        }
        writeExtensionMeta(
            runtime,
            ExtensionMeta(
                pkgName = PACKAGE,
                versionCode = 106002,
                versionName = "1.6.2",
                artifactSha256 = SHA256,
                name = "Zerobyw",
                language = "zh",
                extensionClass = "keiyoushi.source.Generated",
                strictProvider = true,
            ),
        )
    }

    private companion object {
        const val PACKAGE = "eu.kanade.tachiyomi.extension.zh.zerobyw"
        const val SOURCE_ID = 8_743_284_448_117_690_086L
        const val SHA256 = "521284d671c9e218634a9a1d29206bc031647d205e9242699bf34988b1e115da"
        const val DETAIL_PATH = "/pc/details/?kuid=23347"
    }
}
