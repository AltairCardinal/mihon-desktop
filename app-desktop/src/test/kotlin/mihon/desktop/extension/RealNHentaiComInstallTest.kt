package mihon.desktop.extension

import eu.kanade.tachiyomi.network.CookieScope
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import mihon.desktop.di.inMemoryDesktopPreferenceStore
import mihon.desktop.di.initDesktopDIForTest
import mihon.desktop.network.DesktopSourceBrowserEntryRuntime
import mihon.desktop.network.SourceBrowserContextResult
import mihon.desktop.network.openSourceBrowserProbeHost
import mihon.desktop.network.verifyNativeBrowserCookieRoundTrip
import mihon.desktop.network.windowsSiteBrowseId
import mihon.desktop.platform.DesktopNetworkHelper
import mihon.desktop.settings.DesktopAppPreferences
import mihon.desktop.settings.GlobalNetworkMode
import mihon.domain.extension.service.ExtensionInstallState
import mihon.domain.extensionrepo.model.ExtensionRepo
import mihon.domain.extensionrepo.service.ExtensionStoreCatalogDecoder
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.HttpUrl.Companion.toHttpUrl
import okio.Buffer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.Isolated
import tachiyomi.domain.source.service.SourceManager
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.security.MessageDigest
import java.util.HexFormat

@Isolated
@Tag("real-source-account")
@EnabledIfEnvironmentVariable(named = "MIHON_NHENTAICOM_SIGNED_CACHE", matches = ".+")
class RealNHentaiComInstallTest {
    @Test
    fun `signed nHentai com installs with every declared source`(@TempDir root: File) = runBlocking {
        Sb07RealExtensionFixture.isolatePreferences()
        val artifacts = File(checkNotNull(System.getenv("MIHON_NHENTAICOM_SIGNED_CACHE")))
        fun cached(url: String): ByteArray {
            val entry = artifacts.resolve(sha256(url.encodeToByteArray()))
            check(entry.isFile && entry.length() in 1L..16L * 1024 * 1024) { "Missing or invalid catalog cache entry" }
            return entry.readBytes()
        }
        val directory = ExtensionStoreCatalogDecoder.load(
            ExtensionRepo(REPOSITORY, "Keiyoushi", null, "", SIGNER),
            Json { ignoreUnknownKeys = true },
            ::cached,
        )
        val artifact = directory.entries.single { it.artifact.packageName == PACKAGE }.artifact
        assertEquals(106003L, artifact.versionCode)
        val bytes = cached(checkNotNull(artifact.jarUrl))
        assertEquals(SHA256, sha256(bytes))

        val originalInjekt = Injekt
        val preferences = inMemoryDesktopPreferenceStore()
        DesktopAppPreferences(preferences).globalNetworkMode.set(GlobalNetworkMode.DIRECT)
        val profile = initDesktopDIForTest(root, preferences)
        try {
            val manager = Injekt.get<DesktopExtensionManager>()
            MockWebServer().use { server ->
                server.start()
                server.enqueue(MockResponse.Builder().body(Buffer().write(bytes)).build())
                val result = manager.installExtension(
                    artifact.copy(downloadUrl = server.url("/artifact.jar").toString()),
                )
                assertInstanceOf(ExtensionInstallState.Installed::class.java, result, result.toString())
            }
            manager.loadAll()
            val installed = manager.installedExtensions.value.single { it.pkgName == PACKAGE }
            assertEquals(
                artifact.sources.map { it.id }.toSet(),
                installed.registeredSources.map { it.sourceId }.toSet(),
            )
            assertEquals(19, installed.registeredSources.size)
            val helper = Injekt.get<DesktopNetworkHelper>()
            val sources = Injekt.get<SourceManager>()
            val browser = Injekt.get<DesktopSourceBrowserEntryRuntime>()
            val host = openSourceBrowserProbeHost(Injekt.get())
            try {
                val navigationCount = host?.state()?.navigations
                val lease = host?.let { helper.sourceSessionApplier.bindProjection(it.projectionPort()) }
                try {
                    installed.registeredSources.forEach { registration ->
                        val id = registration.sourceId
                        val source = assertInstanceOf(HttpSource::class.java, sources.get(id))
                        val target = source.baseUrl.toHttpUrl()
                        val context = assertInstanceOf(
                            SourceBrowserContextResult.Ready::class.java,
                            browser.networkContext(id, source, target),
                        ).context
                        assertFalse(context.isolatedBrowse)
                        assertEquals(setOf(target.host), context.cookieHosts)
                        val name = "mihon_browser_probe"
                        if (host != null) {
                            val (seeded, cleared) = verifyNativeBrowserCookieRoundTrip(
                                host,
                                helper,
                                CookieScope(windowsSiteBrowseId(id), context.cookieHosts),
                                listOf(target),
                                name,
                            ) { source.client.cookieJar.loadForRequest(target).any { it.name == name } }
                            assertTrue(seeded && cleared)
                        }
                        println("$id\t${target.host}\tnative=${host != null}")
                    }
                    assertEquals(navigationCount, host?.state()?.navigations)
                } finally {
                    lease?.close()
                }
            } finally {
                host?.close()
            }
        } finally {
            profile.closeAndJoin()
            Injekt = originalInjekt
        }
    }

    private fun sha256(bytes: ByteArray): String = HexFormat.of().formatHex(
        MessageDigest.getInstance("SHA-256").digest(bytes),
    )

    private companion object {
        const val PACKAGE = "eu.kanade.tachiyomi.extension.all.nhentaicom"
        const val REPOSITORY = "https://raw.githubusercontent.com/keiyoushi/extensions/repo"
        const val SIGNER = "9add655a78e96c4ec7a53ef89dccb557cb5d767489fac5e785d671a5a75d4da2"
        const val SHA256 = "bbc918c8617996bbbb5d95fa7c20e9ce95697878aa0a2044db319f737a2c8275"
    }
}
