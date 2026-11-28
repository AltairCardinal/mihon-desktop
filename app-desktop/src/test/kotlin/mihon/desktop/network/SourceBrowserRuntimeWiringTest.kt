package mihon.desktop.network

import kotlinx.coroutines.runBlocking
import mihon.desktop.DesktopUiDependencies
import mihon.desktop.di.inMemoryDesktopPreferenceStore
import mihon.desktop.di.initDesktopDIForTest
import mihon.desktop.ui.browse.SourceBrowserEntryPort
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.Isolated
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File

@Isolated
class SourceBrowserRuntimeWiringTest {
    @Test
    fun `real profile dependencies bind the shared ordinary browser entry`(@TempDir root: File) = runBlocking {
        val owner = initDesktopDIForTest(root, inMemoryDesktopPreferenceStore())
        try {
            val dependencies = DesktopUiDependencies.fromInjekt()
            assertNotNull(dependencies.sourceBrowserEntry)
            assertSame(Injekt.get<SourceBrowserEntryPort>(), dependencies.sourceBrowserEntry)
        } finally {
            owner.closeAndJoin()
        }
    }
}
