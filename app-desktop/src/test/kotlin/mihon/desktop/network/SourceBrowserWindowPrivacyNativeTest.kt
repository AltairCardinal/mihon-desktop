package mihon.desktop.network

import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.awt.ComposeWindow
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.launchApplication
import com.sun.jna.Native
import com.sun.jna.platform.win32.WinDef.HWND
import com.sun.jna.ptr.IntByReference
import com.sun.jna.win32.StdCallLibrary
import com.sun.net.httpserver.HttpServer
import eu.kanade.tachiyomi.core.security.SecurityPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mihon.desktop.BindDesktopWindowLifecycle
import mihon.desktop.DesktopUiDependencies
import mihon.desktop.LocalDesktopUiDependencies
import mihon.desktop.di.inMemoryDesktopPreferenceStore
import mihon.desktop.di.initDesktopDIForTest
import mihon.desktop.platform.DesktopPlatformPaths
import mihon.desktop.platform.browser.DesktopSourceBrowserSession
import mihon.desktop.privacy.DesktopWindowPrivacy
import mihon.desktop.privacy.DesktopWindowPrivacyController
import mihon.desktop.security.DesktopAppLock
import mihon.desktop.settings.DesktopAppPreferences
import mihon.desktop.ui.browser.BindSourceBrowserWindow
import mihon.desktop.ui.browser.DesktopSourceBrowserWindow
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.Isolated
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.Callable
import java.util.concurrent.FutureTask
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.SwingUtilities
import java.awt.Window as AwtWindow

@Tag("native-window")
@Isolated
class SourceBrowserWindowPrivacyNativeTest {
    @Test
    fun `mounted browser invokes window binding and keeps independent main window protection`(
        @TempDir root: File,
    ) = runBlocking {
        val owner = initDesktopDIForTest(root.resolve("di"), inMemoryDesktopPreferenceStore())
        val security = Injekt.get<SecurityPreferences>()
        val preferences = Injekt.get<DesktopAppPreferences>()
        val appLock = Injekt.get<DesktopAppLock>()
        security.secureScreen().set(SecurityPreferences.SecureScreenMode.ALWAYS)
        val mainPrivacy = DesktopWindowPrivacyController(security, preferences, DesktopWindowPrivacy())
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val bytes = "<html>neutral privacy fixture</html>".toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        val paths = DesktopPlatformPaths.resolve(
            "Windows",
            root.resolve("profile").path,
            mapOf("APPDATA" to root.path, "LOCALAPPDATA" to root.path),
        )
        val session = DesktopSourceBrowserSession.createWindowsFixture(
            paths,
            "http://127.0.0.1:${server.address.port}/".toHttpUrl(),
        ) { }
        val dependencies = DesktopUiDependencies.fromInjekt()
        val bound = AtomicBoolean()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val app = scope.launchApplication {
            CompositionLocalProvider(LocalDesktopUiDependencies provides dependencies) {
                Window(onCloseRequest = {}, title = "SB03 main privacy fixture", visible = false) {
                    BindDesktopWindowLifecycle(window, appLock, mainPrivacy)
                    Text("neutral main window")
                }
                DesktopSourceBrowserWindow(session, visible = false, windowBinding = { window ->
                    bound.set(true)
                    BindSourceBrowserWindow(window, appLock, security, preferences)
                }) { exitApplication() }
            }
        }
        try {
            withTimeout(20_000) {
                while (session.state.value.phase !=
                    DesktopSourceBrowserSession.Phase.Ready
                ) {
                    delay(20)
                }
            }
            assertTrue(bound.get(), "The real mounted browser must execute its lifecycle binding")
            val windows = edt { AwtWindow.getWindows().filterIsInstance<ComposeWindow>().filter { it.isDisplayable } }
            val main = windows.single { it.title == "SB03 main privacy fixture" }
            val browser = windows.single { it.title.endsWith(session.displayHost) }
            withTimeout(5_000) { while (affinity(main) != 0x11 || affinity(browser) != 0x11) delay(20) }
            security.secureScreen().set(SecurityPreferences.SecureScreenMode.NEVER)
            withTimeout(5_000) { while (affinity(main) != 0 || affinity(browser) != 0) delay(20) }
            assertEquals(0, affinity(main))
            assertEquals(0, affinity(browser))
        } finally {
            session.closeAndJoin()
            withTimeout(10_000) { app.join() }
            scope.cancel()
            server.stop(0)
            owner.closeAndJoin()
        }
    }

    private fun affinity(window: AwtWindow): Int = edt {
        val result = IntByReference()
        check(AffinityApi.instance.GetWindowDisplayAffinity(HWND(Native.getWindowPointer(window)), result))
        result.value
    }

    private fun <T> edt(block: () -> T): T {
        if (SwingUtilities.isEventDispatchThread()) return block()
        val task = FutureTask(Callable(block))
        SwingUtilities.invokeAndWait(task)
        return task.get()
    }

    @Suppress("ktlint:standard:function-naming") // Win32 export spelling.
    private interface AffinityApi : StdCallLibrary {
        fun GetWindowDisplayAffinity(window: HWND, result: IntByReference): Boolean
        companion object {
            val instance: AffinityApi = Native.load("user32", AffinityApi::class.java)
        }
    }
}
