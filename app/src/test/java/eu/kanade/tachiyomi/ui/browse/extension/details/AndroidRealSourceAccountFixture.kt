package eu.kanade.tachiyomi.ui.browse.extension.details

import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.SourceFactory
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest

/** Loads only the pinned APK's exported bytecode; Android APIs come from the Robolectric parent. */
internal class AndroidRealSourceAccountFixture private constructor(
    val source: Source,
    private val loader: URLClassLoader,
) : AutoCloseable {
    override fun close() = loader.close()

    companion object {
        fun hanabi(): AndroidRealSourceAccountFixture {
            val root = sequenceOf(Path.of(""), Path.of(".."))
                .map(Path::toAbsolutePath)
                .first { Files.isRegularFile(it.resolve("settings.gradle.kts")) }
            val directory = root.resolve(".test-tmp/sb07-real-extensions")
            check(Files.isRegularFile(directory.resolve("android-raw/hanabimanga-1.6.7.json"))) {
                "Run :app-desktop:prepareAndroidRealSourceAccountFixture with the pinned APK before selecting this fixture"
            }
            val metadata = Json.parseToJsonElement(
                Files.readAllBytes(directory.resolve("android-raw/hanabimanga-1.6.7.json")).toString(Charsets.UTF_8),
            ).jsonObject
            fun value(key: String) = metadata.getValue(key).jsonPrimitive.content
            val apk = directory.resolve(value("apkName"))
            val raw = directory.resolve("android-raw").resolve(value("rawJarName"))
            check(value("inputSha256") == HANABI_APK_SHA)
            check(sha256(apk) == HANABI_APK_SHA) { "Pinned Android APK does not match" }
            check(sha256(raw) == value("rawJarSha256")) { "Exported APK bytecode does not match" }
            val loader = URLClassLoader(arrayOf(raw.toUri().toURL()), Source::class.java.classLoader)
            try {
                val type = loader.loadClass(value("mainClass"))
                check(type.classLoader === loader) { "Original plugin must be loaded from its APK export" }
                check(type.protectionDomain.codeSource.location.toURI() == raw.toUri())
                check(loader.loadClass(Source::class.java.name) === Source::class.java)
                check(
                    loader.loadClass("androidx.preference.EditTextPreference") ===
                        androidx.preference.EditTextPreference::class.java,
                )
                check(loader.loadClass("android.webkit.CookieManager") === android.webkit.CookieManager::class.java)
                val instance = type.getDeclaredConstructor().newInstance()
                val sources = when (instance) {
                    is SourceFactory -> instance.createSources()
                    is Source -> listOf(instance)
                    else -> error("The APK entry point is not an Android source")
                }
                return AndroidRealSourceAccountFixture(sources.single(), loader)
            } catch (error: Throwable) {
                loader.close()
                throw error
            }
        }

        private fun sha256(path: Path): String = MessageDigest.getInstance("SHA-256")
            .digest(Files.readAllBytes(path)).joinToString("") { "%02x".format(it) }

        private const val HANABI_APK_SHA =
            "0e6e9e58e40add19002d1927f986f14b5f014076eb4c265966be98e0dabaf32f"
    }
}
