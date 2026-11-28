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
import mihon.data.sync.session.CreativeComicAccountProof
import mihon.desktop.di.inMemoryDesktopPreferenceStore
import mihon.desktop.di.initDesktopDIForTest
import mihon.desktop.network.DesktopCookieProjectionPort
import mihon.desktop.network.DesktopSourceBrowserEntryRuntime
import mihon.desktop.network.SourceBrowserContextResult
import mihon.desktop.network.SourceBrowserOpenException
import mihon.desktop.network.SourceBrowserOpenFailure
import mihon.desktop.network.SourceBrowserRoute
import mihon.desktop.network.webkitCookieProjectionId
import mihon.desktop.network.windowsCookieProjectionId
import mihon.desktop.platform.CredentialBackend
import mihon.desktop.platform.DesktopNetworkHelper
import mihon.desktop.platform.DesktopPlatformPaths
import mihon.desktop.platform.browser.CreativeComicBrowserCapture
import mihon.desktop.platform.browser.DesktopSourceBrowserController
import mihon.desktop.platform.browser.DesktopSourceBrowserFailure
import mihon.desktop.platform.browser.prepareCreativeComicMaterial
import mihon.desktop.settings.DesktopAppPreferences
import mihon.desktop.settings.DohProvider
import mihon.desktop.settings.GlobalNetworkMode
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
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.Isolated
import tachiyomi.domain.source.service.SourceManager
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger

@Isolated
@Tag("real-source-account")
class CreativeComicRecoveryWiringTest {
    @Test
    fun `confirmed local clear is dispatched before the ordinary browser route`(@TempDir root: File) =
        runBlocking<Unit> {
            Sb07RealExtensionFixture.isolatePreferences()
            val previous = Injekt
            val preferences = inMemoryDesktopPreferenceStore()
            DesktopAppPreferences(preferences).dohProvider.set(DohProvider.CLOUDFLARE)
            val backend = testCredentials()
            val context = initDesktopDIForTest(root, preferences, credentialBackendFactory = { backend })
            try {
                installSignedCreativeComicFixture(root)
                val manager = Injekt.get<DesktopExtensionManager>().also { it.loadAll() }
                val paths = Injekt.get<DesktopPlatformPaths>()
                val helper = Injekt.get<DesktopNetworkHelper>()
                val sources = Injekt.get<SourceManager>()
                val scope = CreativeComicSessionRuntime.CLEAR_SCOPE
                val participant = CreativeComicSessionRuntime.CLEAR_PARTICIPANT_ID
                val runtime = Injekt.get<CreativeComicSessionRuntime>()
                val sourceId = CreativeComicBrowserStorage.SOURCE_ID
                val source = checkNotNull(sources.get(sourceId)) as HttpSource
                val url = CreativeComicBrowserStorage.BROWSER_ORIGIN
                assertInstanceOf(
                    SourceBrowserContextResult.Unsupported::class.java,
                    helper.browserNetworkContext(sourceId, source.client, source.headers, url),
                )
                val base = helper.cookieJar.snapshot(scope)
                val applier = helper.sourceSessionApplier
                applier.bindProjection(creativeComicTestProjection(root, CookieProjectionResult.RetryableFailure)).use {
                    applier.bindMaterialParticipant(participant) { _, _ -> error("Projection has not finished") }.use {
                        assertInstanceOf(
                            CookieApplyResult.Pending::class.java,
                            applier.clearWithMaterial(
                                "clear-before-browser-route",
                                scope,
                                base.revision,
                                base.epoch,
                                emptySet(),
                                participant,
                                stage = { runtime.stageClear("clear-before-browser-route") },
                                tryClaim = { true },
                            ),
                        )
                    }
                }
                val controller = DesktopSourceBrowserController(
                    paths,
                    helper,
                    creativeComicRegistration = manager::creativeComicSessionRevision,
                )
                try {
                    val entry = DesktopSourceBrowserEntryRuntime(
                        controller,
                        sources,
                        helper,
                        manager::creativeComicSessionRevision,
                    )
                    val result = entry.open(sourceId, source, url.toString())
                    val failed = assertInstanceOf(SourceBrowserOpenException::class.java, result.exceptionOrNull())
                    assertEquals(SourceBrowserOpenFailure.Unavailable, failed.reason)
                    assertEquals(DesktopSourceBrowserFailure.NativeApplyPending, controller.feedback.value)
                    assertTrue(applier.isMaterialRecoveryPending(participant))
                } finally {
                    controller.closeAndJoin()
                }
            } finally {
                context.closeAndJoin()
                Injekt = previous
            }
        }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `the registered fixed artifact admits its managed browser route`(@TempDir root: File) =
        runBlocking<Unit> {
            Sb07RealExtensionFixture.isolatePreferences()
            val originalInjekt = Injekt
            val preferences = inMemoryDesktopPreferenceStore()
            DesktopAppPreferences(preferences).globalNetworkMode.set(GlobalNetworkMode.DIRECT)
            val credentials = testCredentials()
            val profile = initDesktopDIForTest(root, preferences, credentialBackendFactory = { credentials })
            try {
                installSignedCreativeComicFixture(root)
                Injekt.get<DesktopExtensionManager>().loadAll()
                val sourceId = CreativeComicBrowserStorage.SOURCE_ID
                val target = "https://www.creative-comic.tw/".toHttpUrl()
                val source = Injekt.get<SourceManager>().get(sourceId) as HttpSource
                val browser = Injekt.get<DesktopSourceBrowserEntryRuntime>()
                val result = assertInstanceOf(
                    SourceBrowserContextResult.Ready::class.java,
                    browser.networkContext(sourceId, source, target),
                )
                assertEquals(SourceBrowserRoute.Direct, result.context.route)
                assertEquals(setOf(target), result.context.allowedOrigins)
                val helper = Injekt.get<DesktopNetworkHelper>()
                val secure = Injekt.get<SyncSecureStore>()
                helper.cookieJar.receiveSetCookie(target, listOf("sid=unchanged; Max-Age=3600; SameSite=Lax; Path=/"))
                val base = helper.cookieJar.snapshot(CookieScope("ccc-browser-return", setOf(target.host)))
                val expiry = System.currentTimeMillis() / 1_000 + 3_600
                val jwt = Base64.getUrlEncoder().withoutPadding().encodeToString("""{"exp":$expiry}""".toByteArray())
                val token = "fixture.$jwt.synthetic"
                val manager = Injekt.get<DesktopExtensionManager>()
                val revision = manager.creativeComicSessionRevision(source)
                Sb07LoopbackTransport(setOf("api.creative-comic.tw")) {
                    Sb07LoopbackTransport.Response(body = """{"data":{"id":17}}""")
                }.use { transport ->
                    val proofClient = transport.client(helper.client)
                    var documentCurrent = true
                    suspend fun prepare(snapshot: CookieSnapshot = base) = prepareCreativeComicMaterial(
                        secure,
                        base,
                        snapshot,
                        current = { manager.creativeComicSessionRevision(source) == revision },
                        currentCookies = { helper.cookieJar.snapshot(base.scope) },
                        browserCookies = { base },
                        captureToken = { CreativeComicBrowserCapture(token) { guard -> documentCurrent && guard() } },
                        verifyAccount = {
                            CreativeComicAccountProof().verify(proofClient, it, result.context.userAgent)
                        },
                        reject = { error(it.name) },
                    )
                    val changed = runCatching { prepare(base.copy(cookies = emptyList())) }
                    assertEquals("CookiesRejected", changed.exceptionOrNull()?.message)
                    assertTrue(transport.requests.isEmpty())
                    val applier = helper.sourceSessionApplier
                    applier.bindProjection(creativeComicTestProjection(root, CookieProjectionResult.Applied)).use {
                        assertEquals(CookieApplyResult.Cancelled, prepare().apply(applier) { false })
                        assertEquals(null, secure.read(CreativeComicMaterialSettlement.STAGING_KEY))
                        val oldDocument = prepare()
                        documentCurrent = false
                        assertEquals(CookieApplyResult.StorageFailure, oldDocument.apply(applier) { true })
                        assertEquals(null, secure.read(CreativeComicBrowserStorage.RECORD_KEY))
                        documentCurrent = true
                        assertInstanceOf(CookieApplyResult.Applied::class.java, prepare().apply(applier) { true })
                    }
                    assertEquals(listOf("/member", "/member", "/member"), transport.requests.map { it.path })
                    assertEquals(token, secure.read(CreativeComicBrowserStorage.RECORD_KEY))
                    assertEquals("unchanged", helper.cookieJar.get(target).single().value)
                    assertNotSame(source, manager.getSource(sourceId))
                }
            } finally {
                profile.closeAndJoin()
                Injekt = originalInjekt
            }
        }

    @Test
    fun `profile recovers encrypted CCC materials and publishes a new signed source before opening`(
        @TempDir root: File,
    ) =
        runBlocking<Unit> {
            Sb07RealExtensionFixture.isolatePreferences()
            val originalInjekt = Injekt
            val backend = testCredentials()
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
                    installSignedCreativeComicFixture(root)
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
                        creativeComicTestProjection(root, CookieProjectionResult.RetryableFailure),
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
                    helper.sourceSessionApplier.bindProjection(
                        creativeComicTestProjection(root, CookieProjectionResult.Applied),
                    ).use {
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

    private fun testCredentials(): CredentialBackend = object : CredentialBackend {
        private val records = mutableMapOf<String, CharArray>()
        override fun load(account: String): CharArray? = records[account]?.copyOf()
        override fun save(account: String, secret: CharArray) {
            records[account] = secret.copyOf()
        }
        override fun delete(account: String) {
            records.remove(account)?.fill('\u0000')
        }
    }
}

internal suspend fun installSignedCreativeComicFixture(root: File) {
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

internal fun creativeComicTestProjection(root: File, result: CookieProjectionResult): DesktopCookieProjectionPort =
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
