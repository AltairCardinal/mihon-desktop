package mihon.desktop.network

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.window.launchApplication
import com.sun.jna.Platform
import eu.kanade.tachiyomi.core.security.SecurityPreferences
import eu.kanade.tachiyomi.network.CookieCommitResult
import eu.kanade.tachiyomi.network.CookiePartitionKnowledge
import eu.kanade.tachiyomi.network.CookieScope
import eu.kanade.tachiyomi.network.SessionCookie
import eu.kanade.tachiyomi.network.SessionCookieSameSite
import eu.kanade.tachiyomi.source.Source
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mihon.desktop.DesktopUiDependencies
import mihon.desktop.LocalDesktopUiDependencies
import mihon.desktop.di.inMemoryDesktopPreferenceStore
import mihon.desktop.di.initDesktopDIForTest
import mihon.desktop.platform.DesktopNetworkHelper
import mihon.desktop.platform.browser.DesktopSourceBrowserController
import mihon.desktop.security.DesktopAppLock
import mihon.desktop.settings.DesktopAppPreferences
import mihon.desktop.ui.browser.DesktopSourceBrowserRuntimeHost
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.Isolated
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
