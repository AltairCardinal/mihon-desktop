package mihon.desktop.network

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.awt.ComposeWindow
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.window.launchApplication
import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.platform.win32.User32
import com.sun.jna.platform.win32.WinDef
import com.sun.jna.platform.win32.WinUser
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import mihon.desktop.DesktopUiDependencies
import mihon.desktop.LocalDesktopUiDependencies
import mihon.desktop.di.inMemoryDesktopPreferenceStore
import mihon.desktop.di.initDesktopDIForTest
import mihon.desktop.platform.DesktopPlatformPaths
import mihon.desktop.platform.browser.DesktopSourceBrowserSession
import mihon.desktop.ui.browser.DesktopSourceBrowserWindow
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.Isolated
import java.awt.Canvas
import java.awt.Component
import java.awt.Container
import java.awt.Window
import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.Callable
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.FutureTask
import java.util.concurrent.atomic.AtomicInteger
import javax.swing.SwingUtilities

@Tag("native-window")
@Isolated
@OptIn(ExperimentalComposeUiApi::class)
class WindowsSourceBrowserComposeWindowNativeTest {
    @Test
    fun `real Compose window attaches its Canvas and waits for owner return before native close`(
        @TempDir root: File,
    ) = runBlocking {
        val context = initDesktopDIForTest(root.resolve("di"), inMemoryDesktopPreferenceStore())
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val bytes = "<!doctype html><meta charset=utf-8><input aria-label='中文输入'>".toByteArray(Charsets.UTF_8)
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        val resources = File(checkNotNull(System.getProperty("mihon.sourceBrowser.testFixtures.dir")), "browser")
        val metadata = Native.load(
            resources.resolve("mihon-source-browser.dll").absolutePath,
            ComposeBrowserMetadataApi::class.java,
        )
        val returning = CompletableDeferred<Unit>()
        val allowReturn = CompletableDeferred<Unit>()
        val closed = CompletableDeferred<Unit>()
        val returnAttempts = AtomicInteger()
        val paths = DesktopPlatformPaths.resolve(
            "Windows",
            root.resolve("profile").path,
            mapOf(
                "APPDATA" to root.path,
                "LOCALAPPDATA" to root.path,
            ),
        )
        val session = DesktopSourceBrowserSession.createWindowsFixture(
            paths,
            "http://127.0.0.1:${server.address.port}/".toHttpUrl(),
            resources,
        ) {
            assertTrue(it.state().ready)
            if (returnAttempts.incrementAndGet() == 1) error("Controlled owner return failure")
            returning.complete(Unit)
            allowReturn.await()
        }
        val dependencies = DesktopUiDependencies.fromInjekt()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val app = scope.launchApplication {
            CompositionLocalProvider(LocalDesktopUiDependencies provides dependencies) {
                DesktopSourceBrowserWindow(session, visible = false) {
                    closed.complete(Unit)
                    exitApplication()
                }
            }
        }
        try {
            withTimeout(20_000) {
                while (session.state.value.phase !=
                    DesktopSourceBrowserSession.Phase.Ready
                ) {
                    delay(10)
                }
            }
            val window =
                edt {
                    Window.getWindows().filterIsInstance<ComposeWindow>().single {
                        it.isDisplayable && it.title.endsWith(session.displayHost)
                    }
                }
            val canvas = edt {
                descendants(window).filterIsInstance<Canvas>().single {
                    it.javaClass.simpleName ==
                        "BrowserCanvasPeer"
                }
            }
            val canvasPointer = edt { Native.getComponentPointer(canvas) }
            val buffer = ByteArray(16 * 1024)
            val count = metadata.sb_test_host_shape_metadata(buffer, buffer.size)
            assertTrue(count > 0)
            val state = Json.parseToJsonElement(buffer.decodeToString(0, count)).jsonObject
            println("SB01_COMPOSE_NATIVE metadata=$state canvas=${com.sun.jna.Pointer.nativeValue(canvasPointer)}")
            assertEquals(com.sun.jna.Pointer.nativeValue(canvasPointer), state.getValue("parent").jsonPrimitive.long)
            assertEquals(state.getValue("clientWidth"), state.getValue("boundsWidth"))
            assertEquals(state.getValue("clientHeight"), state.getValue("boundsHeight"))
            // Real production WM_CLOSE sets the sticky native return flag. A save failure
            // must preserve the page and must not silently retry every monitor tick.
            User32.INSTANCE.PostMessage(
                WinDef.HWND(Pointer(state.getValue("window").jsonPrimitive.long)),
                WinUser.WM_CLOSE,
                WinDef.WPARAM(0),
                WinDef.LPARAM(0),
            )
            withTimeout(5_000) {
                while (session.state.value.failure !=
                    DesktopSourceBrowserSession.Failure.Return
                ) {
                    delay(10)
                }
            }
            delay(250)
            assertEquals(1, returnAttempts.get(), "A sticky native return must not retry a failed owner operation")
            assertTrue(edt { canvas.isDisplayable && window.isDisplayable })
            edt {
                val button = nodes(window).single {
                    it.config.getOrElse(SemanticsProperties.TestTag) { "" } ==
                        "source-browser-return"
                }
                assertTrue(checkNotNull(button.config[SemanticsActions.OnClick].action).invoke())
            }
            withTimeout(5_000) { returning.await() }
            assertEquals(DesktopSourceBrowserSession.Phase.Returning, session.state.value.phase)
            assertTrue(
                edt {
                    canvas.isDisplayable && window.isDisplayable
                },
                "Canvas must survive while its owner is returning",
            )
            assertFalse(closed.isCompleted)
            allowReturn.complete(Unit)
            withTimeout(10_000) {
                closed.await()
                app.join()
            }
            assertEquals(DesktopSourceBrowserSession.Phase.Closed, session.state.value.phase)
            assertFalse(edt { canvas.isDisplayable || window.isDisplayable })
        } finally {
            allowReturn.complete(Unit)
            withTimeout(35_000) { session.closeAndJoin() }
            withTimeout(10_000) { app.join() }
            scope.cancel()
            server.stop(0)
            context.closeAndJoin()
        }
    }

    @Test
    fun `real backend termination after return failure is reported without disposing the Compose peer`(
        @TempDir root: File,
    ) = runBlocking {
        val context = initDesktopDIForTest(root.resolve("di"), inMemoryDesktopPreferenceStore())
        val fixture = SourceBrowserInputFixture()
        val resources = File(checkNotNull(System.getProperty("mihon.sourceBrowser.testFixtures.dir")), "browser")
        val paths = DesktopPlatformPaths.resolve(
            "Windows",
            root.resolve("profile").path,
            mapOf("APPDATA" to root.path, "LOCALAPPDATA" to root.path),
        )
        val attempts = AtomicInteger()
        val session = DesktopSourceBrowserSession.createWindowsFixture(
            paths,
            fixture.url.toHttpUrl(),
            resources,
        ) { native ->
            if (attempts.incrementAndGet() == 1) {
                assertTrue(native.state().ready)
                native.close()
                error("Controlled owner failure after actual backend termination")
            }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val returnedFailure = CompletableDeferred<Unit>()
        val history = CopyOnWriteArrayList<DesktopSourceBrowserSession.State>()
        val observer = scope.launch(Dispatchers.Unconfined) {
            session.state.collect { state ->
                history += state
                if (state.failure == DesktopSourceBrowserSession.Failure.Return) returnedFailure.complete(Unit)
            }
        }
        val dependencies = DesktopUiDependencies.fromInjekt()
        val closed = CompletableDeferred<Unit>()
        val app = scope.launchApplication {
            CompositionLocalProvider(LocalDesktopUiDependencies provides dependencies) {
                DesktopSourceBrowserWindow(session, visible = false) {
                    closed.complete(Unit)
                    exitApplication()
                }
            }
        }
        try {
            withTimeout(20_000) {
                while (session.state.value.phase !=
                    DesktopSourceBrowserSession.Phase.Ready
                ) {
                    delay(10)
                }
            }
            val window = edt {
                Window.getWindows().filterIsInstance<ComposeWindow>().single {
                    it.isDisplayable && it.title.endsWith(session.displayHost)
                }
            }
            val canvas = edt {
                descendants(window).filterIsInstance<Canvas>().single { it.javaClass.simpleName == "BrowserCanvasPeer" }
            }
            edt {
                val button = nodes(window).single {
                    it.config.getOrElse(SemanticsProperties.TestTag) { "" } == "source-browser-return"
                }
                assertTrue(checkNotNull(button.config[SemanticsActions.OnClick].action).invoke())
            }
            withTimeout(5_000) { returnedFailure.await() }
            withTimeoutOrNull(5_000) {
                while (session.state.value.phase != DesktopSourceBrowserSession.Phase.Failed) delay(10)
            }
            println("SB01_COMPOSE_MONITOR_FAILURE history=$history terminal=${session.state.value}")
            assertEquals(DesktopSourceBrowserSession.Phase.Failed, session.state.value.phase)
            assertEquals(DesktopSourceBrowserSession.Failure.Open, session.state.value.failure)
            assertTrue(
                history.indexOfFirst { it.failure == DesktopSourceBrowserSession.Failure.Return } <
                    history.indexOfFirst { it.phase == DesktopSourceBrowserSession.Phase.Failed },
            )
            assertTrue(edt { canvas.isDisplayable && window.isDisplayable })
            assertFalse(closed.isCompleted)
            session.returnToApp()
            withTimeout(10_000) {
                closed.await()
                app.join()
            }
            assertEquals(2, attempts.get())
            assertFalse(edt { canvas.isDisplayable || window.isDisplayable })
        } finally {
            withTimeout(35_000) { session.closeAndJoin() }
            withTimeout(10_000) { app.join() }
            observer.cancel()
            scope.cancel()
            fixture.close()
            context.closeAndJoin()
        }
    }

    private fun descendants(component: Component): List<Component> = listOf(component) +
        if (component is Container) component.components.flatMap(::descendants) else emptyList()

    private fun nodes(window: ComposeWindow): List<SemanticsNode> {
        fun flatten(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::flatten)
        return window.semanticsOwners.flatMap { flatten(it.rootSemanticsNode) }
    }

    private fun <T> edt(action: () -> T): T {
        val task = FutureTask(Callable(action))
        SwingUtilities.invokeAndWait(task)
        return task.get()
    }
}

@Suppress("ktlint:standard:function-naming")
private interface ComposeBrowserMetadataApi : Library {
    fun sb_test_host_shape_metadata(output: ByteArray, capacity: Int): Int
}
