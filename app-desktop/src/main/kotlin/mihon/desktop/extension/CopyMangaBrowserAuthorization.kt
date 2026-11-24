package mihon.desktop.extension

import android.content.SharedPreferences
import android.webkit.CookieManager
import com.sun.jna.Platform
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.InsnList
import org.objectweb.asm.tree.InsnNode
import org.objectweb.asm.tree.MethodInsnNode
import org.objectweb.asm.tree.VarInsnNode
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.jar.JarFile

/** Read the current site cookie at the signed CopyManga client's native token call sites. */
internal class CopyMangaBrowserAuthorization private constructor(
    val bytes: ByteArray,
    private val owner: CookieManager,
) {
    private fun read(
        preferences: SharedPreferences,
        original: String,
        request: Request,
        hotManga: Boolean,
        checkingUnauthorizedResponse: Boolean,
        loader: ExtensionClassLoader,
    ): String {
        if (!preferences.getBoolean("v2.key.enable_login", false)) return original
        val api = request.url
        val apiHosts = if (hotManga) hotMangaApiHosts else copyMangaApiHosts
        if (!api.isFirstParty(apiHosts)) return original
        val preferencesType = loader.loadClass(PREFERENCES.replace('/', '.'))
        val configuredApi = preferencesType.domain("getHttpApiDomain", preferences) ?: return original
        if (configuredApi.host != api.host || !configuredApi.isFirstParty(apiHosts)) return original
        val sentAuthorization = request.header("Authorization")
        val nativeRejectedKey = if (hotManga) HOT_MANGA_REJECTED_NATIVE_TOKEN else COPY_MANGA_REJECTED_NATIVE_TOKEN
        val nativeExpired = original.startsWith(EXPIRED)
        if (original.isNotEmpty() && !nativeExpired) {
            if (checkingUnauthorizedResponse && !original.startsWith("failed:") &&
                sentAuthorization == "Token $original"
            ) {
                preferences.edit().putString(nativeRejectedKey, sha256(original.toByteArray(Charsets.UTF_8))).apply()
            }
            return original
        }
        val rejectedNative = preferences.getString(nativeRejectedKey, null)
        // Legacy native expiry records contain no value to compare with a later website cookie.
        if (nativeExpired && rejectedNative == null) return original
        val website = preferencesType.domain("getHttpWebViewDomain", preferences) ?: return original
        val websiteHosts = if (hotManga) hotMangaWebsiteHosts else copyMangaWebsiteHosts
        if (!website.isFirstParty(websiteHosts)) return original
        val login = website.resolve("/h5") ?: return original
        val token = owner.getCookie(login.toString())?.split(';')
            ?.map(String::trim)
            ?.filter { it.startsWith("token=") }
            ?.singleOrNull()
            ?.substringAfter('=')
            ?.takeIf { value -> value.length in 1..8192 && value.all { it in '!'..'~' && it != ',' } }
            ?: return original
        val rejectedKey = if (hotManga) HOT_MANGA_REJECTED_TOKEN else COPY_MANGA_REJECTED_TOKEN
        val fingerprint = sha256(token.toByteArray(Charsets.UTF_8))
        if (checkingUnauthorizedResponse) {
            if (sentAuthorization == "Token $token") {
                preferences.edit().putString(rejectedKey, fingerprint).apply()
            }
            // Let the original interceptor expire only the plugin's own stored token.
            return original
        }
        if (sentAuthorization != null || fingerprint == rejectedNative ||
            fingerprint == preferences.getString(rejectedKey, null)
        ) {
            return original
        }
        return token
    }

    private fun Class<*>.domain(method: String, preferences: SharedPreferences): HttpUrl? =
        (getMethod(method, SharedPreferences::class.java).invoke(null, preferences) as? String)?.toHttpUrlOrNull()

    private fun HttpUrl.isFirstParty(hosts: Set<String>): Boolean =
        isHttps && port == 443 && host in hosts && username.isEmpty() && password.isEmpty()

    companion object {
        private const val PACKAGE = "eu.kanade.tachiyomi.extension.zh.copymanga"
        private const val PROVIDER = "$PACKAGE.CopyManga"
        const val CLASS_NAME = "$PACKAGE.interceptor.AuthorizationInterceptor"
        private const val PREFERENCES = "eu/kanade/tachiyomi/extension/zh/copymanga/PreferencesKt"
        private const val SIGNER = "896d1ca35175c42baf61b1a157e4354df9568beed4ccc82a03762d1167005e79"
        private const val PREF_TYPE = "Landroid/content/SharedPreferences;"
        private const val TOKEN_GETTER = "(${PREF_TYPE})Ljava/lang/String;"
        private const val TOKEN_BRIDGE =
            "(${PREF_TYPE}Ljava/lang/String;Lokhttp3/Request;Ljava/lang/Object;ZZ)Ljava/lang/String;"
        private const val COPY_MANGA_REJECTED_TOKEN = "mihon.copy_manga.rejected_browser_token"
        private const val HOT_MANGA_REJECTED_TOKEN = "mihon.hot_manga.rejected_browser_token"
        private const val COPY_MANGA_REJECTED_NATIVE_TOKEN = "mihon.copy_manga.rejected_native_token"
        private const val HOT_MANGA_REJECTED_NATIVE_TOKEN = "mihon.hot_manga.rejected_native_token"
        private const val EXPIRED = "expired:"
        private val classHashes = setOf(
            "f6c1a5ec77f382b0e3e218e4609d084e09aaa00fb279059d127f152b88c11513",
            "46aa9edd1674d7561086f6447058b39507b356456b245e073dbb52ca7261a220",
        )
        private val copyMangaApiHosts = setOf(
            "api.mangacopy.com",
            "mapi.copy20.com",
            "api.2026copy.com",
            "api.copy3000.com",
            "api.copy4000.com",
            "api.copy5000.com",
        )
        private val copyMangaWebsiteHosts = setOf(
            "www.mangacopy.com",
            "www.copy20.com",
            "www.2026copy.com",
            "www.copy3000.com",
            "www.copy4000.com",
        )
        private val hotMangaApiHosts = setOf(
            "mapi.hotmangasd.com",
            "api.manga2025.com",
            "mapi.hotmangasf.com",
            "mapi.hotmangasg.com",
        )
        private val hotMangaWebsiteHosts = setOf("m.manga2025.com", "www.manga2025.com")

        fun resolve(file: File, meta: ExtensionMeta?, signer: String?): CopyMangaBrowserAuthorization? {
            val convertedApk = meta?.source == ExtensionOrigin.CONVERTED_APK && meta.apkConversionVersion == 1
            if (!Platform.isWindows() || signer != SIGNER || meta?.pkgName != PACKAGE ||
                meta.extensionClass != PROVIDER || meta.versionName != "1.6.87" || meta.versionCode != 87L ||
                (!meta.strictProvider && !convertedApk)
            ) {
                return null
            }
            return try {
                val name = CLASS_NAME.replace('.', '/')
                val bytes = JarFile(file).use { archive ->
                    val entry = archive.getJarEntry("$name.class") ?: return null
                    archive.getInputStream(entry).use { it.readNBytes(8193) }
                }
                if (sha256(bytes) !in classHashes) return null
                CopyMangaBrowserAuthorization(adapt(bytes, name), CookieManager.getInstance())
            } catch (_: IOException) {
                null
            } catch (_: IllegalArgumentException) {
                null
            }
        }

        private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }

        private fun adapt(bytes: ByteArray, name: String): ByteArray {
            val source = ClassNode(Opcodes.ASM9)
            ClassReader(bytes).accept(source, 0)
            require(source.name == name)
            val intercept = source.methods.single {
                it.name == "intercept" && it.desc == "(Lokhttp3/Interceptor\$Chain;)Lokhttp3/Response;"
            }
            val getters = intercept.instructions.filterIsInstance<MethodInsnNode>().filter {
                it.opcode == Opcodes.INVOKESTATIC && it.owner == PREFERENCES && it.desc == TOKEN_GETTER &&
                    (it.name == "getCopyMangaToken" || it.name == "getHotMangaToken")
            }
            require(
                getters.map { it.name } ==
                    listOf("getHotMangaToken", "getCopyMangaToken", "getHotMangaToken", "getCopyMangaToken"),
            )
            getters.forEachIndexed { index, getter ->
                val afterResponse = index >= 2
                intercept.instructions.insertBefore(getter, InsnNode(Opcodes.DUP))
                intercept.instructions.insert(
                    getter,
                    InsnList().apply {
                        add(VarInsnNode(Opcodes.ALOAD, if (afterResponse) 1 else 4))
                        add(
                            if (afterResponse) {
                                MethodInsnNode(
                                    Opcodes.INVOKEVIRTUAL,
                                    "okhttp3/Response",
                                    "request",
                                    "()Lokhttp3/Request;",
                                )
                            } else {
                                MethodInsnNode(
                                    Opcodes.INVOKEVIRTUAL,
                                    "okhttp3/Request\$Builder",
                                    "build",
                                    "()Lokhttp3/Request;",
                                )
                            },
                        )
                        add(VarInsnNode(Opcodes.ALOAD, 0))
                        add(InsnNode(if (getter.name == "getHotMangaToken") Opcodes.ICONST_1 else Opcodes.ICONST_0))
                        add(InsnNode(if (afterResponse) Opcodes.ICONST_1 else Opcodes.ICONST_0))
                        add(
                            MethodInsnNode(
                                Opcodes.INVOKESTATIC,
                                "mihon/desktop/extension/CopyMangaBrowserAuthorization",
                                "token",
                                TOKEN_BRIDGE,
                            ),
                        )
                    },
                )
            }
            return ClassWriter(ClassWriter.COMPUTE_MAXS).also(source::accept).toByteArray()
        }

        @JvmStatic
        fun token(
            preferences: SharedPreferences,
            original: String,
            request: Request,
            interceptor: Any,
            hotManga: Boolean,
            checkingUnauthorizedResponse: Boolean,
        ): String {
            if ((!checkingUnauthorizedResponse && original.isNotEmpty() && !original.startsWith(EXPIRED)) ||
                interceptor.javaClass.name != CLASS_NAME
            ) {
                return original
            }
            val loader = interceptor.javaClass.classLoader as? ExtensionClassLoader ?: return original
            val owner = loader.copyMangaBrowserAuthorization ?: return original
            return try {
                owner.read(preferences, original, request, hotManga, checkingUnauthorizedResponse, loader)
            } catch (_: ReflectiveOperationException) {
                original
            }
        }
    }
}
