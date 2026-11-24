package mihon.desktop.extension

import android.app.Application
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.WString
import com.sun.jna.ptr.PointerByReference
import com.sun.jna.win32.StdCallLibrary
import com.sun.jna.win32.W32APIOptions
import dev.mihon.injekt.patchInjekt
import eu.kanade.tachiyomi.network.NetworkHelper
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mihon.desktop.domain.DesktopNotificationService
import mihon.desktop.platform.DesktopTestProfile
import mihon.desktop.platform.IsolatedDesktopPreferences
import okhttp3.OkHttpClient
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.addSingleton
import uy.kohesive.injekt.api.get
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.prefs.Preferences

/** Fixed original upstream bytes; callers must install test DI before constructing a source. */
internal object Sb07RealExtensionFixture {
    const val SIGNER = "9add655a78e96c4ec7a53ef89dccb557cb5d767489fac5e785d671a5a75d4da2"
    val versions = linkedMapOf(
        "hanabimanga" to "1.6.7",
        "zaimanhua" to "1.6.2",
        "tongli" to "1.6.1",
        "jinmantiantang" to "1.6.64",
        "picacomic" to "1.6.14",
        "komiic" to "1.6.11",
        "noyacg" to "1.6.8",
        "creativecomic" to "1.6.4",
    )

    val repositoryRoot: Path = generateSequence(Path.of("").toAbsolutePath()) { it.parent }
        .first { Files.isDirectory(it.resolve("app-desktop")) && Files.isDirectory(it.resolve("docs")) }

    @Suppress("ktlint:standard:function-naming") // Win32 export names.
    private interface CredentialApi : StdCallLibrary {
        fun CredReadW(target: WString, type: Int, flags: Int, credential: PointerByReference): Boolean
        fun CredFree(credential: Pointer)
    }

    internal data class WindowsTestCredential(val username: String, val password: String) {
        override fun toString() = "WindowsTestCredential(<redacted>)"
    }

    fun readWindowsTestCredential(target: String): WindowsTestCredential {
        require(target in setOf("Mihon-Test-Zaimanhua", "Mihon-Test-Komiic", "Mihon-Test-CCC"))
        check(Native.POINTER_SIZE == 8 && System.getProperty("os.name").startsWith("Windows"))
        val api = Native.load("Advapi32", CredentialApi::class.java, W32APIOptions.UNICODE_OPTIONS)
        val result = PointerByReference()
        check(api.CredReadW(WString(target), 1, 0, result)) { "Dedicated test credential is unavailable" }
        val credential = result.value
        try {
            // Windows x64 CREDENTIALW layout. These dedicated generic entries use UTF-16LE blobs.
            val size = credential.getInt(32)
            check(size in 2..65_536 && size % 2 == 0)
            val username = credential.getPointer(72).getWideString(0)
            val bytes = credential.getPointer(40).getByteArray(0, size)
            return try {
                WindowsTestCredential(username, String(bytes, Charsets.UTF_16LE))
            } finally {
                bytes.fill(0)
            }
        } finally {
            api.CredFree(credential)
        }
    }

    /** Process lifetime isolation: java.util.prefs selects its backend only once. */
    @Synchronized
    fun isolatePreferences() {
        if (DesktopTestProfile.root == null) {
            val parent = repositoryRoot.resolve(".test-tmp/sb07-profiles")
            Files.createDirectories(parent)
            val root = Files.createTempDirectory(parent, "worker-")
            DesktopTestProfile.configure(arrayOf("--test-mode", "--test-profile=$root"))
        }
        check(
            System.getProperty("java.util.prefs.PreferencesFactory") ==
                "mihon.desktop.platform.IsolatedDesktopPreferencesFactory",
        )
        check(Preferences.userRoot() is IsolatedDesktopPreferences) {
            "Refusing real source IDs outside the isolated process preference backend"
        }
    }

    fun artifact(slug: String, kind: String = "jar", version: String = versions.getValue(slug)): File {
        val name = "tachiyomi-zh.$slug-v$version.$kind"
        val manifest = Json.parseToJsonElement(
            Files.readString(
                repositoryRoot.resolve(
                    "app-desktop/src/test/resources/extensions/real/sb07-account-artifacts.provenance.json",
                ),
            ),
        ).jsonObject
        val record = manifest.getValue("artifacts").jsonArray.single {
            it.jsonObject.getValue("name").jsonPrimitive.content == name
        }.jsonObject
        val file = repositoryRoot.resolve(".test-tmp/sb07-real-extensions/$name").toFile()
        check(file.isFile) { "Run scripts/sb07-fetch-account-fixtures.py before SB07 tests" }
        check(file.length() == record.getValue("size").jsonPrimitive.content.toLong())
        val hash = MessageDigest.getInstance("SHA-256").digest(file.readBytes())
            .joinToString("") { "%02x".format(it) }
        check(hash == record.getValue("sha256").jsonPrimitive.content)
        return file
    }

    /** Match the existing real-extension fixture's fresh registrar before original source construction. */
    fun bindNetworkClient(client: OkHttpClient) {
        val application = Injekt.get<Application>()
        val json = Injekt.get<Json>()
        val notifications = Injekt.get<DesktopNotificationService>()
        patchInjekt()
        Injekt.addSingleton(application)
        Injekt.addSingleton(json)
        Injekt.addSingleton(notifications)
        Injekt.addSingleton(client)
        Injekt.addSingleton(NetworkHelper(client))
        check(Injekt.get<NetworkHelper>().client === client) { "Fixture network registration was not selected" }
    }

    fun load(slug: String, directory: File): List<LoadedExtension> {
        return loadFile(slug, versions.getValue(slug), artifact(slug), directory)
    }

    fun loadHistorical(slug: String, directory: File): List<LoadedExtension> {
        val manifest = Json.parseToJsonElement(
            Files.readString(
                repositoryRoot.resolve(
                    "app-desktop/src/test/resources/extensions/real/sb07-account-artifacts.provenance.json",
                ),
            ),
        ).jsonObject
        val record = manifest.getValue("historicalLocalInputs").jsonArray.single {
            it.jsonObject.getValue("slug").jsonPrimitive.content == slug
        }.jsonObject
        val file = repositoryRoot.resolve(
            ".test-tmp/sb07-real-extensions/${record.getValue("name").jsonPrimitive.content}",
        ).toFile()
        check(file.isFile && file.length() == record.getValue("size").jsonPrimitive.content.toLong()) {
            "Explicitly provide the pinned local historical input; no unsigned download fallback is allowed"
        }
        val hash = MessageDigest.getInstance("SHA-256").digest(file.readBytes())
            .joinToString("") { "%02x".format(it) }
        check(hash == record.getValue("sha256").jsonPrimitive.content)
        return loadFile(slug, record.getValue("version").jsonPrimitive.content, file, directory)
    }

    private fun loadFile(slug: String, version: String, original: File, directory: File): List<LoadedExtension> {
        check(DesktopTestProfile.root != null) { "Isolate process preferences before loading real source IDs" }
        directory.mkdirs()
        val file = File(directory, "$slug.jar")
        if (!DefaultJvmExtensionArtifactAdapter.adaptIfRequired(original, file)) {
            original.copyTo(file, overwrite = true)
        }
        writeExtensionMeta(
            file,
            ExtensionMeta(
                pkgName = "eu.kanade.tachiyomi.extension.zh.$slug",
                versionCode = 106000L + version.substringAfterLast('.').toLong(),
                versionName = version,
                name = slug,
                language = "zh",
                extensionClass = "keiyoushi.source.Generated",
                strictProvider = true,
            ),
        )
        val loader = DesktopExtensionLoader(directory)
        val loaded = loader.loadFromSingleJar(file)
        check(loaded.isNotEmpty()) { "Production loader failed for $slug: ${loader.diagnostics}" }
        check(loaded.all { it.classLoader === it.source.javaClass.classLoader })
        check(
            loaded.all {
                File(it.source.javaClass.protectionDomain.codeSource.location.toURI()).canonicalFile ==
                    file.canonicalFile
            },
        ) { "Original source bytecode must come from the pinned artifact copy" }
        return loaded
    }
}
