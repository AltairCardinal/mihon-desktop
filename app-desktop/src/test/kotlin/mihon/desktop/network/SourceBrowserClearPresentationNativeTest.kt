package mihon.desktop.network

import androidx.compose.runtime.SideEffect
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.awt.ComposeWindow
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.launchApplication
import androidx.compose.ui.window.rememberWindowState
import cafe.adriel.voyager.navigator.CurrentScreen
import cafe.adriel.voyager.navigator.Navigator
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.net.httpserver.HttpServer
import eu.kanade.domain.ui.model.ThemeMode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mihon.desktop.DesktopOwnerIngressDependencies
import mihon.desktop.DesktopOwnerStartup
import mihon.desktop.DesktopOwnerUiContent
import mihon.desktop.DesktopUiDependencies
import mihon.desktop.di.inMemoryDesktopPreferenceStore
import mihon.desktop.di.initDesktopDIForTest
import mihon.desktop.platform.DesktopNetworkHelper
import mihon.desktop.settings.DesktopAppPreferences
import mihon.desktop.settings.GlobalNetworkMode
import mihon.desktop.test.http.SourceBrowserTestFixture
import mihon.desktop.ui.browse.SourceBrowseScreen
import mihon.desktop.ui.theme.DesktopTheme
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.Isolated
import tachiyomi.i18n.MR
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.awt.Canvas
import java.awt.Component
import java.awt.Container
import java.awt.image.BufferedImage
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.Callable
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.imageio.ImageIO
import javax.swing.SwingUtilities

/** Real owned-window compositor pixels, never a screen capture or global input. */
@Tag("native-window")
@Isolated
@OptIn(ExperimentalComposeUiApi::class)
class SourceBrowserClearPresentationNativeTest {
    @Test
    fun `clear confirmation paints above native page and cancel restores the same live page before confirmed logout`(
        @TempDir root: File,
    ) = runBlocking {
        val previous = Injekt
        val store = inMemoryDesktopPreferenceStore()
        DesktopAppPreferences(store).apply {
            globalNetworkMode.set(GlobalNetworkMode.DIRECT)
            themeMode.set(ThemeMode.DARK)
        }
        val context = initDesktopDIForTest(root.resolve("profile"), store)
        val pageCalls = AtomicInteger()
        val catalogCalls = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val path = exchange.requestURI.path
            val bootstrap = path.endsWith("/bootstrap")
            val catalog = path.endsWith("/catalog")
            val authenticated = exchange.requestHeaders.getFirst(
                "Cookie",
            ).orEmpty().contains("rs02_fixture=local-session-only")
            val code = if (catalog && !authenticated) 401 else 200
            if (catalog) catalogCalls.incrementAndGet()
            if (bootstrap) {
                exchange.responseHeaders.add(
                    "Set-Cookie",
                    "rs02_fixture=local-session-only; Path=/test/source-browser/site; Max-Age=3600; HttpOnly; SameSite=Lax",
                )
            }
            if (!bootstrap && !catalog) pageCalls.incrementAndGet()
            val body = if (catalog) {
                """{"items":[{"url":"/manga/fixture","title":"Clear fixture"}]}"""
            } else if (bootstrap) {
                "{}"
            } else {
                "<!doctype html><html><style>html,body{margin:0;width:100%;height:100%;background:#e02030}</style></html>"
            }
            exchange.responseHeaders.add("Content-Type", if (catalog || bootstrap) "application/json" else "text/html")
            exchange.responseHeaders.add("Cache-Control", "no-store")
            val bytes = body.toByteArray()
            exchange.sendResponseHeaders(code, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        val base = "http://127.0.0.1:${server.address.port}"
        val helper = Injekt.get<DesktopNetworkHelper>()
        val fixture = SourceBrowserTestFixture(root, helper, base, verifyProfile = {})
        fixture.prepare()
        val dependencies = DesktopUiDependencies.fromInjekt()
        val owner =
            DesktopOwnerStartup(DesktopOwnerIngressDependencies(Injekt.get(), dependencies), Injekt.get(), Injekt.get())
        val controller = requireNotNull(dependencies.sourceBrowserController)
        fun status(
            path: String,
        ) = helper.client.newCall(Request.Builder().url(base + path).build()).execute().use { it.code }
        assertEquals(200, status("/test/source-browser/site/bootstrap"))
        assertEquals(200, status("/test/source-browser/site/catalog"))
        val primary = CompletableDeferred<ComposeWindow>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val app = scope.launchApplication {
            Window(
                onCloseRequest = {},
                title = "isolated clear presentation",
                state = rememberWindowState(position = WindowPosition.Absolute((-20_000).dp, (-20_000).dp)),
            ) {
                SideEffect {
                    window.focusableWindowState = false
                    window.isAutoRequestFocus = false
                }
                DesktopOwnerUiContent(owner, sourceBrowserVisible = false) {
                    SideEffect { primary.complete(window) }
                    DesktopTheme { Navigator(SourceBrowseScreen(fixture.source.id)) { CurrentScreen() } }
                }
            }
        }
        var capture: WindowFrames? = null
        try {
            val primaryWindow = withTimeout(10_000) { primary.await() }
            withTimeout(5_000) { while (edt { entry(primaryWindow) == null }) delay(20) }
            edt {
                val trigger = requireNotNull(entry(primaryWindow))
                assertTrue(requireNotNull(trigger.config[SemanticsActions.RequestFocus].action).invoke())
            }
            withTimeout(5_000) {
                while (!edt {
                        entry(primaryWindow)?.config?.getOrNull(SemanticsProperties.Focused) ==
                            true
                    }
                ) {
                    delay(20)
                }
            }
            edt {
                assertTrue(
                    requireNotNull(
                        requireNotNull(entry(primaryWindow)).config[SemanticsActions.OnClick].action,
                    ).invoke(),
                )
            }
            withTimeout(20_000) {
                while (controller.activeSession.value?.state?.value?.phase !=
                    mihon.desktop.platform.browser.DesktopSourceBrowserSession.Phase.Ready
                ) {
                    delay(20)
                }
            }
            val firstBrowser = edt {
                java.awt.Window.getWindows().filterIsInstance<ComposeWindow>().single {
                    it.isDisplayable && it !== primaryWindow && tag(it, "source-browser-return") != null
                }
            }
            val beforeOrdinaryReturn = catalogCalls.get()
            click(firstBrowser, "source-browser-return")
            withTimeout(20_000) { while (controller.activeSession.value != null) delay(20) }
            withTimeout(5_000) {
                while (!edt { entry(primaryWindow)?.config?.getOrNull(SemanticsProperties.Focused) == true }) delay(20)
            }
            assertEquals(beforeOrdinaryReturn, catalogCalls.get(), "Ordinary Return must not refresh the source query")
            edt {
                assertTrue(
                    requireNotNull(
                        requireNotNull(entry(primaryWindow)).config[SemanticsActions.OnClick].action,
                    ).invoke(),
                )
            }
            withTimeout(20_000) {
                while (controller.activeSession.value?.state?.value?.phase !=
                    mihon.desktop.platform.browser.DesktopSourceBrowserSession.Phase.Ready
                ) {
                    delay(20)
                }
            }
            val session = requireNotNull(controller.activeSession.value)
            val browser = edt {
                java.awt.Window.getWindows().filterIsInstance<ComposeWindow>().single {
                    it.isDisplayable && it !== primaryWindow && tag(it, "source-browser-clear") != null
                }.apply {
                    focusableWindowState = false
                    isAutoRequestFocus = false
                    setLocation(-20_000, -20_000)
                    isVisible = true
                    renderImmediately()
                }
            }
            val canvas = edt {
                descendants(browser).filterIsInstance<Canvas>().single {
                    it.javaClass.simpleName ==
                        "BrowserCanvasPeer"
                }
            }
            val canvasHandle = edt { Pointer.nativeValue(Native.getComponentPointer(canvas)) }
            val viewportBounds = edt { canvas.bounds }
            val evidence = File(
                "build/reports/source-browser-clear-compositor/${System.currentTimeMillis()}",
            ).absoluteFile.apply {
                mkdirs()
            }
            capture = WindowFrames(browser)
            val before = withTimeout(8_000) { capture.await { it.redCenter() } }
            before.write(evidence.resolve("before.png"))
            val requestsBefore = pageCalls.get()
            click(browser, "source-browser-clear")
            withTimeout(5_000) { while (edt { tag(browser, "source-browser-clear-confirm") == null }) delay(20) }
            delay(400) // Let the real modal fade/layout settle before its compositor assertion.
            edt { browser.renderImmediately() }
            val dialog = withTimeout(5_000) { capture.await { it.timestamp > before.timestamp } }
            dialog.write(evidence.resolve("confirmation.png"))
            assertFalse(dialog.redCenter(), "The actual native web surface must not cover the confirmation: $evidence")
            assertTrue(
                dialog.lightGlyphs() > 30,
                "Actual confirmation text/buttons must paint in the owned compositor frame",
            )
            click(browser, "source-browser-clear-dismiss")
            val restored = withTimeout(5_000) { capture.await { it.timestamp > dialog.timestamp && it.redCenter() } }
            restored.write(evidence.resolve("after-cancel.png"))
            assertSame(session, controller.activeSession.value)
            assertSame(
                canvas,
                edt {
                    descendants(browser).filterIsInstance<Canvas>().single {
                        it.javaClass.simpleName ==
                            "BrowserCanvasPeer"
                    }
                },
            )
            assertEquals(canvasHandle, edt { Pointer.nativeValue(Native.getComponentPointer(canvas)) })
            assertTrue(edt { canvas.isShowing })
            assertEquals(viewportBounds, edt { canvas.bounds })
            assertEquals(
                requestsBefore,
                pageCalls.get(),
                "Cancel must restore the original no-store document without reloading",
            )
            assertEquals(200, status("/test/source-browser/site/catalog"))
            click(browser, "source-browser-clear")
            withTimeout(5_000) { while (edt { tag(browser, "source-browser-clear-confirm") == null }) delay(20) }
            click(browser, "source-browser-clear-confirm")
            withTimeout(20_000) { while (controller.activeSession.value != null) delay(20) }
            assertEquals(401, status("/test/source-browser/site/catalog"))
            assertFalse(edt { browser.isDisplayable })
            withTimeout(5_000) {
                while (!edt { entry(primaryWindow)?.config?.getOrNull(SemanticsProperties.Focused) == true }) delay(20)
            }
            println("SOURCE_BROWSER_CLEAR_COMPOSITOR $evidence")
        } finally {
            capture?.close()
            controller.closeAndJoin()
            app.cancel()
            withTimeout(10_000) { app.join() }
            scope.cancel()
            fixture.close()
            server.stop(0)
            context.closeAndJoin()
            Injekt = previous
        }
    }

    private fun entry(window: ComposeWindow): SemanticsNode? {
        fun flatten(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::flatten)
        val description = MR.strings.action_open_in_web_view.localized()
        return window.semanticsOwners.flatMap { flatten(it.rootSemanticsNode) }.firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) && flatten(node).any {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(description) == true
            }
        }
    }

    private fun click(window: ComposeWindow, name: String) = edt {
        assertTrue(requireNotNull(requireNotNull(tag(window, name)).config[SemanticsActions.OnClick].action).invoke())
    }
    private fun tag(window: ComposeWindow, name: String): SemanticsNode? {
        fun flatten(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::flatten)
        return window.semanticsOwners.flatMap { flatten(it.rootSemanticsNode) }.singleOrNull {
            it.config.getOrNull(SemanticsProperties.TestTag) == name
        }
    }
    private fun descendants(component: Component): List<Component> = listOf(component) +
        if (component is Container) component.components.flatMap(::descendants) else emptyList()
    private fun <T> edt(action: () -> T): T {
        val task = FutureTask(Callable(action))
        SwingUtilities.invokeAndWait(task)
        return task.get()
    }

    private class Frame(val width: Int, val height: Int, val timestamp: Long, val pixels: ByteArray) {
        fun redCenter(): Boolean {
            val i = ((height / 2) * width + width / 2) * 4
            return (pixels[i + 2].toInt() and 255) > 180 && (pixels[i + 1].toInt() and 255) < 100 &&
                (pixels[i].toInt() and 255) < 100
        }
        fun lightGlyphs(): Int {
            var count = 0
            for (y in height / 4 until height * 3 / 4) {
                for (x in width / 4 until width * 3 / 4) {
                    val i = (y * width + x) * 4
                    if ((pixels[i].toInt() and 255) > 180 && (pixels[i + 1].toInt() and 255) > 180 &&
                        (pixels[i + 2].toInt() and 255) > 180
                    ) {
                        count++
                    }
                }
            }
            return count
        }
        fun write(file: File) {
            val image = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
            for (y in 0 until height) {
                for (x in 0 until width) {
                    val i = (y * width + x) * 4
                    image.setRGB(
                        x,
                        y,
                        ((pixels[i + 2].toInt() and 255) shl 16) or ((pixels[i + 1].toInt() and 255) shl 8) or
                            (pixels[i].toInt() and 255),
                    )
                }
            }
            ImageIO.write(image, "png", file)
        }
    }
    private class WindowFrames(window: ComposeWindow) : AutoCloseable {
        private val latest = AtomicReference<Frame?>()
        private val failed = AtomicReference<Throwable?>()
        private val process: Process
        private val reader: Thread
        init {
            val helper = File("artifacts/diagnostics/compositor-native/reader-compositor.exe").absoluteFile
            check(helper.isFile) { "Build the existing compositor helper first" }
            val hwnd = edtStatic { Pointer.nativeValue(Native.getComponentPointer(window)) }
            process =
                ProcessBuilder(helper.path, "0x${hwnd.toString(16)}", ProcessHandle.current().pid().toString(), "20")
                    .redirectError(ProcessBuilder.Redirect.INHERIT).start()
            reader = Thread {
                try {
                    DataInputStream(process.inputStream).use { input ->
                        while (true) {
                            val magic = try {
                                Integer.reverseBytes(input.readInt())
                            } catch (_: EOFException) {
                                break
                            }
                            check(magic == 0x4d574743)
                            val width = Integer.reverseBytes(input.readInt())
                            val height = Integer.reverseBytes(input.readInt())
                            check(Integer.reverseBytes(input.readInt()) == width)
                            check(Integer.reverseBytes(input.readInt()) == height)
                            val timestamp = java.lang.Long.reverseBytes(input.readLong())
                            check(width in 1..4096 && height in 1..4096)
                            val bytes = ByteArray(width * height * 4)
                            input.readFully(bytes)
                            latest.set(Frame(width, height, timestamp, bytes))
                        }
                    }
                } catch (error: Throwable) {
                    failed.set(error)
                }
            }.apply {
                isDaemon = true
                start()
            }
        }
        suspend fun await(predicate: (Frame) -> Boolean): Frame {
            while (true) {
                failed.get()?.let { throw it }
                latest.get()?.takeIf(predicate)?.let { return it }
                delay(20)
            }
        }
        override fun close() {
            process.destroy()
            if (!process.waitFor(3, TimeUnit.SECONDS)) process.destroyForcibly()
            reader.join(3_000)
        }
        private fun <T> edtStatic(action: () -> T): T {
            val task = FutureTask(Callable(action))
            SwingUtilities.invokeAndWait(task)
            return task.get()
        }
    }
}
