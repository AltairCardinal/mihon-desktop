package mihon.desktop.network

import com.sun.jna.Library
import com.sun.jna.Native
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import mihon.desktop.platform.DesktopPlatformPaths
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.io.File
import java.util.concurrent.atomic.AtomicReference

/** Explicit manual fixture in the existing native runner. Never selected by the normal native tag alone. */
@Tag("native-window")
@Tag("source-browser-visible-fixture")
class WindowsSourceBrowserVisibleFixtureTest {
    @Test
    fun `visible neutral input fixture closes through its own production host`() = runBlocking {
        val id = checkNotNull(System.getProperty("mihon.sourceBrowser.fixture.id"))
        require(id.matches(Regex("[A-Za-z0-9_-]{1,80}")))
        val root = File(checkNotNull(System.getProperty("mihon.sourceBrowser.fixture.root")), id).canonicalFile
        check(!root.exists()) { "Visible fixture requires a fresh dedicated profile" }
        val paths = DesktopPlatformPaths.resolve(
            "Windows",
            root.path,
            mapOf(
                "APPDATA" to root.path,
                "LOCALAPPDATA" to root.path,
            ),
        )
        val metadataApi = AtomicReference<VisiblePresentationMetadataApi?>()
        val fixture = SourceBrowserInputFixture()
        val close = fixture.closeRequested
        fixture.metadataProvider = {
            metadataApi.get()?.let { api ->
                val buffer = ByteArray(16 * 1024)
                val length = api.sb_test_presentation_metadata(buffer, buffer.size)
                if (length > 0) buffer.decodeToString(0, length, throwOnInvalidSequence = true) else null
            }
        }
        try {
            val url = fixture.url
            val profile = paths.configDir.resolve("source-browser/webview2").canonicalPath
            val pid = ProcessHandle.current().pid()
            val javaExecutable = ProcessHandle.current().info().command().orElse("unknown")
            println(
                "SB01_VISIBLE_READY pid=$pid java=$javaExecutable profile=$profile " +
                    "url=$url title=Mihon — 图源网页 close=${fixture.closeUrl} events=${fixture.eventsUrl} timeoutSeconds=180",
            )
            System.out.flush()
            val diagnostics = System.getProperty("mihon.sourceBrowser.visibleDiagnostics").toBoolean()
            val diagnosticResources = if (diagnostics) {
                File(checkNotNull(System.getProperty("mihon.sourceBrowser.testFixtures.dir")), "browser")
            } else {
                null
            }
            val host = assertInstanceOf(
                WindowsSourceBrowserHost.OpenResult.Opened::class.java,
                if (diagnosticResources == null) {
                    WindowsSourceBrowserHost.open(paths, visible = true)
                } else {
                    WindowsSourceBrowserHost.open(paths, visible = true, resourceDirectory = diagnosticResources)
                },
            ).host
            try {
                println("SB01_VISIBLE_BROWSER pid=${host.state().browserPid} runtime=${host.runtimeVersion}")
                System.out.flush()
                host.navigate(url.toHttpUrl())
                if (diagnosticResources != null) {
                    withTimeout(10_000) { while (host.state().navigations < 1) delay(10) }
                    val api = Native.load(
                        diagnosticResources.resolve("mihon-source-browser.dll").absolutePath,
                        VisiblePresentationMetadataApi::class.java,
                    )
                    val buffer = ByteArray(16 * 1024)
                    val length = api.sb_test_presentation_metadata(buffer, buffer.size)
                    check(length > 0) { "Visible metadata failed: $length" }
                    println(
                        "SB01_VISIBLE_PRESENTATION_METADATA ${buffer.decodeToString(
                            0,
                            length,
                            throwOnInvalidSequence = true,
                        )}",
                    )
                    System.out.flush()
                    metadataApi.set(api)
                }
                val terminal = withTimeoutOrNull(180_000) {
                    while (!close.isCompleted && !host.state().returnRequested) delay(100)
                    if (close.isCompleted) "page-close" else "native-return"
                }
                println("SB01_VISIBLE_TERMINAL reason=${terminal ?: "timeout"} events=${fixture.observations()}")
            } finally {
                metadataApi.set(null)
                host.close()
            }
            println("SB01_VISIBLE_CLOSED pid=${ProcessHandle.current().pid()} profile=$profile")
        } finally {
            fixture.close()
        }
    }
}

@Suppress("ktlint:standard:function-naming")
private interface VisiblePresentationMetadataApi : Library {
    fun sb_test_presentation_metadata(output: ByteArray, capacity: Int): Int
}
