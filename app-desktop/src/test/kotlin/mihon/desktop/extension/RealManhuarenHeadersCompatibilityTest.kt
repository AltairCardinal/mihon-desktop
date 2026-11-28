package mihon.desktop.extension

import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mihon.desktop.di.inMemoryDesktopPreferenceStore
import mihon.desktop.di.initDesktopDIForTest
import mihon.desktop.platform.DesktopPlatformPaths
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.Isolated
import tachiyomi.domain.source.service.SourceManager
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.security.MessageDigest

@Isolated
@Tag("real-source-account")
class RealManhuarenHeadersCompatibilityTest {
    @Test
    fun `installed Manhuaren generates its JSON request headers on the desktop runtime`(@TempDir root: File) =
        runBlocking {
            Sb07RealExtensionFixture.isolatePreferences()
            val previousInjekt = Injekt
            val profile = initDesktopDIForTest(root, inMemoryDesktopPreferenceStore())
            try {
                val original = File(
                    checkNotNull(System.getenv("MANHUAREN_BROWSER_JAR")) {
                        "Set MANHUAREN_BROWSER_JAR to the installed Manhuaren 1.4.19 JAR"
                    },
                )
                assertEquals(
                    SHA256,
                    MessageDigest.getInstance("SHA-256").digest(original.readBytes()).joinToString("") {
                        "%02x".format(it)
                    },
                )
                val directory = Injekt.get<DesktopPlatformPaths>().extensionsDir
                val runtime = original.copyTo(directory.resolve("$PACKAGE.jar"))
                writeExtensionMeta(
                    runtime,
                    ExtensionMeta(
                        pkgName = PACKAGE,
                        versionCode = 104019,
                        versionName = "1.4.19",
                        artifactSha256 = SHA256,
                        name = "Manhuaren",
                        language = "zh",
                        extensionClass = "keiyoushi.source.Generated",
                        strictProvider = true,
                    ),
                )
                Injekt.get<DesktopExtensionManager>().loadAll()
                val source = Injekt.get<SourceManager>().get(SOURCE_ID) as HttpSource
                val headers = source.headers
                val device = Json.parseToJsonElement(checkNotNull(headers["X-Yq-Yqci"])).jsonObject
                assertEquals("7.0.1", device.getValue("av").jsonPrimitive.content)
                assertEquals("dm5", device.getValue("cl").jsonPrimitive.content)
                assertFalse(checkNotNull(headers["X-Yq-Yqci"]).isBlank())
                assertEquals("-1", headers["X-Yq-Key"])
            } finally {
                profile.closeAndJoin()
                Injekt = previousInjekt
            }
        }

    private companion object {
        const val PACKAGE = "eu.kanade.tachiyomi.extension.zh.manhuaren"
        const val SOURCE_ID = 3_616_827_811_449_702_173L
        const val SHA256 = "ca6311f55a9cbf6f2978f26136a943380dcc6d975db94961e0abe7561276b82c"
    }
}
