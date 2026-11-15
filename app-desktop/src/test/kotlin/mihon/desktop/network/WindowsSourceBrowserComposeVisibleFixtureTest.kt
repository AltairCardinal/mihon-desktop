package mihon.desktop.network

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.window.launchApplication
import com.sun.jna.Library
import com.sun.jna.Native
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
import kotlinx.serialization.json.jsonObject
import mihon.desktop.DesktopUiDependencies
import mihon.desktop.LocalDesktopUiDependencies
import mihon.desktop.di.inMemoryDesktopPreferenceStore
import mihon.desktop.di.initDesktopDIForTest
import mihon.desktop.platform.DesktopPlatformPaths
import mihon.desktop.platform.browser.WindowsSourceBrowserSession
import mihon.desktop.ui.browser.DesktopSourceBrowserWindow
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.io.File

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
        val fixture = SourceBrowserInputFixture()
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
        val session = WindowsSourceBrowserSession.create(paths, fixture.url.toHttpUrl(), resources) { host ->
            // This neutral fixture has no session committer. It never claims SB-02 persistence.
            println("SB01_COMPOSE_RETURN nativeReady=${host.state().ready} fixtureOnly=true")
        }
        val closed = CompletableDeferred<Unit>()
        val dependencies = DesktopUiDependencies.fromInjekt()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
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
            withTimeout(30_000) {
                while (session.state.value.phase == WindowsSourceBrowserSession.Phase.Opening) delay(25)
            }
            check(session.state.value.phase == WindowsSourceBrowserSession.Phase.Ready) {
                "Compose browser did not reach Ready: ${session.state.value}"
            }
            if (resources != null) {
                val api = Native.load(
                    resources.resolve("mihon-source-browser.dll").absolutePath,
                    ComposeVisibleMetadataApi::class.java,
                )
                fixture.metadataProvider = {
                    val bytes = ByteArray(16 * 1024)
                    val size = api.sb_test_host_shape_metadata(bytes, bytes.size)
                    if (size > 0) {
                        val native = Json.parseToJsonElement(
                            bytes.decodeToString(0, size, throwOnInvalidSequence = true),
                        ).jsonObject
                        val snapshot = session.state.value
                        JsonObject(
                            native + mapOf(
                                "phase" to JsonPrimitive(snapshot.phase.name),
                                "focusExitSerial" to JsonPrimitive(snapshot.focusExitSerial),
                                "focusExitDirection" to JsonPrimitive(snapshot.focusExitDirection),
                            ),
                        ).toString()
                    } else {
                        null
                    }
                }
            }
            println(
                "SB01_COMPOSE_VISIBLE_READY pid=${ProcessHandle.current().pid()} " +
                    "java=${ProcessHandle.current().info().command().orElse("unknown")} " +
                    "profile=${paths.configDir.resolve("source-browser/webview2").canonicalPath} " +
                    "titleHost=${session.displayHost} url=${fixture.url} close=${fixture.closeUrl} " +
                    "metadata=${fixture.metadataUrl} events=${fixture.eventsUrl} timeoutSeconds=180",
            )
            System.out.flush()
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
}

@Suppress("ktlint:standard:function-naming")
private interface ComposeVisibleMetadataApi : Library {
    fun sb_test_host_shape_metadata(output: ByteArray, capacity: Int): Int
}
