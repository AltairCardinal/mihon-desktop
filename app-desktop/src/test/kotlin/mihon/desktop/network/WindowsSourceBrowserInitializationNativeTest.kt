package mihon.desktop.network

import com.sun.jna.Library
import com.sun.jna.Native
import kotlinx.coroutines.runBlocking
import mihon.desktop.platform.DesktopPlatformPaths
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption

@Tag("native-window")
class WindowsSourceBrowserInitializationNativeTest {
    @Test
    fun `mandatory initialization error rejects ready cookie manager and releases actual host`(@TempDir root: File) =
        runBlocking {
            val resources =
                File(checkNotNull(System.getProperty("mihon.sourceBrowser.testFixtures.dir")), "initialization-error")
            val probe = Native.load(
                resources.resolve("mihon-source-browser.dll").absolutePath,
                InitializationProbe::class.java,
            )
            val paths = DesktopPlatformPaths.resolve(
                "Windows",
                root.path,
                mapOf(
                    "APPDATA" to root.path,
                    "LOCALAPPDATA" to root.path,
                ),
            )
            val result = WindowsSourceBrowserHost.open(paths, visible = false, resourceDirectory = resources)
            try {
                val unavailable = assertInstanceOf(WindowsSourceBrowserHost.OpenResult.Unavailable::class.java, result)
                assertEquals(WindowsSourceBrowserHost.Reason.InitializationFailed, unavailable.reason)
                assertEquals(
                    1,
                    probe.fixture_initialization_injections(),
                    "The actual engine must reach ready before controlled failure",
                )
                assertEquals(
                    0,
                    probe.fixture_ready_after_error(),
                    "State must not report ready after a mandatory error",
                )
                FileChannel.open(
                    paths.configDir.resolve("source-browser/webview2/.mihon-browser.lock").toPath(),
                    StandardOpenOption.READ,
                    StandardOpenOption.WRITE,
                ).use { channel -> requireNotNull(channel.tryLock()).use { } }
            } finally {
                if (result is WindowsSourceBrowserHost.OpenResult.Opened) result.host.close()
                if (result is WindowsSourceBrowserHost.OpenResult.CleanupPending) result.host.close()
            }
        }
}

@Suppress("ktlint:standard:function-naming")
private interface InitializationProbe : Library {
    fun fixture_initialization_injections(): Int
    fun fixture_ready_after_error(): Int
}
