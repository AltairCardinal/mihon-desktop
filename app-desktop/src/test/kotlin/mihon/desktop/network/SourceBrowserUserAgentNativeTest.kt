package mihon.desktop.network

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.window.launchApplication
import com.sun.net.httpserver.HttpServer
import eu.kanade.tachiyomi.core.security.SecurityPreferences
import eu.kanade.tachiyomi.network.CookieApplyResult
import eu.kanade.tachiyomi.network.CookieApplyTransaction
import eu.kanade.tachiyomi.network.CookieScope
import eu.kanade.tachiyomi.network.DesktopCookieJar
import eu.kanade.tachiyomi.source.Source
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
import mihon.desktop.security.DesktopAppLock
import mihon.desktop.settings.DesktopAppPreferences
import mihon.desktop.settings.GlobalNetworkMode
import mihon.desktop.ui.browser.DesktopSourceBrowserRuntimeHost
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.Isolated
import tachiyomi.domain.source.service.AuthenticatedCookie
import tachiyomi.domain.source.service.AuthenticatedSessionCommitter
import tachiyomi.domain.source.service.SourceLoginRequest
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@Tag("native-window")
@Isolated
class SourceBrowserUserAgentNativeTest {
    @Test
    fun `completed foreign clear rejects a frozen browser identity before sending any old Cookie`(
        @TempDir root: File,
    ) = runBlocking<Unit> {
        val requests = AtomicInteger()
        val oldCredentials = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            requests.incrementAndGet()
            if (exchange.requestHeaders.getFirst("Cookie").orEmpty().contains("cf_clearance=old-credential")) {
                oldCredentials.incrementAndGet()
            }
            exchange.responseHeaders.add("Content-Type", "text/plain")
            exchange.sendResponseHeaders(200, -1)
            exchange.close()
        }
        server.start()
        val owner = initDesktopDIForTest(root.resolve("di"), inMemoryDesktopPreferenceStore())
        val paths = Injekt.get<DesktopPlatformPaths>()
        val helper =
            DesktopNetworkHelper(paths.networkCacheDir, paths.cookiesFile, globalMode = GlobalNetworkMode.DIRECT)
        val controller = DesktopSourceBrowserController(paths, helper)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        var application: kotlinx.coroutines.Job? = null
        try {
            val url = "http://127.0.0.1:${server.address.port}/".toHttpUrl()
            helper.cookieJar.receiveSetCookie(
                url,
                listOf("cf_clearance=old-credential; Path=/; Max-Age=3600; SameSite=Strict; HttpOnly"),
            )
            val cookieScope = CookieScope("foreign-clear", setOf(url.host))
            val context = assertInstanceOf(
                SourceBrowserContextResult.Ready::class.java,
                helper.browserNetworkContext(71, helper.client, Headers.headersOf("User-Agent", AGENT), url),
            ).context
            assertTrue(context.isCurrent())
            val other = DesktopCookieJar(paths.cookiesFile)
            val base = other.snapshot(cookieScope)
            val foreignHost = assertInstanceOf(
                WindowsSourceBrowserHost.OpenResult.Opened::class.java,
                WindowsSourceBrowserHost.open(paths, visible = false),
            ).host
            try {
                val port = WindowsCookieProjectionPort(foreignHost)
                assertEquals(
                    eu.kanade.tachiyomi.network.CookieProjectionResult.Applied,
                    port.replaceScope("seed-foreign", base),
                )
                val cleared = assertInstanceOf(
                    CookieApplyResult.Applied::class.java,
                    CookieApplyTransaction(other, {
                        port
                    }).clear("foreign-complete", port.id, cookieScope, base.revision, base.epoch),
                )
                assertTrue(cleared.committed)
                assertTrue(foreignHost.cookies().none { it.name == CF_CLEARANCE_COOKIE_NAME })
            } finally {
                foreignHost.close()
            }
            // Do not call get/loadForRequest here: it would refresh the old instance and mask the opening bug.
            assertTrue(helper.cookieJar.snapshot(cookieScope).cookies.any { it.value == "old-credential" })
            val dependencies = DesktopUiDependencies.fromInjekt()
            application = scope.launchApplication {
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
            val source = object : Source {
                override val id = 71L
                override val name = "Foreign clear fixture"
            }
            val opened = withTimeout(25_000) { controller.open(71, source, url, context) }
            org.junit.jupiter.api.Assertions.assertAll(
                { assertFalse(opened.isSuccess, "A completed clear must revoke the previously frozen identity") },
                { assertEquals(0, requests.get(), "No document request may precede the durable opening check") },
                {
                    assertEquals(
                        0,
                        oldCredentials.get(),
                        "The cleared authentication Cookie must never reach the server",
                    )
                },
            )
        } finally {
            try {
                controller.closeAndJoin()
            } finally {
                application?.cancel()
                application?.let { withTimeout(10_000) { it.join() } }
                scope.cancel()
                helper.close()
                owner.closeAndJoin()
                server.stop(0)
            }
        }
    }

    @Test
    fun `actual browser CF replacement keeps its observed UA for the first managed request after return`(
        @TempDir root: File,
    ) = runBlocking {
        val ready = AtomicBoolean()
        val browserAgent = AtomicReference<String>()
        val xhrAgent = AtomicReference<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val path = exchange.requestURI.path
            val agent = exchange.requestHeaders.getFirst("User-Agent").orEmpty()
            val cookie = exchange.requestHeaders.getFirst("Cookie").orEmpty()
            if (path == "/bootstrap") {
                exchange.responseHeaders.add(
                    "Set-Cookie",
                    "cf_clearance=old-session; Path=/; Max-Age=3600; SameSite=Strict; HttpOnly",
                )
            }
            if (path == "/page") {
                browserAgent.set(agent)
                exchange.responseHeaders.add(
                    "Set-Cookie",
                    "cf_clearance=browser-session; Path=/; Max-Age=3600; SameSite=Strict; HttpOnly",
                )
            }
            if (path == "/ready" && cookie.contains("cf_clearance=browser-session")) {
                xhrAgent.set(agent)
                ready.set(true)
            }
            val code = if (path == "/after" &&
                (agent != AGENT || !cookie.contains("cf_clearance=browser-session"))
            ) {
                401
            } else {
                200
            }
            val bytes = if (path ==
                "/page"
            ) {
                "<html><script>fetch('/ready')</script></html>".toByteArray()
            } else {
                "fixture".toByteArray()
            }
            exchange.responseHeaders.add("Content-Type", if (path == "/page") "text/html" else "text/plain")
            exchange.sendResponseHeaders(code, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        val solver = MockWebServer().also { it.start() }
        val owner = initDesktopDIForTest(root.resolve("di"), inMemoryDesktopPreferenceStore())
        val paths = Injekt.get<DesktopPlatformPaths>()
        val jar = AtomicReference<DesktopCookieJar>()
        val manager = CloudflareChallengeManager(
            committer = AuthenticatedSessionCommitter { request, session ->
                DesktopAuthenticatedSessionCommitter(jar.get()).commit(request, session)
            },
            flareSolverrClient = FlareSolverrClient(
                solver.url("/").toString().removeSuffix("/"),
                OkHttpClient.Builder().proxy(Proxy.NO_PROXY).build(),
            ),
            authenticatedCookieLookup = AuthenticatedCookieLookup { url ->
                jar.get().loadForRequest(url).map {
                    AuthenticatedCookie(
                        it.name,
                        it.value,
                        it.domain,
                        it.hostOnly,
                        it.path,
                        it.expiresAt.takeIf { _ -> it.persistent },
                        it.secure,
                        it.httpOnly,
                    )
                }
            },
        )
        val helper = DesktopNetworkHelper(
            paths.networkCacheDir,
            paths.cookiesFile,
            globalMode = GlobalNetworkMode.DIRECT,
            challengeManager = manager,
        ).also { jar.set(it.cookieJar) }
        val controller = DesktopSourceBrowserController(paths, helper)
        val url = "http://127.0.0.1:${server.address.port}/".toHttpUrl()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val dependencies = DesktopUiDependencies.fromInjekt()
        val application = scope.launchApplication {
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
            solver.enqueue(
                MockResponse(
                    body = "{\"status\":\"ok\",\"solution\":{\"userAgent\":\"$AGENT\",\"cookies\":[" +
                        "{\"name\":\"cf_clearance\",\"value\":\"old-session\",\"domain\":\"${url.host}\"," +
                        "\"path\":\"/\",\"secure\":false,\"httpOnly\":true}]}}",
                ),
            )
            val challenge = manager.publish(
                SourceLoginRequest(url.resolve("/bootstrap")!!, setOf(CF_CLEARANCE_COOKIE_NAME), timeoutMillis = 5000),
            )
            assertInstanceOf(
                ChallengeRecoveryState.Recovered::class.java,
                manager.recover(challenge, ChallengeRecoveryIntent.UseFlareSolverr),
            )
            fun request(path: String) = helper.client.newCall(
                Request.Builder().url(url.resolve(path)!!)
                    .header("User-Agent", "source-base-agent").build(),
            ).execute().use { it.code }
            assertEquals(200, request("/bootstrap"))
            val context = assertInstanceOf(
                SourceBrowserContextResult.Ready::class.java,
                helper.browserNetworkContext(
                    71,
                    helper.client,
                    Headers.headersOf("User-Agent", "source-base-agent"),
                    url.resolve("/page")!!,
                ),
            ).context
            assertEquals(AGENT, context.userAgent, "Context must already use the actually bound clearance UA")
            val source = object : Source {
                override val id = 71L
                override val name = "UA browser fixture"
            }
            assertTrue(withTimeout(25_000) { controller.open(71, source, url.resolve("/page")!!, context) }.isSuccess)
            withTimeout(10_000) { while (!ready.get()) delay(20) }
            assertEquals(AGENT, browserAgent.get())
            assertEquals(AGENT, xhrAgent.get())
            controller.returnToApp()
            withTimeout(25_000) { while (controller.activeSession.value != null) delay(20) }
            assertEquals(
                "browser-session",
                helper.cookieJar.get(url).single {
                    it.name == CF_CLEARANCE_COOKIE_NAME
                }.value,
            )
            assertEquals(
                200,
                request("/after"),
                "The first post-return request must bind the browser's new CF credential to its real UA",
            )
        } finally {
            controller.closeAndJoin()
            application.cancel()
            withTimeout(10_000) { application.join() }
            scope.cancel()
            helper.close()
            owner.closeAndJoin()
            solver.close()
            server.stop(0)
        }
    }

    companion object {
        private const val AGENT = "solver-browser-agent"
    }
}
