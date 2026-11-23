package mihon.desktop.extension

import android.app.Application
import android.content.Context
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.coroutines.runBlocking
import mihon.desktop.di.inMemoryDesktopPreferenceStore
import mihon.desktop.di.initDesktopDIForTest
import mihon.desktop.network.DesktopSourceBrowserEntryRuntime
import mihon.desktop.network.SourceBrowserContextFailure
import mihon.desktop.network.SourceBrowserContextResult
import mihon.desktop.network.SourceBrowserRoute
import mihon.desktop.network.WindowsSourceBrowserHost
import mihon.desktop.platform.DesktopNetworkHelper
import mihon.desktop.platform.DesktopPlatformPaths
import mihon.desktop.platform.browser.DesktopSourceBrowserPurpose
import mihon.desktop.settings.DesktopAppPreferences
import mihon.desktop.settings.GlobalNetworkMode
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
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
import java.util.concurrent.TimeUnit

@Isolated
@Tag("real-source-account")
@EnabledOnOs(OS.WINDOWS)
class RealZerobywBrowserCompatibilityTest {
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

    private fun withSource(
        root: File,
        changeBytes: Boolean = false,
        networkMode: GlobalNetworkMode = GlobalNetworkMode.DIRECT,
        test: suspend (HttpSource, DesktopSourceBrowserEntryRuntime) -> Unit,
    ) = runBlocking<Unit> {
        Sb07RealExtensionFixture.isolatePreferences()
        val previousInjekt = Injekt
        val preferences = inMemoryDesktopPreferenceStore()
        DesktopAppPreferences(preferences).globalNetworkMode.set(networkMode)
        val profile = initDesktopDIForTest(root, preferences)
        try {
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
