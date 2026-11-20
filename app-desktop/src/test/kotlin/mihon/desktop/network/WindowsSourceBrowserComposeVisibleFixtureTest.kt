package mihon.desktop.network

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.window.launchApplication
import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.platform.win32.User32
import com.sun.jna.platform.win32.WinUser
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mihon.desktop.DesktopUiDependencies
import mihon.desktop.LocalDesktopUiDependencies
import mihon.desktop.di.inMemoryDesktopPreferenceStore
import mihon.desktop.di.initDesktopDIForTest
import mihon.desktop.platform.DesktopPlatformPaths
import mihon.desktop.platform.browser.DesktopSourceBrowserSession
import mihon.desktop.ui.browser.DesktopSourceBrowserWindow
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.awt.Canvas
import java.awt.Component
import java.awt.Container
import java.awt.KeyboardFocusManager
import java.awt.Window
import java.io.ByteArrayInputStream
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.FutureTask
import javax.imageio.ImageIO
import javax.swing.SwingUtilities

/** Explicit manual candidate: the actual production Compose Window and Canvas adapter, never a normal test side effect. */
@Tag("native-window")
@Tag("source-browser-visible-fixture")
class WindowsSourceBrowserComposeVisibleFixtureTest {
    @Test
    fun `visible neutral input page uses the production Compose browser window`() = runBlocking {
        val id = checkNotNull(System.getProperty("mihon.sourceBrowser.fixture.id"))
        require(id.matches(Regex("[A-Za-z0-9_-]{1,80}")))
        val root = File(checkNotNull(System.getProperty("mihon.sourceBrowser.fixture.root")), id).canonicalFile
        check(!root.exists()) { "A visible Compose fixture requires a fresh dedicated profile" }
        val context = initDesktopDIForTest(root.resolve("ui"), inMemoryDesktopPreferenceStore())
        val holdPageResponse = java.lang.Boolean.getBoolean("mihon.sourceBrowser.holdPageResponse")
        val fixture = SourceBrowserInputFixture(holdPageResponse)
        val paths = DesktopPlatformPaths.resolve(
            "Windows",
            root.resolve("browser").path,
            mapOf(
                "APPDATA" to root.path,
                "LOCALAPPDATA" to root.path,
            ),
        )
        val resources = if (System.getProperty("mihon.sourceBrowser.visibleDiagnostics").toBoolean()) {
            File(checkNotNull(System.getProperty("mihon.sourceBrowser.testFixtures.dir")), "browser")
        } else {
            null
        }
        val session = DesktopSourceBrowserSession.createWindowsFixture(
            paths,
            fixture.url.toHttpUrl(),
            resources,
        ) { host ->
            // This neutral fixture has no session committer. It never claims SB-02 persistence.
            println("SB01_COMPOSE_RETURN nativeReady=${host.state().ready} fixtureOnly=true")
        }
        val closed = CompletableDeferred<Unit>()
        val dependencies = DesktopUiDependencies.fromInjekt()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        fixture.markWindowOpenRequested()
        val app = scope.launchApplication {
            CompositionLocalProvider(LocalDesktopUiDependencies provides dependencies) {
                DesktopSourceBrowserWindow(session) {
                    closed.complete(Unit)
                    exitApplication()
                }
            }
        }
        var terminal = "failure"
        try {
            if (!holdPageResponse) awaitBrowserReady(session)
            val api = resources?.let { diagnostics ->
                Native.load(
                    diagnostics.resolve("mihon-source-browser.dll").absolutePath,
                    ComposeVisibleMetadataApi::class.java,
                )
            }
            if (api != null) {
                fixture.metadataProvider = {
                    val bytes = ByteArray(16 * 1024)
                    val size = api.sb_test_host_shape_metadata(bytes, bytes.size)
                    if (size > 0) {
                        val native = Json.parseToJsonElement(
                            bytes.decodeToString(0, size, throwOnInvalidSequence = true),
                        ).jsonObject
                        val snapshot = session.state.value
                        val awtFocus = FutureTask(
                            Callable {
                                val owner = KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner
                                val canvas = Window.getWindows().flatMap(::descendants).filterIsInstance<Canvas>()
                                    .singleOrNull { it.javaClass.simpleName == "BrowserCanvasPeer" }
                                val window = canvas?.let(SwingUtilities::getWindowAncestor)
                                val group = canvas?.focusCycleRootAncestor
                                val policy = group?.focusTraversalPolicy
                                val guiThreadId = native.getValue("parentThread").jsonPrimitive.int
                                val gui = WinUser.GUITHREADINFO()
                                val guiRead = User32.INSTANCE.GetGUIThreadInfo(guiThreadId, gui)
                                mapOf(
                                    "awtFocusOwnerClass" to JsonPrimitive(owner?.javaClass?.name ?: ""),
                                    "awtFocusOwnerName" to JsonPrimitive(owner?.name ?: ""),
                                    "awtFocusOwnerFocusable" to JsonPrimitive(owner?.isFocusable == true),
                                    "awtCanvasFocusOwner" to JsonPrimitive(canvas?.isFocusOwner == true),
                                    "awtCanvasFocusable" to JsonPrimitive(canvas?.isFocusable == true),
                                    "awtCanvasHwnd" to JsonPrimitive(
                                        canvas?.takeIf {
                                            it.isDisplayable
                                        }?.let { Pointer.nativeValue(Native.getComponentPointer(it)) }
                                            ?: 0L,
                                    ),
                                    "awtWindowHwnd" to JsonPrimitive(
                                        window?.takeIf {
                                            it.isDisplayable
                                        }?.let { Pointer.nativeValue(Native.getComponentPointer(it)) }
                                            ?: 0L,
                                    ),
                                    "awtWindowActive" to JsonPrimitive(window?.isActive == true),
                                    "awtTraversalFirstClass" to
                                        JsonPrimitive(policy?.getFirstComponent(group)?.javaClass?.name ?: ""),
                                    "awtTraversalLastClass" to
                                        JsonPrimitive(policy?.getLastComponent(group)?.javaClass?.name ?: ""),
                                    "osGuiThreadInfoRead" to JsonPrimitive(guiRead),
                                    "osGuiThreadId" to JsonPrimitive(guiThreadId),
                                    "osFocusHwnd" to
                                        JsonPrimitive(if (guiRead) Pointer.nativeValue(gui.hwndFocus?.pointer) else 0L),
                                    "osForegroundHwnd" to
                                        JsonPrimitive(
                                            Pointer.nativeValue(User32.INSTANCE.GetForegroundWindow()?.pointer),
                                        ),
                                )
                            },
                        )
                        SwingUtilities.invokeAndWait(awtFocus)
                        JsonObject(
                            native + awtFocus.get() + mapOf(
                                "phase" to JsonPrimitive(snapshot.phase.name),
                                "pageWaitingForRelease" to JsonPrimitive(fixture.pageWaitingForRelease),
                                "focusExitSerial" to JsonPrimitive(snapshot.focusExitSerial),
                                "focusExitDirection" to JsonPrimitive(snapshot.focusExitDirection),
                            ),
                        ).toString()
                    } else {
                        null
                    }
                }
            }
            if (holdPageResponse) {
                checkNotNull(api) { "The held fixture requires native diagnostics to identify its window" }
                withTimeout(15_000) { while (!fixture.pageWaitingForRelease) delay(25) }
            }
            println(
                "SB01_COMPOSE_VISIBLE_READY pid=${ProcessHandle.current().pid()} " +
                    "java=${ProcessHandle.current().info().command().orElse("unknown")} " +
                    "profile=${paths.configDir.resolve("source-browser/webview2").canonicalPath} " +
                    "titleHost=${session.displayHost} url=${fixture.url} close=${fixture.closeUrl} " +
                    "metadata=${fixture.metadataUrl} events=${fixture.eventsUrl} " +
                    "release=${if (holdPageResponse) fixture.releaseUrl else "disabled"} timeoutSeconds=180",
            )
            System.out.flush()
            if (holdPageResponse) awaitBrowserReady(session)
            if (api != null) awaitInternalPreview(fixture, api)
            terminal = withTimeoutOrNull(180_000) {
                while (!closed.isCompleted) {
                    if (fixture.closeRequested.isCompleted) session.returnToApp()
                    delay(50)
                }
                if (fixture.closeRequested.isCompleted) "page-close" else "compose-or-native-return"
            } ?: "timeout"
        } finally {
            println(
                "SB01_COMPOSE_VISIBLE_TERMINAL reason=$terminal state=${session.state.value} events=${fixture.observations()}",
            )
            fixture.metadataProvider = null
            try {
                withTimeout(35_000) { session.closeAndJoin() }
                withTimeout(10_000) { app.join() }
                println(
                    "SB01_COMPOSE_VISIBLE_CLOSED pid=${ProcessHandle.current().pid()} phase=${session.state.value.phase}",
                )
            } finally {
                fixture.close()
                scope.cancel()
                context.closeAndJoin()
            }
        }
    }

    private suspend fun awaitBrowserReady(session: DesktopSourceBrowserSession) {
        withTimeout(30_000) {
            while (session.state.value.phase == DesktopSourceBrowserSession.Phase.Opening) delay(25)
        }
        check(session.state.value.phase == DesktopSourceBrowserSession.Phase.Ready) {
            "Compose browser did not reach Ready: ${session.state.value}"
        }
    }

    private suspend fun awaitInternalPreview(fixture: SourceBrowserInputFixture, api: ComposeVisibleMetadataApi) {
        withTimeout(10_000) { while (!fixture.pageReady) delay(25) }
        val png = ByteArray(8 * 1024 * 1024)
        val size = api.sb_test_presentation_preview(png, png.size)
        check(size > 0) { "WebView2 internal preview failed: $size" }
        val image = checkNotNull(ImageIO.read(ByteArrayInputStream(png, 0, size))) {
            "WebView2 internal preview returned an invalid PNG"
        }
        val background = image.getRGB(image.width * 7 / 8, image.height / 16) and 0xffffff
        val darkSamples = (0 until image.height step 12).sumOf { y ->
            (0 until image.width step 12).count { x ->
                val rgb = image.getRGB(x, y)
                val red = (rgb shr 16) and 255
                val green = (rgb shr 8) and 255
                val blue = rgb and 255
                red < 80 && green < 100 && blue < 130
            }
        }
        println(
            "SB01_COMPOSE_INTERNAL_PREVIEW bytes=$size width=${image.width} height=${image.height} " +
                "background=${background.toString(16)} darkSamples=$darkSamples",
        )
        check(background == 0xf8fafc && darkSamples > 0) { "Internal preview did not contain the neutral fixture" }
    }

    private fun descendants(component: Component): List<Component> = listOf(component) +
        if (component is Container) component.components.flatMap(::descendants) else emptyList()
}

@Suppress("ktlint:standard:function-naming")
private interface ComposeVisibleMetadataApi : Library {
    fun sb_test_host_shape_metadata(output: ByteArray, capacity: Int): Int
    fun sb_test_presentation_preview(output: ByteArray, capacity: Int): Int
}
