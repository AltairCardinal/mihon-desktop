package mihon.desktop.network

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.window.launchApplication
import com.sun.net.httpserver.HttpServer
import eu.kanade.tachiyomi.core.security.SecurityPreferences
import eu.kanade.tachiyomi.network.CookieScope
import eu.kanade.tachiyomi.source.Source
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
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
import mihon.desktop.platform.browser.DesktopSourceBrowserPurpose
import mihon.desktop.platform.browser.DesktopSourceBrowserSession
import mihon.desktop.security.DesktopAppLock
import mihon.desktop.settings.DesktopAppPreferences
import mihon.desktop.ui.browser.DesktopSourceBrowserRuntimeHost
import mihon.desktop.ui.browser.DesktopSourceBrowserWindow
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.Isolated
import tachiyomi.domain.source.service.BrowserLoginAdapter
import tachiyomi.domain.source.service.BrowserOpenResult
import tachiyomi.domain.source.service.SourceLoginRequest
import tachiyomi.domain.source.service.SourceLoginSession
import tachiyomi.domain.source.service.SourceLoginState
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@Tag("native-window")
@Isolated
class SourceBrowserControllerNativeTest {
    @Test
    fun `network policy invalidated during preparation stops first navigation`(@TempDir root: File) = runBlocking {
        val requests = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            requests.incrementAndGet()
            exchange.sendResponseHeaders(200, -1)
            exchange.close()
        }
        server.start()
        val owner = initDesktopDIForTest(root.resolve("di"), inMemoryDesktopPreferenceStore())
        val url = "http://127.0.0.1:${server.address.port}/".toHttpUrl()
        val valid = AtomicBoolean(true)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val session = DesktopSourceBrowserSession.createWindowsFixture(
            DesktopPlatformPaths.resolve(
                "Windows",
                root.resolve("profile").path,
                mapOf(
                    "APPDATA" to root.path,
                    "LOCALAPPDATA" to root.path,
                ),
            ),
            url,
            networkContext = SourceBrowserNetworkContext(
                "policy fixture",
                Headers.headersOf(),
                setOf(url),
                SourceBrowserRoute.Direct,
                valid::get,
            ),
            prepareNavigation = {
                entered.complete(Unit)
                release.await()
            },
            onReturn = {},
        )
        val dependencies = DesktopUiDependencies.fromInjekt()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val app = scope.launchApplication {
            CompositionLocalProvider(LocalDesktopUiDependencies provides dependencies) {
                DesktopSourceBrowserWindow(session, visible = false) { exitApplication() }
            }
        }
        try {
            withTimeout(20_000) { entered.await() }
            valid.set(false)
            release.complete(Unit)
            withTimeout(20_000) {
                while (session.state.value.phase !in
                    setOf(DesktopSourceBrowserSession.Phase.Ready, DesktopSourceBrowserSession.Phase.Failed)
                ) {
                    delay(20)
                }
            }
            assertEquals(DesktopSourceBrowserSession.Phase.Failed, session.state.value.phase)
            assertEquals(0, requests.get(), "Changed policy must not admit the first document")
        } finally {
            release.complete(Unit)
            session.discardAndClose()
            app.cancel()
            withTimeout(10_000) { app.join() }
            scope.cancel()
            owner.closeAndJoin()
            server.stop(0)
        }
    }

    @Test
    fun `terminal failed recovery cannot import by falling back to ordinary browsing`(
        @TempDir root: File,
    ) = runBlocking {
        val authenticated = AtomicBoolean()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val path = exchange.requestURI.path
            if (path == "/accept") exchange.responseHeaders.add("Set-Cookie", "sid=browser; SameSite=Strict; Path=/")
            if (path ==
                "/conflict"
            ) {
                exchange.responseHeaders.add("Set-Cookie", "sid=concurrent; SameSite=Strict; Path=/")
            }
            if (path == "/restore") exchange.responseHeaders.add("Set-Cookie", "sid=before; SameSite=Strict; Path=/")
            if (path == "/done" &&
                exchange.requestHeaders.getFirst("Cookie").orEmpty().contains("sid=browser")
            ) {
                authenticated.set(true)
            }
            val bytes = (
                if (path ==
                    "/login"
                ) {
                    "<html><script>fetch('/accept').then(()=>fetch('/done'))</script></html>"
                } else {
                    "fixture"
                }
                ).toByteArray()
            exchange.responseHeaders.add("Content-Type", "text/html")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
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
        val registration = DesktopBrowserLoginCompletion().register()
        val url = "http://127.0.0.1:${server.address.port}/".toHttpUrl()
        val login = async {
            SourceLoginSession(
                BrowserLoginAdapter { BrowserOpenResult.Opened(registration.session) },
                DesktopAuthenticatedSessionCommitter(helper.cookieJar),
                allowPreparedCommits = true,
            )
                .login(SourceLoginRequest(url.resolve("/login")!!, timeoutMillis = 30_000))
        }
        try {
            helper.cookieJar.receiveSetCookie(url, listOf("sid=before; SameSite=Strict; Path=/"))
            val source = object : Source {
                override val id = 72L
                override val name = "Recovery fixture"
            }
            assertTrue(
                controller.open(
                    72,
                    source,
                    url.resolve("/login")!!,
                    SourceBrowserNetworkContext(
                        "recovery fixture",
                        Headers.headersOf(),
                        setOf(url),
                        SourceBrowserRoute.Direct,
                    ),
                    DesktopSourceBrowserPurpose.LoginRecovery,
                    registration.ticket,
                ).isSuccess,
            )
            withTimeout(10_000) { while (!authenticated.get()) delay(20) }
            val client = helper.client.newBuilder().proxy(Proxy.NO_PROXY).build()
            client.newCall(Request.Builder().url(url.resolve("/conflict")!!).build()).execute().close()
            controller.returnToApp()
            assertEquals(SourceLoginState.CommitFailed, withTimeout(10_000) { login.await() })
            assertEquals(false, registration.ticket.isActive)
            client.newCall(Request.Builder().url(url.resolve("/restore")!!).build()).execute().close()
            val before = helper.cookieJar.snapshot(CookieScope("fixture", setOf(url.host)))
            controller.returnToApp()
            withTimeout(10_000) {
                while (controller.activeSession.value != null &&
                    controller.feedback.value != mihon.desktop.platform.browser.DesktopSourceBrowserFailure.Cancelled
                ) {
                    delay(20)
                }
            }
            val after = helper.cookieJar.snapshot(before.scope)
            assertEquals("before", after.cookies.single().value, "Terminal ticket cannot authorize a new import")
            assertEquals(before.revision, after.revision)
        } finally {
            login.cancel()
            controller.closeAndJoin()
            app.cancel()
            withTimeout(10_000) { app.join() }
            scope.cancel()
            owner.closeAndJoin()
            server.stop(0)
        }
    }

    @Test
    fun `profile controller opens the real browser and merges return with concurrent managed HTTP`(
        @TempDir root: File,
    ) = runBlocking {
        val authenticated = AtomicBoolean()
        val protected = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val path = exchange.requestURI.path
            val cookie = exchange.requestHeaders.getFirst("Cookie").orEmpty()
            if (path == "/protected") protected.incrementAndGet()
            if (path ==
                "/accept"
            ) {
                exchange.responseHeaders.add("Set-Cookie", "sid=browser-new; SameSite=Strict; HttpOnly; Path=/")
            }
            if (path ==
                "/refresh"
            ) {
                exchange.responseHeaders.add("Set-Cookie", "refresh=http-current; SameSite=Strict; Path=/")
            }
            if (path == "/done" && cookie.contains("sid=browser-new")) authenticated.set(true)
            val body = if (path ==
                "/login"
            ) {
                "<html><script>fetch('/accept').then(()=>fetch('/done'))</script></html>"
            } else {
                "fixture"
            }
            val bytes = body.toByteArray()
            val accepted =
                path != "/protected" || (cookie.contains("sid=browser-new") && cookie.contains("refresh=http-current"))
            exchange.responseHeaders.add("Content-Type", "text/html")
            exchange.sendResponseHeaders(if (accepted) 200 else 401, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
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
            val url = "http://127.0.0.1:${server.address.port}/".toHttpUrl()
            helper.cookieJar.receiveSetCookie(url, listOf("sid=before; SameSite=Strict; Path=/"))
            val client = helper.client.newBuilder().proxy(Proxy.NO_PROXY).build()
            fun code(
                path: String,
            ) = client.newCall(Request.Builder().url(url.resolve(path)!!).build()).execute().use { it.code }
            assertEquals(401, code("/protected"))
            val source = object : Source {
                override val id = 71L
                override val name = "Browser fixture"
            }
            val opened = withTimeout(25_000) {
                controller.open(
                    71,
                    source,
                    url.resolve("/login")!!,
                    SourceBrowserNetworkContext(
                        "SB03 controller/3",
                        Headers.headersOf(),
                        setOf(url),
                        SourceBrowserRoute.Direct,
                    ),
                )
            }
            assertTrue(opened.isSuccess, "Actual mounted profile browser must reach Ready")
            withTimeout(10_000) { while (!authenticated.get()) delay(20) }
            assertEquals(200, code("/refresh"))
            controller.returnToApp()
            withTimeout(20_000) { while (controller.activeSession.value != null) delay(20) }
            assertEquals(200, code("/protected"))
            assertEquals(2, protected.get(), "Ordinary Browse never retries source queries")
            assertEquals(
                mapOf("sid" to "browser-new", "refresh" to "http-current"),
                helper.cookieJar.snapshot(CookieScope("fixture", setOf(url.host))).cookies.associate {
                    it.name to
                        it.value
                },
            )
        } finally {
            controller.closeAndJoin()
            app.cancel()
            withTimeout(10_000) { app.join() }
            scope.cancel()
            owner.closeAndJoin()
            server.stop(0)
        }
    }
}
