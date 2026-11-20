package mihon.desktop.network

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.window.launchApplication
import com.sun.jna.Platform
import eu.kanade.tachiyomi.core.security.SecurityPreferences
import eu.kanade.tachiyomi.network.CookieCommitResult
import eu.kanade.tachiyomi.network.CookiePartitionKnowledge
import eu.kanade.tachiyomi.network.CookieScope
import eu.kanade.tachiyomi.network.DesktopCookieJar
import eu.kanade.tachiyomi.network.SessionCookie
import eu.kanade.tachiyomi.network.SessionCookieSameSite
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mihon.desktop.DesktopUiDependencies
import mihon.desktop.LocalDesktopUiDependencies
import mihon.desktop.di.inMemoryDesktopPreferenceStore
import mihon.desktop.di.initDesktopDIForTest
import mihon.desktop.platform.DesktopNetworkHelper
import mihon.desktop.platform.browser.DesktopSourceBrowserController
import mihon.desktop.platform.browser.DesktopSourceBrowserPurpose
import mihon.desktop.security.DesktopAppLock
import mihon.desktop.settings.DesktopAppPreferences
import mihon.desktop.ui.browse.DesktopSourceLoginController
import mihon.desktop.ui.browse.DesktopSourceRecoveryIntent
import mihon.desktop.ui.browse.SourceBrowseQueryCoordinator
import mihon.desktop.ui.browser.DesktopSourceBrowserRuntimeHost
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.Isolated
import tachiyomi.domain.source.service.SourceLoginState
import tachiyomi.domain.source.service.SourceMangaSearchService
import tachiyomi.domain.source.service.SourceQuery
import tachiyomi.domain.source.service.SourceQueryState
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.net.InetSocketAddress
import java.net.Proxy
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

@Tag("native-window")
@Isolated
class MacSourceBrowserNativeTest {
    @Test
    fun `cancel and clear close the browser without retaining an unwanted login`(@TempDir root: File) = runBlocking {
        assumeTrue(Platform.isMac())
        val fixture = MacLoginFixture.start(root)
        try {
            verifyReturn(root, fixture)
        } catch (failure: Throwable) {
            throw AssertionError("Mac browser fixture events: ${fixture.events()}", failure)
        } finally {
            fixture.close()
        }
    }

    private suspend fun verifyReturn(root: File, fixture: MacLoginFixture) {
        val owner = initDesktopDIForTest(root.resolve("di"), inMemoryDesktopPreferenceStore())
        val controller = Injekt.get<DesktopSourceBrowserController>()
        val helper = Injekt.get<DesktopNetworkHelper>()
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
            val base = "https://mihon-source-browser-fixture.local:${fixture.originPort}/".toHttpUrl()
            val unrelated = "https://unrelated-source-fixture.local/".toHttpUrl()
            helper.cookieJar.receiveSetCookie(unrelated, listOf("sid=unrelated; Path=/; SameSite=Strict"))
            val cookieScope = CookieScope("mac-expiry-fixture", setOf(base.host))
            val initial = helper.cookieJar.snapshot(cookieScope)
            val expiry = (System.currentTimeMillis() / 1000 + 3600) * 1000 + 731
            val theme = SessionCookie(
                name = "theme",
                value = "dark",
                canonicalDomain = base.host,
                hostOnly = true,
                path = "/",
                expiresAt = expiry,
                secure = false,
                httpOnly = false,
                sameSite = SessionCookieSameSite.LAX,
                partitionKnowledge = CookiePartitionKnowledge.UNPARTITIONED,
            )
            val secureTheme = theme.copy(name = "secure-theme", secure = true)
            val seeded = helper.cookieJar.reconcile(initial, initial.copy(cookies = listOf(theme, secureTheme)))
            assertTrue(seeded is CookieCommitResult.Committed)
            val protected = Request.Builder().url(checkNotNull(base.resolve("/protected"))).build()
            val client = helper.client.newBuilder()
                .proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", fixture.proxyPort)))
                .sslSocketFactory(fixture.context.socketFactory, fixture.trustManager)
                .build()
            fun protectedStatus() = client.newCall(protected).execute().use { it.code }

            val source = object : Source {
                override val id = 301L
                override val name = "Mac browser fixture"
            }
            val network = SourceBrowserNetworkContext(
                "Mihon Mac browser fixture",
                Headers.headersOf(),
                setOf(base),
                SourceBrowserRoute.HttpProxy("127.0.0.1", fixture.proxyPort),
            )
            suspend fun openAndObserve(path: String, remoteEvent: String) {
                val count = fixture.eventCount(remoteEvent)
                val opened = controller.open(source.id, source, checkNotNull(base.resolve(path)), network)
                val failure = opened.exceptionOrNull() as? SourceBrowserOpenException
                assertTrue(opened.isSuccess, "Native source browser open failed (${failure?.reason})")
                withTimeout(10_000) {
                    while (fixture.eventCount(remoteEvent) <= count) delay(20)
                }
            }

            suspend fun awaitClosed() {
                withTimeout(10_000) {
                    while (controller.activeSession.value != null && controller.feedback.value == null) delay(20)
                }
                assertNull(controller.feedback.value)
                assertNull(controller.activeSession.value)
            }

            assertEquals(401, protectedStatus())
            openAndObserve("/login", "/browser-check 200")
            assertEquals(401, protectedStatus())
            assertTrue(controller.cancel())
            awaitClosed()
            assertEquals(401, protectedStatus())

            openAndObserve("/browser-check", "/browser-check 401")
            assertTrue(controller.cancel())
            awaitClosed()

            openAndObserve("/login", "/browser-check 200")
            assertEquals(401, protectedStatus())
            controller.returnToApp()
            awaitClosed()
            assertEquals(200, protectedStatus())
            val themes = helper.cookieJar.snapshot(cookieScope).cookies.filter { it.name != "sid" }
            assertEquals(setOf(theme, secureTheme), themes.toSet())

            openAndObserve("/browser-check", "/browser-check 200")
            val session = checkNotNull(controller.activeSession.value)
            val confirmation = controller.prepareClear(session).getOrThrow()
            controller.confirmClear(confirmation).getOrThrow()
            awaitClosed()
            assertEquals(401, protectedStatus())
            assertTrue(helper.cookieJar.snapshot(cookieScope).cookies.isEmpty())
            assertEquals("unrelated", helper.cookieJar.get(unrelated).single().value)

            openAndObserve("/browser-check", "/browser-check 401")
            assertTrue(controller.cancel())
            awaitClosed()

            verifyStaleRecovery(controller, helper.cookieJar, client, base, network, fixture)
            awaitClosed()
        } finally {
            try {
                controller.activeSession.value?.discardAndClose()
                app.cancel()
                withTimeout(10_000) { app.join() }
            } finally {
                scope.cancel()
                owner.closeAndJoin()
            }
        }
    }

    private suspend fun verifyStaleRecovery(
        controller: DesktopSourceBrowserController,
        jar: DesktopCookieJar,
        http: OkHttpClient,
        origin: HttpUrl,
        network: SourceBrowserNetworkContext,
        fixture: MacLoginFixture,
    ) = coroutineScope {
        val source = object : HttpSource() {
            override val id = 302L
            override val name = "Mac recovery fixture"
            override val baseUrl = checkNotNull(origin.resolve("/login")).toString()
            override val lang = "en"
            override val supportsLatest = false
            override val client = http
            override fun popularMangaRequest(page: Int) =
                Request.Builder().url(checkNotNull(origin.resolve("/protected"))).build()

            override fun searchMangaRequest(page: Int, query: String, filters: FilterList) =
                popularMangaRequest(page)

            override fun popularMangaParse(response: Response) = MangasPage(emptyList(), false)
            override fun latestUpdatesRequest(page: Int) = popularMangaRequest(page)
            override fun latestUpdatesParse(response: Response) = popularMangaParse(response)
            override fun searchMangaParse(response: Response) = popularMangaParse(response)
            override fun mangaDetailsParse(response: Response) = SManga.create()
            override fun chapterListParse(response: Response) = emptyList<SChapter>()
            override fun pageListParse(response: Response) = emptyList<Page>()
            override fun chapterPageParse(response: Response) = SChapter.create()
            override fun imageUrlParse(response: Response) = ""
        }
        val coordinator = SourceBrowseQueryCoordinator(SourceMangaSearchService())
        val login = DesktopSourceLoginController(
            DesktopSourceLoginSessionFactory(
                DesktopAuthenticatedSessionCommitter(jar),
                nativeBrowserOpener = DesktopNativeBrowserLoginOpener { context, request, ticket ->
                    controller.open(
                        context.sourceId,
                        context.source,
                        request.url,
                        network,
                        DesktopSourceBrowserPurpose.LoginRecovery,
                        ticket,
                    ).getOrThrow()
                    true
                },
            ),
            coordinator,
            isCurrentSource = { id, current -> id == source.id && current === source },
        )
        val noSessionCount = fixture.eventCount("/protected 401")
        val authCount = fixture.eventCount("/protected 200")
        val browserCount = fixture.eventCount("/browser-check 200")
        coordinator.load(source, 1, SourceQuery.Popular)
        val intent = assertInstanceOf(
            DesktopSourceRecoveryIntent.OpenLogin::class.java,
            coordinator.recoveryIntent(source),
        )
        val opened = async { login.login(source, intent) }
        withTimeout(10_000) {
            while (fixture.eventCount("/browser-check 200") == browserCount) {
                check(opened.isActive) { "Native browser did not complete the fixture login" }
                delay(20)
            }
        }
        coordinator.load(source, 1, SourceQuery.Search("replacement", FilterList()))
        val replacement = assertInstanceOf(SourceQueryState.Failure::class.java, coordinator.state)
        assertTrue(replacement.request.generation > intent.request.generation)
        assertEquals(noSessionCount + 2, fixture.eventCount("/protected 401"))
        assertEquals(authCount, fixture.eventCount("/protected 200"))

        controller.returnToApp()
        assertInstanceOf(SourceLoginState.Authenticated::class.java, withTimeout(10_000) { opened.await() })
        assertSame(replacement, coordinator.state)
        assertEquals(noSessionCount + 2, fixture.eventCount("/protected 401"))
        assertEquals(authCount, fixture.eventCount("/protected 200"))

        coordinator.load(source, 1, SourceQuery.Search("explicit", FilterList()))
        val explicit = assertInstanceOf(SourceQueryState.Empty::class.java, coordinator.state)
        assertTrue(explicit.request.generation > replacement.request.generation)
        assertEquals(authCount + 1, fixture.eventCount("/protected 200"))
    }
}

internal object MacSourceBrowserTestTls {
    external fun pin(certificate: ByteArray)
}

private class MacLoginFixture private constructor(
    private val root: File,
    private val process: Process,
    val originPort: Int,
    val proxyPort: Int,
    val trustManager: X509TrustManager,
) : AutoCloseable {
    val context: SSLContext = SSLContext.getInstance("TLS").apply {
        init(null, arrayOf(trustManager), null)
    }

    fun events(): String = root.resolve("requests.log").readText(Charsets.UTF_8)

    fun eventCount(event: String): Int = events().lineSequence().count { it == event }

    override fun close() = stop(process)

    companion object {
        suspend fun start(root: File): MacLoginFixture {
            val script = root.resolve("fixture.py")
            val resource = MacLoginFixture::class.java.getResourceAsStream("/macos/source-browser-fixture.py")
            checkNotNull(resource).use { input ->
                script.outputStream().use { input.copyTo(it) }
            }
            val log = root.resolve("requests.log")
            val process = ProcessBuilder("/usr/bin/python3", script.absolutePath)
                .directory(root)
                .redirectErrorStream(true)
                .redirectOutput(log)
                .start()
            try {
                val readiness = root.resolve("ports")
                try {
                    withTimeout(20_000) {
                        while (!readiness.isFile) {
                            check(process.isAlive) { "HTTPS fixture stopped: ${log.readText(Charsets.UTF_8)}" }
                            delay(20)
                        }
                    }
                } catch (timeout: TimeoutCancellationException) {
                    throw IllegalStateException("HTTPS fixture did not become ready", timeout)
                }
                val (origin, proxy) = readiness.readText(Charsets.UTF_8).trim().split(" ").map(String::toInt)
                val certificate = root.resolve("ca.pem").inputStream().use {
                    CertificateFactory.getInstance("X.509").generateCertificate(it)
                }
                val resources = File(checkNotNull(System.getProperty("compose.application.resources.dir")))
                System.load(resources.resolve("libmihon-source-browser.dylib").canonicalPath)
                MacSourceBrowserTestTls.pin(certificate.encoded)
                val trustStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
                    load(null)
                    setCertificateEntry("fixture", certificate)
                }
                val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
                    .apply { init(trustStore) }.trustManagers.filterIsInstance<X509TrustManager>().single()
                return MacLoginFixture(root, process, origin, proxy, trust)
            } catch (failure: Throwable) {
                stop(process)
                throw failure
            }
        }

        private fun stop(process: Process) {
            process.destroy()
            if (!process.waitFor(3, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                check(process.waitFor(3, TimeUnit.SECONDS)) { "HTTPS fixture process did not exit" }
            }
        }
    }
}
