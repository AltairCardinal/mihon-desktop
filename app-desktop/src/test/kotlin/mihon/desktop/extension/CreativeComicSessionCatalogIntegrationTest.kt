package mihon.desktop.extension

import eu.kanade.tachiyomi.source.CatalogueSource
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.coroutines.runBlocking
import mihon.data.sync.session.SourceSessionPlatformAdapter
import mihon.desktop.di.initDesktopDIForTest
import mihon.desktop.platform.CredentialBackend
import mihon.desktop.settings.DesktopAppPreferences
import mihon.desktop.settings.GlobalNetworkMode
import mihon.domain.extension.model.ExtensionArtifact
import mihon.domain.extension.model.ExtensionSourceDescriptor
import mihon.domain.extension.model.RepositoryIdentity
import mihon.domain.extension.service.ExtensionInstallState
import mihon.domain.sync.session.SourceSessionMaterialKind
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.Response
import okio.Buffer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.Isolated
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.security.MessageDigest
import java.util.jar.JarEntry
import java.util.jar.JarFile
import java.util.jar.JarOutputStream

@Isolated
@Tag("real-source-account")
@EnabledOnOs(OS.WINDOWS)
class CreativeComicSessionCatalogIntegrationTest {
    @Test
    fun `production DI declares only the fixed signed CCC access token group`(@TempDir root: File) =
        runBlocking<Unit> {
            withProfile(root) { manager, adapter ->
                assertInstanceOf(
                    ExtensionInstallState.Installed::class.java,
                    install(manager, Sb07RealExtensionFixture.artifact("creativecomic")),
                )
                val source = checkNotNull(manager.getSource(SOURCE_ID))
                assertTrue(manager.sourceSessionTrust(source).trusted)
                val candidate = adapter.candidates("ccc-offline-fixture", 1)
                    .single { it.scope.source.sourceId == SOURCE_ID }
                assertTrue(candidate.adapterSupported, "Fixed signed CCC must have a production token adapter")
                assertEquals(1, candidate.materials.size)
                val declared = candidate.materials.single()
                assertEquals(SourceSessionMaterialKind.ACCESS_TOKEN, declared.kind)
                assertEquals("accessToken", declared.key)
                assertEquals("https://www.creative-comic.tw:443", declared.origin)
                assertTrue(declared.declared && declared.accountValidated && declared.expiryValidated)
                assertEquals(
                    mapOf("https://www.creative-comic.tw:443" to setOf("accessToken")),
                    candidate.declaration.declaredStorage,
                )
                assertFalse(candidate.materials.any { it.kind == SourceSessionMaterialKind.REFRESH_TOKEN })
            }
        }

    @Test
    fun `unsigned changes to a fixed CCC archive cannot acquire its session adapter`(@TempDir root: File) =
        runBlocking<Unit> {
            val fixed = Sb07RealExtensionFixture.artifact("creativecomic")
            val modified = root.resolve("unsigned-ccc.jar")
            JarFile(fixed).use { input ->
                JarOutputStream(modified.outputStream()).use { output ->
                    for (entry in input.entries().asSequence().filterNot { it.isDirectory }) {
                        output.putNextEntry(JarEntry(entry.name))
                        input.getInputStream(entry).use { it.copyTo(output) }
                        output.closeEntry()
                    }
                    output.putNextEntry(JarEntry("fixture-unsigned-payload"))
                    output.write("public-offline-fixture".encodeToByteArray())
                    output.closeEntry()
                }
            }
            withProfile(root.resolve("profile")) { manager, adapter ->
                assertInstanceOf(ExtensionInstallState.Failed::class.java, install(manager, modified))
                assertTrue(manager.getInstalledSources().none { it.id == SOURCE_ID })
                assertNoCccTokenAdapter(adapter)
            }
        }

    @Test
    fun `an ordinary source claiming CCC identity has no token declaration`(@TempDir root: File) = runBlocking<Unit> {
        withProfile(root, listOf(OrdinaryClaimedCccSource())) { _, adapter ->
            assertNoCccTokenAdapter(adapter)
        }
    }

    private fun assertNoCccTokenAdapter(adapter: SourceSessionPlatformAdapter) {
        assertFalse(
            adapter.candidates("ccc-offline-fixture", 1).any { candidate ->
                candidate.scope.source.sourceId == SOURCE_ID && candidate.adapterSupported &&
                    candidate.materials.any { it.kind == SourceSessionMaterialKind.ACCESS_TOKEN }
            },
        )
    }

    private suspend fun install(manager: DesktopExtensionManager, archive: File): ExtensionInstallState =
        MockWebServer().use { fixture ->
            fixture.enqueue(MockResponse.Builder().body(Buffer().write(archive.readBytes())).build())
            fixture.start()
            manager.installExtension(
                ExtensionArtifact(
                    name = "CCC",
                    packageName = PACKAGE,
                    versionCode = 106004L,
                    versionName = "1.6.4",
                    language = "zh",
                    isNsfw = false,
                    sources = listOf(
                        ExtensionSourceDescriptor(SOURCE_ID, "zh", "CCC", "https://www.creative-comic.tw"),
                    ),
                    repository = RepositoryIdentity(
                        "https://fixture.invalid/repo", "CCC", CreativeComicBrowserStorage.SIGNER,
                    ),
                    downloadUrl = fixture.url("/ccc.jar").toString(),
                    iconUrl = "",
                    declaredSha256 = MessageDigest.getInstance("SHA-256").digest(archive.readBytes())
                        .joinToString("") { "%02x".format(it) },
                ),
            )
        }

    private suspend fun withProfile(
        directory: File,
        builtInSources: List<CatalogueSource> = emptyList(),
        action: suspend (DesktopExtensionManager, SourceSessionPlatformAdapter) -> Unit,
    ) {
        Sb07RealExtensionFixture.isolatePreferences()
        val previous = Injekt
        IsolatedDesktopPreferenceStore.create().use { preferences ->
            DesktopAppPreferences(preferences.store).globalNetworkMode.set(GlobalNetworkMode.DIRECT)
            val values = mutableMapOf<String, CharArray>()
            val credentials = object : CredentialBackend {
                override fun save(account: String, secret: CharArray) {
                    values.put(account, secret.copyOf())?.fill(' ')
                }

                override fun load(account: String) = values[account]?.copyOf()

                override fun delete(account: String) {
                    values.remove(account)?.fill(' ')
                }
            }
            val profile = initDesktopDIForTest(
                directory,
                preferences.store,
                credentialBackendFactory = { credentials },
                builtInSources = builtInSources,
            )
            try {
                val manager = Injekt.get<DesktopExtensionManager>()
                manager.awaitInitialized()
                action(manager, Injekt.get())
            } finally {
                profile.closeAndJoin()
                Injekt = previous
                values.values.forEach { it.fill(' ') }
                values.clear()
            }
        }
    }

    private class OrdinaryClaimedCccSource : HttpSource() {
        override val id = SOURCE_ID
        override val name = "Ordinary source"
        override val lang = "zh"
        override val supportsLatest = false
        override val baseUrl = "https://www.creative-comic.tw"
        override fun chapterPageParse(response: Response): SChapter = error("Offline catalog fixture never reads pages")
    }

    private companion object {
        const val PACKAGE = CreativeComicBrowserStorage.PACKAGE
        const val SOURCE_ID = CreativeComicBrowserStorage.SOURCE_ID
    }
}
