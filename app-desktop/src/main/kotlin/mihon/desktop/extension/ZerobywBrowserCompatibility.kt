package mihon.desktop.extension

import android.app.Application
import android.content.Context
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.online.HttpSource
import mihon.desktop.network.CloudflareInterceptor
import mihon.domain.sync.session.ZerobywSourceSession
import okhttp3.CompressionInterceptor
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.security.MessageDigest

/** Zerobyw 1.6.2 wraps the managed client with this application and network interceptor shape. */
internal object ZerobywBrowserCompatibility {
    const val SOURCE_ID = 8_743_284_448_117_690_086L
    const val PACKAGE = "eu.kanade.tachiyomi.extension.zh.zerobyw"
    private const val PROVIDER = "keiyoushi.source.Generated"
    private const val JAR_SIZE = 106_280
    private const val JAR_SHA256 = "521284d671c9e218634a9a1d29206bc031647d205e9242699bf34988b1e115da"
    private const val SIGNER = "9add655a78e96c4ec7a53ef89dccb557cb5d767489fac5e785d671a5a75d4da2"

    fun matchesArtifact(file: File, metadata: ExtensionMeta?, authenticatedSigner: String?): Boolean {
        if (file.name != "$PACKAGE.jar" || metadata?.pkgName != PACKAGE ||
            metadata.versionName != "1.6.2" || metadata.versionCode != 106002L ||
            !metadata.strictProvider || metadata.extensionClass != PROVIDER
        ) {
            return false
        }
        if (authenticatedSigner == SIGNER) return true
        if (file.length() != JAR_SIZE.toLong()) return false
        val bytes = file.inputStream().use { it.readNBytes(JAR_SIZE + 1) }
        return bytes.size == JAR_SIZE && MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) } == JAR_SHA256
    }

    fun matchesSource(source: Source): Boolean =
        source.javaClass.name == PROVIDER &&
            (source.javaClass.classLoader as? ExtensionClassLoader)?.hasZerobywBrowserCompatibility == true

    fun useSecureDefault(source: Source) {
        if (!matchesSource(source) || source !is HttpSource) return
        try {
            // Reading the original getter initializes the plugin's own preference schema.
            val endpoint = ZerobywSourceSession.secureDefault(source.baseUrl) ?: return
            val prefs = Injekt.get<Application>().getSharedPreferences("source_$SOURCE_ID", Context.MODE_PRIVATE)
            prefs.edit().putString(ZerobywSourceSession.URL_PREFERENCE, endpoint).commit()
        } catch (_: ClassCastException) {
            // An unreadable custom setting cannot be migrated as the known upstream default.
        }
    }

    fun matchesManagedInterceptors(source: Source, actual: OkHttpClient, managed: OkHttpClient): Boolean {
        val loader = source.javaClass.classLoader
        fun Interceptor.isExtensionClass(name: String): Boolean =
            javaClass.name == name && javaClass.classLoader === loader

        val cloudflare = managed.interceptors.singleOrNull { it is CloudflareInterceptor } ?: return false
        val inherited = managed.interceptors.filterNot { it === cloudflare }
        val network = managed.networkInterceptors
        val applicationChain = actual.interceptors
        val networkChain = actual.networkInterceptors
        // The browser opens the URL already resolved by the source. The SDK's domain rewrite,
        // request tags, cache processing and compression remain on the plugin's OkHttp client.
        return applicationChain.size == inherited.size + 4 &&
            inherited.indices.all { applicationChain[it] === inherited[it] } &&
            applicationChain[inherited.size].isExtensionClass("keiyoushi.a.a") &&
            applicationChain[inherited.size + 1] === cloudflare &&
            applicationChain[inherited.size + 2].isExtensionClass("keiyoushi.a.k") &&
            applicationChain[inherited.size + 3] is CompressionInterceptor &&
            networkChain.size == network.size + 2 &&
            network.indices.all { networkChain[it] === network[it] } &&
            networkChain[network.size].isExtensionClass("keiyoushi.a.q") &&
            networkChain[network.size + 1].isExtensionClass("keiyoushi.a.l")
    }
}
