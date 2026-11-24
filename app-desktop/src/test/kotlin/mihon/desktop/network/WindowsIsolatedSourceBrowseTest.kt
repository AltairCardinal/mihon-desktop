package mihon.desktop.network

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.window.launchApplication
import eu.kanade.tachiyomi.core.security.SecurityPreferences
import eu.kanade.tachiyomi.network.CookieScope
import eu.kanade.tachiyomi.source.online.HttpSource
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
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
import mihon.desktop.settings.GlobalNetworkMode
import mihon.desktop.ui.browser.DesktopSourceBrowserRuntimeHost
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.Headers
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.Isolated
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.net.InetAddress
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

@Tag("native-window")
@EnabledOnOs(OS.WINDOWS)
@Isolated
class WindowsIsolatedSourceBrowseTest {
    @Test
    fun `mounted custom source can browse but its browser never shares the managed session`(@TempDir root: File) =
        runBlocking<Unit> {
            MockWebServer().apply { start(InetAddress.getByName("127.0.0.1"), 0) }.use { server ->
                val target = server.url("/document")
                val documents = LinkedBlockingQueue<RecordedRequest>()
                server.dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        if (request.url != target) return MockResponse(code = 404)
                        documents.add(request)
                        return MockResponse.Builder().code(200).addHeader("Content-Type", "text/html")
                            .addHeader("Cache-Control", "no-store")
                            .addHeader("Set-Cookie", "website=isolated; Path=/; Max-Age=3600")
                            .body("<!doctype html><title>Isolated fixture</title>").build()
                    }
                }
                val source = mockk<HttpSource>(relaxed = true) {
                    every { id } returns 71L
                    every { name } returns "Browser fixture"
                    every { lang } returns "en"
                    every { baseUrl } returns server.url("/").toString()
                    every { headers } returns Headers.headersOf("Authorization", "Bearer should-stay-in-app")
                }
                val preferences = inMemoryDesktopPreferenceStore()
                DesktopAppPreferences(preferences).globalNetworkMode.set(GlobalNetworkMode.DIRECT)
                val owner = initDesktopDIForTest(root, preferences, builtInSources = listOf(source))
                val network = Injekt.get<DesktopNetworkHelper>()
                val custom = network.clientForSource(source.id).newBuilder()
                    .addInterceptor { it.proceed(it.request()) }.build()
                every { source.client } returns custom
                val controller = Injekt.get<DesktopSourceBrowserController>()
                val entry = Injekt.get<DesktopSourceBrowserEntryRuntime>()
                val dependencies = DesktopUiDependencies.fromInjekt()
                val jar = network.cookieJar
                val cookieScope = CookieScope("fixture", setOf(target.host))
                jar.receiveSetCookie(target, listOf("managed=app; Path=/; Max-Age=3600; SameSite=Lax"))
                val before = jar.snapshot(cookieScope)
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
                    repeat(2) { attempt ->
                        val result = withTimeout(30_000) { entry.open(source.id, source, target.toString()) }
                        assertTrue(result.isSuccess, "Browser entry failed: ${result.exceptionOrNull()}")
                        val document = checkNotNull(documents.poll(4, TimeUnit.SECONDS))
                        assertNull(document.headers["Authorization"])
                        assertEquals(if (attempt == 0) null else "website=isolated", document.headers["Cookie"])
                        val session = checkNotNull(controller.activeSession.value)
                        assertTrue(controller.prepareClear(session).isFailure)
                        controller.returnToApp()
                        withTimeout(20_000) { controller.activeSession.first { it == null } }
                        assertEquals(before.cookies, jar.snapshot(cookieScope).cookies)
                        assertEquals(before.revision, jar.snapshot(cookieScope).revision)
                    }
                } finally {
                    controller.closeAndJoin()
                    app.cancel()
                    withTimeout(10_000) { app.join() }
                    scope.cancel()
                    owner.closeAndJoin()
                }
            }
        }
}
