package mihon.desktop.extension

import eu.kanade.tachiyomi.source.Source
import mihon.desktop.network.CloudflareInterceptor
import okhttp3.CompressionInterceptor
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import java.io.File
import java.security.MessageDigest

/** The installed legacy Zerobyw JAR's wrapper around the managed client. */
internal object ZerobywBrowserCompatibility {
    const val SOURCE_ID = 8_743_284_448_117_690_086L
    private const val PACKAGE = "eu.kanade.tachiyomi.extension.zh.zerobyw"
    private const val PROVIDER = "keiyoushi.source.Generated"
    private const val JAR_SIZE = 106_280
    private const val JAR_SHA256 = "521284d671c9e218634a9a1d29206bc031647d205e9242699bf34988b1e115da"

    fun matchesArtifact(file: File, metadata: ExtensionMeta?): Boolean {
        if (file.name != "$PACKAGE.jar" || metadata?.pkgName != PACKAGE ||
            metadata.versionName != "1.6.2" || metadata.versionCode != 106002L ||
            !metadata.strictProvider || metadata.extensionClass != PROVIDER ||
            file.length() != JAR_SIZE.toLong()
        ) {
            return false
        }
        val bytes = file.inputStream().use { it.readNBytes(JAR_SIZE + 1) }
        return bytes.size == JAR_SIZE && MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) } == JAR_SHA256
    }

    fun matchesSource(source: Source): Boolean =
        source.javaClass.name == PROVIDER &&
            (source.javaClass.classLoader as? ExtensionClassLoader)?.hasZerobywBrowserCompatibility == true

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
