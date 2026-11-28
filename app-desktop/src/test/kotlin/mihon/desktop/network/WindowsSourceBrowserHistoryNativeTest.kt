package mihon.desktop.network

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.window.launchApplication
import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.net.httpserver.HttpServer
import eu.kanade.tachiyomi.network.CookieApplyResult
import eu.kanade.tachiyomi.network.CookieProjectionResult
import eu.kanade.tachiyomi.network.CookieScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import mihon.desktop.DesktopUiDependencies
import mihon.desktop.LocalDesktopUiDependencies
import mihon.desktop.di.inMemoryDesktopPreferenceStore
import mihon.desktop.di.initDesktopDIForTest
import mihon.desktop.platform.DesktopNetworkHelper
import mihon.desktop.platform.DesktopPlatformPaths
import mihon.desktop.platform.browser.DesktopSourceBrowserSession
import mihon.desktop.ui.browser.DesktopSourceBrowserWindow
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.Isolated
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@Tag("native-window")
@Isolated
class WindowsSourceBrowserHistoryNativeTest {
    @Test
    fun `same document history completion releases back before returning to the app`(
        @TempDir root: File,
    ) = runBlocking {
        HistorySite().use { site ->
            val owner = initDesktopDIForTest(root.resolve("di"), inMemoryDesktopPreferenceStore())
            val returned = AtomicInteger()
            val resources = File(checkNotNull(System.getProperty("mihon.sourceBrowser.testFixtures.dir")), "browser")
            val api = Native.load(resources.resolve("mihon-source-browser.dll").absolutePath, HistoryProbe::class.java)
            val native = AtomicReference<WindowsSourceBrowserHost>()
            val session = DesktopSourceBrowserSession.createWindowsFixture(
                Injekt.get(),
                site.url.resolve("/fragment")!!,
                resourceDirectory = resources,
                prepareNavigation = { native.set(it) },
                onReturn = { returned.incrementAndGet() },
            )
            val dependencies = DesktopUiDependencies.fromInjekt()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val app = scope.launchApplication {
                CompositionLocalProvider(LocalDesktopUiDependencies provides dependencies) {
                    DesktopSourceBrowserWindow(session, visible = false) { exitApplication() }
                }
            }
            try {
                withTimeout(20_000) {
                    while (session.state.value.phase != DesktopSourceBrowserSession.Phase.Ready) delay(20)
                }
                assertEquals(0, api.sb_test_history_push_state())
                withTimeout(5_000) { while ("fragment" !in site.seen) delay(20) }
                assertEquals(1, api.sb_test_history_can_go_back(), "A real user-gesture history entry is required")
                val before = native.get().state()
                session.backOrReturn()
                withTimeoutOrNull(5_000) { while ("fragment-pop" !in site.seen) delay(20) }
                assertTrue(
                    "fragment-pop" in site.seen,
                    "session=${session.state.value} native=${native.get().state()} seen=${site.seen}",
                )
                withTimeout(1_000) { while (session.state.value.historyNavigating) delay(20) }
                session.backOrReturn()
                withTimeoutOrNull(1_500) { while (returned.get() == 0) delay(20) }
                val after = runCatching { native.get().state() }.getOrNull()
                assertEquals(
                    1,
                    returned.get(),
                    "Actual popstate must release back: before=$before after=$after session=${session.state.value}",
                )
                withTimeout(10_000) {
                    while (session.state.value.phase !=
                        DesktopSourceBrowserSession.Phase.Closed
                    ) {
                        delay(20)
                    }
                }
            } finally {
                session.discardAndClose()
                app.cancel()
                withTimeout(10_000) { app.join() }
                scope.cancel()
                owner.closeAndJoin()
            }
        }
    }

    @Test
    fun `native history returns to the previous real document and reports the first page`(
        @TempDir root: File,
    ) = runBlocking {
        HistorySite().use { site ->
            val paths = paths(root)
            val host = assertInstanceOf(
                WindowsSourceBrowserHost.OpenResult.Opened::class.java,
                WindowsSourceBrowserHost.open(paths, visible = false),
            ).host
            try {
                host.navigate(site.url.resolve("/first")!!)
                withTimeout(10_000) { while (site.seen.size < 1) delay(20) }
                assertFalse(host.goBack(), "The first document has no page history")
                assertTrue(host.state().ready)
                host.navigate(site.url.resolve("/second")!!)
                withTimeout(10_000) { while (site.seen.size < 2) delay(20) }
                assertTrue(host.goBack(), "The production STA must actually call GoBack")
                withTimeout(10_000) { while (site.seen.size < 3) delay(20) }
                assertEquals(listOf("first", "second", "first"), site.seen.take(3))
                assertFalse(host.goBack())
            } finally {
                host.close()
            }
        }
    }

    @Test
    fun `native AltLeft consumes history then returns through actual capture and apply`(
        @TempDir root: File,
    ) = runBlocking {
        HistorySite().use { site ->
            val owner = initDesktopDIForTest(root.resolve("di"), inMemoryDesktopPreferenceStore())
            val paths = Injekt.get<DesktopPlatformPaths>()
            val helper = Injekt.get<DesktopNetworkHelper>()
            val resources = File(checkNotNull(System.getProperty("mihon.sourceBrowser.testFixtures.dir")), "browser")
            val api = Native.load(resources.resolve("mihon-source-browser.dll").absolutePath, HistoryProbe::class.java)
            val cookieScope = CookieScope("history-session", setOf(site.url.host))
            helper.cookieJar.receiveSetCookie(site.url, listOf("sid=before; SameSite=Strict; HttpOnly; Path=/"))
            val base = helper.cookieJar.snapshot(cookieScope)
            val native = AtomicReference<WindowsSourceBrowserHost>()
            val lease = AtomicReference<AutoCloseable>()
            val returned = AtomicInteger()
            val session = DesktopSourceBrowserSession.createWindowsFixture(
                paths,
                site.url.resolve("/first")!!,
                resourceDirectory = resources,
                prepareNavigation = { host ->
                    native.set(host)
                    val port = WindowsCookieProjectionPort(host)
                    lease.set(helper.sourceSessionApplier.bindProjection(port))
                    check(port.replaceScope(UUID.randomUUID().toString(), base) == CookieProjectionResult.Applied)
                },
                onReturn = { host ->
                    val capture = host.captureCookies(base) as? WindowsSourceBrowserHost.CookieCaptureResult.Complete
                        ?: error("Fixture capture must be complete")
                    check(helper.sourceSessionApplier.apply(base, capture.snapshot) is CookieApplyResult.Applied)
                    returned.incrementAndGet()
                },
            )
            val dependencies = DesktopUiDependencies.fromInjekt()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val application = scope.launchApplication {
                CompositionLocalProvider(LocalDesktopUiDependencies provides dependencies) {
                    DesktopSourceBrowserWindow(session, visible = false) { exitApplication() }
                }
            }
            try {
                withTimeout(20_000) {
                    while (session.state.value.phase != DesktopSourceBrowserSession.Phase.Ready ||
                        site.seen.size < 1
                    ) {
                        delay(20)
                    }
                }
                native.get().navigate(site.url.resolve("/second")!!)
                withTimeout(10_000) { while (site.seen.size < 2 || native.get().state().navigations < 2) delay(20) }
                assertEquals(listOf("first", "second"), site.seen.take(2))
                assertEquals(1, api.sb_test_history_can_go_back(), "A real previous document is required")
                val beforeControl = native.get().state().backRequestedSerial
                assertEquals(0, api.sb_test_history_ctrl_alt_left(), "CtrlAltLeft must remain outside this shortcut")
                assertEquals(beforeControl, native.get().state().backRequestedSerial)
                assertEquals(
                    1,
                    api.sb_test_history_alt_left(0),
                    "The registered native accelerator must consume AltLeft",
                )
                withTimeoutOrNull(10_000) { while (site.seen.size < 3) delay(20) }
                assertTrue(
                    site.seen.size >= 3,
                    "session=${session.state.value} native=${native.get().state()} returned=${returned.get()} seen=${site.seen}",
                )
                assertEquals(listOf("first", "second", "first"), site.seen.take(3))
                withTimeout(1_000) { while (session.state.value.historyNavigating) delay(20) }
                assertEquals(0, returned.get(), "History navigation must not submit a session")
                val serial = native.get().state().backRequestedSerial
                assertEquals(1, api.sb_test_history_alt_left(1))
                delay(150)
                assertEquals(
                    serial,
                    native.get().state().backRequestedSerial,
                    "A held physical press cannot return twice",
                )
                assertEquals(0, returned.get())
                assertEquals(1, api.sb_test_history_alt_left(0))
                withTimeout(20_000) {
                    while (session.state.value.phase !=
                        DesktopSourceBrowserSession.Phase.Closed
                    ) {
                        delay(20)
                    }
                }
                assertEquals(1, returned.get(), "No history must run the existing return callback before native close")
                helper.client.newBuilder().proxy(Proxy.NO_PROXY).build()
                    .newCall(Request.Builder().url(site.url.resolve("/protected")!!).build()).execute().use {
                        assertEquals(200, it.code, "The returned browser Cookie must reach the real managed request")
                    }
                assertEquals(
                    "browser",
                    helper.cookieJar.snapshot(cookieScope).cookies.single {
                        it.name == "sid"
                    }.value,
                )
            } finally {
                session.discardAndClose()
                application.cancel()
                withTimeout(10_000) { application.join() }
                scope.cancel()
                lease.get()?.close()
                owner.closeAndJoin()
            }
        }
    }

    private class HistorySite : AutoCloseable {
        val seen = CopyOnWriteArrayList<String>()
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val url get() = "http://127.0.0.1:${server.address.port}/".toHttpUrl()
        init {
            server.createContext("/") { exchange ->
                val path = exchange.requestURI.path
                if (path.startsWith("/seen/")) seen += path.removePrefix("/seen/")
                if (path ==
                    "/first"
                ) {
                    exchange.responseHeaders.add("Set-Cookie", "sid=browser; SameSite=Strict; HttpOnly; Path=/")
                }
                val page = path.removePrefix("/")
                val body = if (path == "/fragment") {
                    "<html>fragment fixture</html>"
                } else if (path == "/first" || path == "/second") {
                    "<html><script>addEventListener('pageshow',()=>fetch('/seen/$page'));</script></html>"
                } else {
                    "fixture"
                }
                val authorized =
                    path != "/protected" || exchange.requestHeaders.getFirst("Cookie").orEmpty().contains("sid=browser")
                val bytes = body.toByteArray()
                exchange.responseHeaders.add("Cache-Control", "no-store")
                exchange.responseHeaders.add("Content-Type", "text/html")
                exchange.sendResponseHeaders(if (authorized) 200 else 401, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            server.start()
        }
        override fun close() {
            server.stop(0)
        }
    }

    private fun paths(root: File) = DesktopPlatformPaths.resolve(
        "Windows",
        root.path,
        mapOf("APPDATA" to root.path, "LOCALAPPDATA" to root.path),
    )

    @Suppress("ktlint:standard:function-naming") // Fixed test-only C export spelling.
    private interface HistoryProbe : Library {
        fun sb_test_history_alt_left(repeated: Int): Int
        fun sb_test_history_ctrl_alt_left(): Int
        fun sb_test_history_push_state(): Int
        fun sb_test_history_can_go_back(): Int
    }
}
