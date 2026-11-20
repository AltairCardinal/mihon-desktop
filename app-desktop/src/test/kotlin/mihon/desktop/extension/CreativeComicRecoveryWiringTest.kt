package mihon.desktop.extension

import com.sun.jna.Platform
import com.sun.net.httpserver.HttpServer
import eu.kanade.tachiyomi.network.CookieApplyResult
import eu.kanade.tachiyomi.network.CookieProjectionPort
import eu.kanade.tachiyomi.network.CookieProjectionResult
import eu.kanade.tachiyomi.network.CookieScope
import eu.kanade.tachiyomi.network.CookieSnapshot
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.coroutines.runBlocking
import mihon.desktop.di.inMemoryDesktopPreferenceStore
import mihon.desktop.di.initDesktopDIForTest
import mihon.desktop.network.DesktopCookieProjectionPort
import mihon.desktop.network.webkitCookieProjectionId
import mihon.desktop.network.windowsCookieProjectionId
import mihon.desktop.platform.CredentialBackend
import mihon.desktop.platform.DesktopNetworkHelper
import mihon.domain.extension.model.ExtensionArtifact
import mihon.domain.extension.model.ExtensionSourceDescriptor
import mihon.domain.extension.model.RepositoryIdentity
import mihon.domain.extension.service.ExtensionInstallState
import mihon.domain.sync.security.SyncSecureStore
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.Isolated
import tachiyomi.domain.source.service.SourceManager
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.atomic.AtomicInteger

@Isolated
@Tag("real-source-account")
class CreativeComicRecoveryWiringTest {
    @Test
    fun `profile recovers encrypted CCC materials and publishes a new signed source before opening`(
        @TempDir root: File,
    ) =
        runBlocking<Unit> {
            Sb07RealExtensionFixture.isolatePreferences()
            val originalInjekt = Injekt
            val backend = object : CredentialBackend {
                private val records = mutableMapOf<String, CharArray>()
                override fun load(account: String): CharArray? = records[account]?.copyOf()
                override fun save(account: String, secret: CharArray) {
                    records[account] = secret.copyOf()
                }
                override fun delete(account: String) {
                    records.remove(account)?.fill('\u0000')
                }
            }
            val url = "https://www.creative-comic.tw/".toHttpUrl()
            val operation = "ccc-profile-recovery"
            val tokenKey = CreativeComicBrowserStorage.RECORD_KEY
            val participant = CreativeComicMaterialSettlement.PARTICIPANT_ID
            val received = AtomicInteger()
            val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            server.createContext("/") { exchange ->
                received.incrementAndGet()
                exchange.sendResponseHeaders(204, -1)
                exchange.close()
            }
            server.start()
            val probe = Request.Builder().url("http://127.0.0.1:${server.address.port}/").build()
            try {
                val initial = initDesktopDIForTest(root, inMemoryDesktopPreferenceStore(), credentialBackendFactory = {
                    backend
                })
                try {
                    installSignedFixture(root)
                    val manager = Injekt.get<DesktopExtensionManager>()
                    manager.loadAll()
                    val source = checkNotNull(manager.getSource(CreativeComicBrowserStorage.SOURCE_ID))
                    assertTrue(manager.sourceSessionTrust(source).trusted)
                    val helper = Injekt.get<DesktopNetworkHelper>()
                    val secure = Injekt.get<SyncSecureStore>()
                    val staged = CreativeComicMaterialSettlement(secure)
                    assertTrue(secure.compareAndSet(tokenKey, null, "fixture-old-token"))
                    helper.cookieJar.receiveSetCookie(url, listOf("sid=before; Max-Age=3600; SameSite=Lax; Path=/"))
                    val base = helper.cookieJar.snapshot(CookieScope("ccc-recovery", setOf(url.host)))
                    val web = base.copy(cookies = base.cookies.map { it.copy(value = "after") })
                    helper.sourceSessionApplier.bindProjection(
                        projection(root, CookieProjectionResult.RetryableFailure),
                    )
                        .use {
                            assertInstanceOf(
                                CookieApplyResult.Pending::class.java,
                                helper.sourceSessionApplier.applyWithMaterial(
                                    operation,
                                    base,
                                    web,
                                    participant,
                                    stage = { staged.stage(operation, "fixture-old-token", "fixture-new-token") },
                                ),
                            )
                        }
                    assertEquals("fixture-old-token", secure.read(tokenKey))
                } finally {
                    initial.closeAndJoin()
                }

                val reopened = initDesktopDIForTest(root, inMemoryDesktopPreferenceStore(), credentialBackendFactory = {
                    backend
                })
                try {
                    val manager = Injekt.get<DesktopExtensionManager>()
                    val sources = Injekt.get<SourceManager>()
                    val before = sources.get(CreativeComicBrowserStorage.SOURCE_ID) as HttpSource
                    val oldClient = before.client.newBuilder().proxy(Proxy.NO_PROXY).build()
                    assertThrows(IOException::class.java) { oldClient.newCall(probe).execute().close() }
                    assertEquals(0, received.get())
                    val helper = Injekt.get<DesktopNetworkHelper>()
                    helper.sourceSessionApplier.bindProjection(projection(root, CookieProjectionResult.Applied)).use {
                        val jar = root.resolve("extensions/${CreativeComicBrowserStorage.PACKAGE}.jar")
                        val verified = checkNotNull(readExtensionMeta(jar))
                        writeExtensionMeta(jar, verified.copy(authenticatedSignerSha256 = null))
                        try {
                            assertInstanceOf(
                                CookieApplyResult.Pending::class.java,
                                helper.sourceSessionApplier.recover(),
                            )
                            assertThrows(IOException::class.java) { oldClient.newCall(probe).execute().close() }
                            assertEquals(0, received.get())
                        } finally {
                            writeExtensionMeta(jar, verified)
                        }
                        assertInstanceOf(CookieApplyResult.Applied::class.java, helper.sourceSessionApplier.recover())
                    }
                    val after = sources.get(CreativeComicBrowserStorage.SOURCE_ID) as HttpSource
                    assertNotSame(before, after)
                    assertTrue(manager.sourceSessionTrust(after).trusted)
                    assertEquals("fixture-new-token", Injekt.get<SyncSecureStore>().read(tokenKey))
                    assertEquals("after", helper.cookieJar.get(url).single().value)
                    assertThrows(IOException::class.java) { oldClient.newCall(probe).execute().close() }
                    assertEquals(0, received.get())
                    after.client.newBuilder().proxy(Proxy.NO_PROXY).build().newCall(probe).execute().use {
                        assertEquals(204, it.code)
                    }
                    assertEquals(1, received.get())
                } finally {
                    reopened.closeAndJoin()
                }
            } finally {
                server.stop(0)
                Injekt = originalInjekt
            }
        }

    private suspend fun installSignedFixture(root: File) {
        val sourceId = CreativeComicBrowserStorage.SOURCE_ID
        val packageName = CreativeComicBrowserStorage.PACKAGE
        val fixture = Sb07RealExtensionFixture.artifact("creativecomic")
        DesktopExtensionManager(
            loader = DesktopExtensionLoader(root.resolve("extensions")),
            artifactProvider = { _, destination -> fixture.copyTo(destination, overwrite = true) },
        ).use { manager ->
            val artifact = ExtensionArtifact(
                name = "CCC",
                packageName = packageName,
                versionCode = 106004L,
                versionName = "1.6.4",
                language = "zh",
                isNsfw = false,
                sources = listOf(ExtensionSourceDescriptor(sourceId, "zh", "CCC", "https://www.creative-comic.tw")),
                repository = RepositoryIdentity("https://fixture.invalid/repo", "CCC", Sb07RealExtensionFixture.SIGNER),
                downloadUrl = "https://fixture.invalid/ccc.jar",
                iconUrl = "",
                declaredSha256 = "076e6e8ad393ca675baa7b8a797e3dfcedb15e11db21fa3f20f87b889f2f1976",
            )
            assertInstanceOf(ExtensionInstallState.Installed::class.java, manager.installExtension(artifact))
        }
    }

    private fun projection(root: File, result: CookieProjectionResult): DesktopCookieProjectionPort =
        object : DesktopCookieProjectionPort {
            override val id = if (Platform.isMac()) {
                webkitCookieProjectionId(root)
            } else {
                windowsCookieProjectionId(root.resolve("source-browser/webview2"))
            }

            override suspend fun replaceScope(operationId: String, target: CookieSnapshot) = result

            override fun withLease(isCurrent: () -> Boolean): CookieProjectionPort {
                val projectionId = id
                return object : CookieProjectionPort {
                    override val id = projectionId
                    override suspend fun replaceScope(operationId: String, target: CookieSnapshot) =
                        if (isCurrent()) result else CookieProjectionResult.RetryableFailure
                }
            }
        }
}
