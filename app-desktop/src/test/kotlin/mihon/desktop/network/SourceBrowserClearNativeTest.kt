package mihon.desktop.network

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.window.launchApplication
import com.sun.net.httpserver.HttpServer
import eu.kanade.tachiyomi.core.security.SecurityPreferences
import eu.kanade.tachiyomi.network.CookieScope
import eu.kanade.tachiyomi.network.DesktopCookieJar
import eu.kanade.tachiyomi.source.online.HttpSource
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mihon.desktop.DesktopUiDependencies
import mihon.desktop.LocalDesktopUiDependencies
import mihon.desktop.di.inMemoryDesktopPreferenceStore
import mihon.desktop.di.initDesktopDIForTest
import mihon.desktop.platform.DesktopNetworkHelper
import mihon.desktop.platform.DesktopPlatformPaths
import mihon.desktop.platform.browser.DesktopSourceBrowserController
import mihon.desktop.platform.browser.WindowsSourceBrowserSession
import mihon.desktop.security.DesktopAppLock
import mihon.desktop.settings.DesktopAppPreferences
import mihon.desktop.ui.browser.DesktopSourceBrowserRuntimeHost
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.Isolated
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@Tag("native-window")
@Isolated
class SourceBrowserClearNativeTest {
    @Test
    fun `confirmed clear closes the old engine preserves other native Cookies and rejects stale confirmation`(
        @TempDir root: File,
    ) = exercise(root, failCommit = false)

    @Test
    fun `failed durable clear is dismissible and retry never clears a later login`(@TempDir root: File) =
        exercise(root, failCommit = true)

    private fun exercise(root: File, failCommit: Boolean) = runBlocking {
        val documents = AtomicInteger()
        val pageCookieReady = AtomicBoolean()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val page = exchange.requestURI.path == "/page"
            if (page) documents.incrementAndGet()
            if (exchange.requestURI.path == "/ready" &&
                exchange.requestHeaders.getFirst("Cookie").orEmpty().contains("browser=page")
            ) {
                pageCookieReady.set(true)
            }
            val bytes = if (page) {
                (
                    "<html><script>document.cookie='browser=page; SameSite=Strict; Path=/';" +
                        "fetch('/ready')</script></html>"
                    ).toByteArray()
            } else {
                "neutral fixture".toByteArray()
            }
            exchange.responseHeaders.add("Content-Type", if (page) "text/html" else "text/plain")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        val url = "http://127.0.0.1:${server.address.port}/".toHttpUrl()
        val other = "http://localhost:${server.address.port}/".toHttpUrl()
        fun source(id: Long, label: String, base: String): HttpSource = mockk<HttpSource>(relaxed = true).also {
            every { it.id } returns id
            every { it.name } returns label
            every { it.lang } returns "en"
            every { it.baseUrl } returns base
        }
        val source = source(71, "Registered reader", url.toString())
        val related = source(72, "Registered alias", url.toString())
        val unrelated = source(73, "Other site", other.toString())
        val owner =
            initDesktopDIForTest(
                root.resolve("di"),
                inMemoryDesktopPreferenceStore(),
                builtInSources = listOf(source, related, unrelated),
            )
        val paths = Injekt.get<DesktopPlatformPaths>()
        val armed = AtomicBoolean()
        val injected = if (failCommit) {
            DesktopCookieJar(paths.cookiesFile, { from, to ->
                if (armed.compareAndSet(true, false)) throw IOException("controlled clear replacement failure")
                Files.move(from, to, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            })
        } else {
            null
        }
        val helper = if (injected !=
            null
        ) {
            DesktopNetworkHelper(paths.networkCacheDir, paths.cookiesFile, cookieJarOverride = injected)
        } else {
            Injekt.get<DesktopNetworkHelper>()
        }
        val controller = if (injected !=
            null
        ) {
            DesktopSourceBrowserController(paths, helper)
        } else {
            Injekt.get<DesktopSourceBrowserController>()
        }
        val jar = helper.cookieJar
        jar.receiveSetCookie(url, listOf("sid=master; Path=/; Max-Age=3600; SameSite=Strict"))
        jar.receiveSetCookie(other, listOf("other=keep; Path=/; Max-Age=3600; SameSite=Strict"))
        val seed = opened(paths)
        try {
            assertEquals(
                eu.kanade.tachiyomi.network.CookieProjectionResult.Applied,
                WindowsCookieProjectionPort(
                    seed,
                ).replaceScope("seed-other", jar.snapshot(CookieScope("other", setOf(other.host)))),
            )
        } finally {
            seed.close()
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val dependencies = DesktopUiDependencies.fromInjekt()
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
            assertTrue(
                withTimeout(25_000) {
                    controller.open(
                        71,
                        source,
                        url.resolve("/page")!!,
                        SourceBrowserNetworkContext(
                            "clear fixture",
                            Headers.headersOf(),
                            setOf(url),
                            SourceBrowserRoute.Direct,
                        ),
                    )
                }.isSuccess,
            )
            withTimeout(10_000) { while (!pageCookieReady.get()) delay(20) }
            val session = checkNotNull(controller.activeSession.value)
            val before = jar.snapshot(CookieScope("before", setOf(url.host)))
            val prepared = controller.prepareClear(session)
            assertTrue(prepared.isSuccess, "A ready production browser must prepare a side-effect-free confirmation")
            val stale = prepared.getOrThrow()
            assertEquals(
                before.revision,
                jar.snapshot(before.scope).revision,
                "Preparing a confirmation must not mutate",
            )
            assertEquals(before.epoch, jar.snapshot(before.scope).epoch)
            if (!failCommit) {
                assertEquals(
                    setOf(71L, 72L),
                    stale.relatedSources.map {
                        it.id
                    }.toSet(),
                    "DI must resolve registered shared sources",
                )
            }
            jar.receiveSetCookie(other, listOf("changed=unrelated; Path=/; Max-Age=3600; SameSite=Strict"))
            assertTrue(
                controller.confirmClear(stale).isFailure,
                "An old confirmation must not expand to changed authority",
            )
            assertEquals(WindowsSourceBrowserSession.Phase.Ready, session.state.value.phase)
            val confirmation = controller.prepareClear(session).getOrThrow()
            armed.set(failCommit)
            val result = withTimeout(30_000) { controller.confirmClear(confirmation) }
            assertFalse(controller.clearing.value)
            assertEquals(1, documents.get(), "The replacement hidden engine must never navigate the previous page")
            if (failCommit) {
                assertTrue(result.isFailure)
                assertTrue(controller.clearCanDismiss.value)
                assertEquals("master", jar.get(url).single { it.name == "sid" }.value)
                jar.receiveSetCookie(url, listOf("sid=later-login; Path=/; Max-Age=3600; SameSite=Strict"))
                controller.retry()
                delay(250)
                assertEquals("later-login", jar.get(url).single { it.name == "sid" }.value)
                assertTrue(controller.dismissClearFailure(session))
            } else {
                assertTrue(result.isSuccess)
                assertTrue(jar.get(url).isEmpty())
                assertNotEquals(before.epoch, jar.snapshot(before.scope).epoch)
                assertEquals(setOf("other", "changed"), jar.get(other).map { it.name }.toSet())
                val native = opened(paths)
                try {
                    val cookies = native.cookies()
                    assertTrue(cookies.none { it.domain.removePrefix(".") == url.host })
                    assertTrue(cookies.any { it.name == "other" && it.domain.removePrefix(".") == other.host })
                } finally {
                    native.close()
                }
                val after = jar.snapshot(before.scope)
                assertTrue(controller.confirmClear(confirmation).isFailure)
                assertEquals(after.epoch, jar.snapshot(before.scope).epoch)
            }
            assertEquals(null, controller.activeSession.value)
        } finally {
            controller.closeAndJoin()
            app.cancel()
            withTimeout(10_000) { app.join() }
            scope.cancel()
            if (injected != null) helper.close()
            owner.closeAndJoin()
            server.stop(0)
        }
    }

    private suspend fun opened(paths: DesktopPlatformPaths) = assertInstanceOf(
        WindowsSourceBrowserHost.OpenResult.Opened::class.java,
        WindowsSourceBrowserHost.open(paths, visible = false),
    ).host
}
