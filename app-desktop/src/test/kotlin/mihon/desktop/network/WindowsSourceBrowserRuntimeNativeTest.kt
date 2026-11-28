package mihon.desktop.network

import com.sun.jna.Library
import com.sun.jna.Native
import kotlinx.coroutines.runBlocking
import mihon.desktop.platform.DesktopPlatformPaths
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

@Tag("native-window")
class WindowsSourceBrowserRuntimeNativeTest {
    @Test
    fun `compatible bridge with unavailable runtime fails before native host or profile creation`(
        @TempDir root: File,
    ) = runBlocking {
        val resources =
            File(checkNotNull(System.getProperty("mihon.sourceBrowser.testFixtures.dir")), "runtime-missing")
        val probe = Native.load(
            resources.resolve("mihon-source-browser.dll").absolutePath,
            RuntimeFixtureProbe::class.java,
        )
        val paths = DesktopPlatformPaths.resolve(
            "Windows",
            root.path,
            mapOf(
                "APPDATA" to root.path,
                "LOCALAPPDATA" to root.path,
            ),
        )
        repeat(2) {
            val result = WindowsSourceBrowserHost.open(paths, resourceDirectory = resources, visible = false)
            assertEquals(
                WindowsSourceBrowserHost.Reason.RuntimeMissing,
                (result as WindowsSourceBrowserHost.OpenResult.Unavailable).reason,
            )
            assertEquals(0, probe.fixture_open_calls())
            assertFalse(paths.configDir.resolve("source-browser").exists())
        }
    }
}

@Suppress("ktlint:standard:function-naming")
private interface RuntimeFixtureProbe : Library {
    fun fixture_open_calls(): Int
}
