package mihon.desktop.extension

import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.source.CatalogueSource
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import mihon.desktop.di.initDesktopDIForTest
import mihon.desktop.platform.CredentialBackend
import mihon.desktop.sync.DesktopSyncSecureStore
import mihon.domain.extension.model.ExtensionArtifact
import mihon.domain.extension.model.ExtensionSourceDescriptor
import mihon.domain.extension.model.RepositoryIdentity
import mihon.domain.extension.service.ExtensionInstallState
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.jupiter.api.Assertions.assertAll
import org.junit.jupiter.api.Assertions.assertDoesNotThrow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.Isolated
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import tachiyomi.core.common.preference.DesktopPreferenceStore
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.jar.Attributes
import java.util.jar.JarEntry
import java.util.jar.JarFile
import java.util.jar.JarOutputStream
import java.util.jar.Manifest
import java.util.prefs.Preferences
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

@Isolated
@Tag("real-source-account")
class Sb07RealExtensionLoadingTest {
    @Test
    fun `production client reaches the original source TLS host through the physical fixture`(
        @TempDir directory: File,
    ) = runBlocking<Unit> {
        Sb07RealExtensionFixture.isolatePreferences()
        val previous = Injekt
        val context = initDesktopDIForTest(File(directory, "profile"), DesktopPreferenceStore())
        try {
            val production = Injekt.get<NetworkHelper>().client
            val plain = OkHttpClient()
            Sb07LoopbackTransport(setOf("picaapi.picacomic.com", "account-fixture.invalid")) {
                Sb07LoopbackTransport.Response(body = "fixture physical production client")
            }.use { transport ->
                val client = transport.client(production)
                try {
                    println(
                        "SB07 TLS production protocols=${production.protocols}, specs=${production.connectionSpecs}",
                    )
                    println("SB07 TLS plain protocols=${plain.protocols}, specs=${plain.connectionSpecs}")
                    println("SB07 TLS fixture proxy=${client.proxy?.type()}, leafSans=${transport.leafSans}")
                    assertAll(
                        listOf("account-fixture.invalid", "picaapi.picacomic.com").map { host ->
                            org.junit.jupiter.api.function.Executable {
                                assertDoesNotThrow({
                                    client.newCall(Request.Builder().url("https://$host/fixture").build())
                                        .execute().use { response ->
                                            assertEquals(200, response.code)
                                            assertEquals("fixture physical production client", response.body.string())
                                        }
                                }, "Physical production client host $host")
                            }
                        },
                    )
                } finally {
                    client.connectionPool.evictAll()
                }
            }
        } finally {
            context.closeAndJoin()
            Injekt = previous
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["hanabimanga", "zaimanhua", "tongli", "jinmantiantang", "picacomic", "noyacg"])
    fun `fixed paired artifacts authenticate and construct original source code`(
        slug: String,
        @TempDir directory: File,
    ) = checkPairedArtifacts(slug, directory)

    @Test
    fun `CCC official paired artifacts authenticate and load the original source`(@TempDir directory: File) =
        checkPairedArtifacts("creativecomic", directory, expectedSourceId = 8_346_821_279_138_091_413L)

    @Test
    fun `CCC signed installation reaches the original directory endpoint`(
        @TempDir directory: File,
    ) =
        runBlocking<Unit> {
            Sb07RealExtensionFixture.isolatePreferences()
            val previous = Injekt
            val context = initDesktopDIForTest(File(directory, "profile"), DesktopPreferenceStore())
            try {
                val base = Injekt.get<NetworkHelper>().client
                val blockedRequest = AtomicReference<Pair<CountDownLatch, CountDownLatch>?>()
                Sb07LoopbackTransport(setOf("api.creative-comic.tw"), { request ->
                    blockedRequest.getAndSet(null)?.let { (entered, release) ->
                        entered.countDown()
                        check(release.await(5, TimeUnit.SECONDS)) { "Fixture request was not released" }
                    }
                    creativeComicResponse(request)
                }).use { transport ->
                    val client = transport.client(base)
                    Sb07RealExtensionFixture.bindNetworkClient(client)
                    val fixture = Sb07RealExtensionFixture.artifact("creativecomic")
                    val records = mutableMapOf<String, CharArray>()
                    val secure = DesktopSyncSecureStore(
                        File(directory, "ccc-secrets"),
                        object : CredentialBackend {
                            override fun load(account: String): CharArray? = records[account]?.copyOf()
                            override fun save(account: String, secret: CharArray) {
                                records[account] = secret.copyOf()
                            }

                            override fun delete(account: String) {
                                records.remove(account)
                            }
                        },
                    )
                    val requestGate = CreativeComicRequestGate()
                    DesktopExtensionManager(
                        loader = DesktopExtensionLoader(
                            File(directory, "extension"),
                            creativeComicRequestGate = requestGate,
                        ) {
                            secure.read(CreativeComicBrowserStorage.RECORD_KEY)
                        },
                        artifactProvider = { _, destination -> fixture.copyTo(destination, overwrite = true) },
                    ).use { manager ->
                        val sourceId = 8_346_821_279_138_091_413L
                        val origin = "https://www.creative-comic.tw"
                        val artifact = ExtensionArtifact(
                            name = "CCC",
                            packageName = "eu.kanade.tachiyomi.extension.zh.creativecomic",
                            versionCode = 106004L,
                            versionName = "1.6.4",
                            language = "zh",
                            isNsfw = false,
                            sources = listOf(ExtensionSourceDescriptor(sourceId, "zh", "CCC", origin)),
                            repository = RepositoryIdentity(
                                "https://fixture.invalid/repo",
                                "CCC",
                                Sb07RealExtensionFixture.SIGNER,
                            ),
                            downloadUrl = "https://fixture.invalid/ccc.jar",
                            iconUrl = "",
                            declaredSha256 = "076e6e8ad393ca675baa7b8a797e3dfcedb15e11db21fa3f20f87b889f2f1976",
                        )
                        assertInstanceOf(
                            ExtensionInstallState.Installed::class.java,
                            manager.installExtension(artifact),
                        )
                        val source = requireNotNull(manager.getSource(sourceId))
                        assertTrue(manager.sourceSessionTrust(source).trusted)
                        val request = runCatching { source.getPopularManga(1) }
                        assertEquals(
                            listOf("/book?page=1&rows_per_page=24&sort_by=like_count&class=2"),
                            transport.requests.map { it.path },
                        ) {
                            request.exceptionOrNull()?.stackTraceToString().orEmpty()
                        }
                        assertTrue(request.getOrThrow().mangas.isEmpty())
                        assertEquals(null, transport.requests.last().headers["Authorization"])

                        val expiresAt = System.currentTimeMillis() / 1000 + 3600
                        val claims = Base64.getEncoder().withoutPadding().encodeToString(
                            """{"exp":$expiresAt}""".encodeToByteArray(),
                        )
                        val token = "fixture.$claims.synthetic"
                        assertTrue(secure.compareAndSet(CreativeComicBrowserStorage.RECORD_KEY, null, token))
                        source.getPopularManga(1)
                        assertEquals(null, transport.requests.last().headers["Authorization"])

                        manager.loadAll()
                        val refreshed = requireNotNull(manager.getSource(sourceId))
                        assertNotSame(source, refreshed)
                        refreshed.getPopularManga(1)
                        assertEquals("Bearer $token", transport.requests.last().headers["Authorization"])
                        val page = Page(0, "fixture-page")
                        val imageUrl = "https://storage.googleapis.com/ccc-www/fs/chapter_content/encrypt/" +
                            "fixture-page/2#fixture-page-key"
                        assertEquals(imageUrl, resolveSourceImageUrl(refreshed as CatalogueSource, page))
                        val staleClient = (refreshed as HttpSource).client
                        val staleRequest = Request.Builder()
                            .url(
                                "https://api.creative-comic.tw/book?page=1&rows_per_page=24&sort_by=like_count&class=2",
                            )
                            .header("Authorization", "Bearer $token")
                            .build()
                        staleClient.newCall(staleRequest).execute().use { assertEquals(200, it.code) }
                        assertEquals("Bearer $token", transport.requests.last().headers["Authorization"])

                        staleClient.newCall(staleRequest).execute().use { response ->
                            assertEquals(200, response.code)
                            assertFalse(
                                requestGate.closeAndAwait(10),
                                "Response headers must not release the body lease",
                            )
                            val beforeDenied = transport.requests.size
                            assertInstanceOf(
                                IOException::class.java,
                                runCatching { staleClient.newCall(staleRequest).execute().close() }.exceptionOrNull(),
                            )
                            assertEquals(beforeDenied, transport.requests.size)
                            client.newCall(staleRequest).execute().use { assertEquals(200, it.code) }
                            response.body.string()
                            assertTrue(requestGate.closeAndAwait(500))
                            assertTrue(requestGate.reopen())
                        }

                        val entered = CountDownLatch(1)
                        val release = CountDownLatch(1)
                        blockedRequest.set(entered to release)
                        val inFlight = async(Dispatchers.IO) {
                            staleClient.newCall(staleRequest).execute().use { it.body.string() }
                        }
                        try {
                            assertTrue(entered.await(5, TimeUnit.SECONDS), "The original source must reach real HTTP")
                            assertFalse(requestGate.closeAndAwait(10), "An original proceed still owns its lease")
                            val beforeDenied = transport.requests.size
                            assertInstanceOf(
                                IOException::class.java,
                                runCatching { staleClient.newCall(staleRequest).execute().close() }.exceptionOrNull(),
                            )
                            assertEquals(beforeDenied, transport.requests.size)
                        } finally {
                            release.countDown()
                        }
                        inFlight.await()
                        assertTrue(requestGate.closeAndAwait(500))
                        assertTrue(requestGate.reopen())

                        val updated = "updated.$claims.synthetic"
                        assertTrue(secure.compareAndSet(CreativeComicBrowserStorage.RECORD_KEY, token, updated))
                        manager.loadAll()
                        val replaced = requireNotNull(manager.getSource(sourceId)) as CatalogueSource
                        assertNotSame(refreshed, replaced)
                        assertEquals(imageUrl, resolveSourceImageUrl(replaced, page))
                        assertEquals("Bearer $updated", transport.requests.last().headers["Authorization"])
                        val received = transport.requests.size
                        assertInstanceOf(
                            IllegalStateException::class.java,
                            runCatching { refreshed.getPopularManga(1) }.exceptionOrNull(),
                        )
                        val stalePage = runCatching { resolveSourceImageUrl(refreshed, page) }
                        val staleHttp = runCatching { staleClient.newCall(staleRequest).execute().close() }
                        assertAll(
                            { assertInstanceOf(IllegalStateException::class.java, stalePage.exceptionOrNull()) },
                            { assertInstanceOf(IOException::class.java, staleHttp.exceptionOrNull()) },
                            { assertEquals(received, transport.requests.size) },
                        )
                        assertInstanceOf(
                            IllegalStateException::class.java,
                            runCatching {
                                CreativeComicBrowserStorage.read("$origin/", "accessToken", replaced)
                            }.exceptionOrNull(),
                        )
                        assertEquals(received, transport.requests.size)
                        val installed = File(directory, "extension/${artifact.packageName}.jar")
                        assertTrue(CreativeComicJvmCompatibility.resolve(installed) != null)
                        val modified = File(directory, "modified-ccc.jar")
                        val manifest = Manifest().apply {
                            mainAttributes[Attributes.Name.MANIFEST_VERSION] = "1.0"
                            mainAttributes[Attributes.Name.CLASS_PATH] = "unused-fixture.jar"
                        }
                        JarFile(installed).use { jar ->
                            JarOutputStream(modified.outputStream(), manifest).use { output ->
                                jar.entries().asSequence().forEach { entry ->
                                    output.putNextEntry(JarEntry(entry.name))
                                    jar.getInputStream(entry).use { it.copyTo(output) }
                                    output.closeEntry()
                                }
                            }
                        }
                        assertNull(CreativeComicJvmCompatibility.resolve(modified))
                    }
                    client.connectionPool.evictAll()
                }
            } finally {
                context.closeAndJoin()
                Injekt = previous
            }
        }

    private fun creativeComicResponse(request: Sb07LoopbackTransport.Request): Sb07LoopbackTransport.Response {
        if (request.path.startsWith("/book?")) {
            return Sb07LoopbackTransport.Response(body = """{"data":{"total":0,"data":[]}}""")
        }
        check(request.path == "/book/chapter/image/fixture-page")
        val bearer = checkNotNull(request.headers["Authorization"])
        check(bearer.startsWith("Bearer "))
        val token = bearer.removePrefix("Bearer ")
        val key = MessageDigest.getInstance("SHA-512").digest(token.encodeToByteArray()).copyOfRange(0, 32)
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(key.copyOfRange(15, 31)))
        val encrypted = Base64.getEncoder().encodeToString(cipher.doFinal("fixture-page-key".encodeToByteArray()))
        return Sb07LoopbackTransport.Response(body = """{"data":{"key":"$encrypted"}}""")
    }

    private fun checkPairedArtifacts(
        slug: String,
        directory: File,
        expectedSourceId: Long? = null,
    ) = runBlocking<Unit> {
        Sb07RealExtensionFixture.isolatePreferences()
        assertEquals("mihon.desktop.platform.IsolatedDesktopPreferences", Preferences.userRoot().javaClass.name)
        listOf("apk", "jar").forEach { kind ->
            DefaultDesktopArtifactAuthenticator.authenticate(
                Sb07RealExtensionFixture.artifact(slug, kind),
                Sb07RealExtensionFixture.SIGNER,
                isApk = kind == "apk",
            )
        }
        val previous = Injekt
        val context = initDesktopDIForTest(File(directory, "profile"), DesktopPreferenceStore())
        try {
            Sb07RealExtensionFixture.bindNetworkClient(
                Injekt.get<NetworkHelper>().client.newBuilder().addInterceptor {
                    error("Fixture construction must not access any network")
                }.build(),
            )
            val loaded = Sb07RealExtensionFixture.load(slug, File(directory, "extension"))
            try {
                if (expectedSourceId != null) {
                    assertEquals(listOf(expectedSourceId), loaded.map { it.source.id })
                }
                loaded.forEach { extension ->
                    assertNotSame(javaClass.classLoader, extension.source.javaClass.classLoader)
                    assertTrue(extension.source.id != 0L)
                    assertTrue(extension.source.name.isNotBlank())
                }
            } finally {
                loaded.map { it.classLoader }.distinct().filterIsInstance<AutoCloseable>().forEach { it.close() }
            }
        } finally {
            context.closeAndJoin()
            Injekt = previous
        }
    }
}
