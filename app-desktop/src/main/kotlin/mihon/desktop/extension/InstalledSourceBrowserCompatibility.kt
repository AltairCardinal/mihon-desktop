package mihon.desktop.extension

import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.online.HttpSource
import mihon.desktop.network.SourceBrowserClientMode
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import java.io.File
import java.security.MessageDigest

private const val KEIYOUSHI_SIGNER = "9add655a78e96c4ec7a53ef89dccb557cb5d767489fac5e785d671a5a75d4da2"

/** Website sessions for installed artifacts whose API networking differs from their public website. */
internal enum class InstalledSourceBrowserCompatibility(
    private val packageName: String,
    private val provider: String,
    private val size: Int,
    private val sha256: String,
    private val websiteHosts: Set<String>,
    private val mode: SourceBrowserClientMode,
    private val signedRelease: SignedRelease? = null,
    private val detailOrigin: String? = null,
) {
    Ehentai(
        "eu.kanade.tachiyomi.extension.all.ehentai",
        "keiyoushi.source.Generated",
        55_499,
        "4066cbe1c67e5d3cd4f886053a136157e29769438cde02c6f11f555494e39681",
        setOf("e-hentai.org", "exhentai.org"),
        SourceBrowserClientMode.BrowseWithCookieManager,
        SignedRelease("1.6.1", 106001L, "a5e2027162d4b7294d54fd069af923eee4078cc097765d3a0d84a747d3a8356e"),
    ),
    CopyManga(
        "eu.kanade.tachiyomi.extension.zh.copymanga",
        "eu.kanade.tachiyomi.extension.zh.copymanga.CopyManga",
        764_021,
        "88c7ee4546e0391f478ff6e2553efbb323a84dfae5b41f3c32f1d3425b5967f5",
        setOf(
            "www.mangacopy.com",
            "www.copy20.com",
            "www.2026copy.com",
            "www.copy3000.com",
            "www.copy4000.com",
            "m.manga2025.com",
            "www.manga2025.com",
        ),
        SourceBrowserClientMode.BrowseWithSiteCookies,
        SignedRelease("1.6.87", 87L, "896d1ca35175c42baf61b1a157e4354df9568beed4ccc82a03762d1167005e79"),
    ),
    Picacomic(
        "eu.kanade.tachiyomi.extension.zh.picacomic",
        "keiyoushi.source.Generated",
        187_401,
        "2e1020be7c9a49eea23ca321cb03310044b13fa6a3e4d87a2cf84f1a520f30a2",
        setOf("manhuabika.com"),
        SourceBrowserClientMode.BrowseWithSiteDns,
        SignedRelease("1.6.15", 106015L, KEIYOUSHI_SIGNER),
    ),
    Manhuagui(
        "eu.kanade.tachiyomi.extension.zh.manhuagui",
        "keiyoushi.source.Generated",
        80_695,
        "9fe2a5c3e45b9ecaca9277d55ca8a8cdc534445224282d2345f1afbc848c4eb2",
        setOf("www.manhuagui.com"),
        SourceBrowserClientMode.BrowseWithManagedCookies,
        SignedRelease("1.6.2", 106002L, KEIYOUSHI_SIGNER),
        "https://m.manhuagui.com/",
    ),
    Manhuaren(
        "eu.kanade.tachiyomi.extension.zh.manhuaren",
        "keiyoushi.source.Generated",
        80_049,
        "ca6311f55a9cbf6f2978f26136a943380dcc6d975db94961e0abe7561276b82c",
        setOf("mangaapi.manhuaren.com"),
        SourceBrowserClientMode.BrowseWithManagedCookies,
        SignedRelease("1.6.2", 106002L, KEIYOUSHI_SIGNER),
        "https://www.manhuaren.com/",
    ),
    Manhuawu(
        "eu.kanade.tachiyomi.extension.zh.manhuawu",
        "keiyoushi.source.Generated",
        42_081,
        "a6e5299e66b804ed0dbfb8b943b8cfdf42c7c17d793e2a725b818db3e11311aa",
        setOf("www.mhua5.com"),
        SourceBrowserClientMode.BrowseWithManagedCookies,
        SignedRelease("1.6.4", 106004L, KEIYOUSHI_SIGNER),
        "https://m.mhua5.com/",
    ),
    Zaimanhua(
        "eu.kanade.tachiyomi.extension.zh.zaimanhua",
        "keiyoushi.source.Generated",
        123_911,
        "ae44239d46e3ba600474dfcbc31c330324fe32286613e7d85c85b7f56b360b7b",
        setOf("manhua.zaimanhua.com"),
        SourceBrowserClientMode.BrowseWithManagedCookies,
        SignedRelease("1.6.3", 106003L, KEIYOUSHI_SIGNER),
        "https://m.zaimanhua.com/",
    ),
    ;

    data class Website(val mode: SourceBrowserClientMode, val cookieHosts: Set<String>)

    private data class SignedRelease(val version: String, val code: Long, val signer: String)

    private fun matches(file: File, metadata: ExtensionMeta?, authenticatedSigner: String?): Boolean {
        if (file.name != "$packageName.jar" || metadata?.pkgName != packageName ||
            metadata.extensionClass != provider
        ) {
            return false
        }
        // The CopyManga repository distributes only an APK. The installer authenticates its manifest
        // provider before conversion and binds the resulting JAR digest to the verified signer.
        val verifiedProvider = metadata.strictProvider ||
            (
                this == CopyManga && metadata.source == ExtensionOrigin.CONVERTED_APK &&
                    metadata.apkConversionVersion == 1
                )
        if (signedRelease != null && verifiedProvider && authenticatedSigner == signedRelease.signer &&
            metadata.versionName == signedRelease.version && metadata.versionCode == signedRelease.code
        ) {
            return true
        }
        if (metadata.artifactSha256 != sha256 || file.length() != size.toLong()) return false
        val bytes = file.inputStream().use { it.readNBytes(size + 1) }
        return bytes.size == size && MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) } == sha256
    }

    companion object {
        private val forum = "https://forums.e-hentai.org/".toHttpUrl()

        fun readArtifact(
            file: File,
            metadata: ExtensionMeta?,
            authenticatedSigner: String?,
        ): InstalledSourceBrowserCompatibility? =
            entries.firstOrNull { it.matches(file, metadata, authenticatedSigner) }

        fun website(source: HttpSource, client: OkHttpClient, base: HttpUrl, target: HttpUrl): Website? {
            val sourceClass = source.javaClass
            val loader = sourceClass.classLoader as? ExtensionClassLoader ?: return null
            val artifact = loader.installedSourceBrowserCompatibility ?: return null
            val baseOrigin = base.origin()
            val targetOrigin = target.origin()
            if (artifact.detailOrigin != null) {
                val standardBaseOrigin = (baseOrigin.isHttps && baseOrigin.port == 443) ||
                    (artifact == Manhuaren && baseOrigin.scheme == "http" && baseOrigin.port == 80)
                if (!standardBaseOrigin || baseOrigin.host !in artifact.websiteHosts ||
                    sourceClass.name != artifact.provider || targetOrigin.toString() != artifact.detailOrigin
                ) {
                    return null
                }
                return Website(artifact.mode, setOf(targetOrigin.host))
            }
            if (!baseOrigin.isHttps || baseOrigin.port != 443 || baseOrigin.host !in artifact.websiteHosts) return null
            if (artifact == Ehentai) {
                if (targetOrigin != baseOrigin && targetOrigin != forum) return null
                val cookieMode = when (sourceClass.superclass.name) {
                    "eu.kanade.tachiyomi.a.a.a.b" -> SourceBrowserClientMode.BrowseWithCookieManager
                    "eu.kanade.tachiyomi.a.a.a.d" -> SourceBrowserClientMode.BrowseWithSiteCookies
                    else -> return null
                }
                return Website(cookieMode, setOf(baseOrigin.host, forum.host))
            }
            if (sourceClass.name != artifact.provider) return null
            if (targetOrigin != baseOrigin) {
                if (artifact != CopyManga || !targetOrigin.isHttps || targetOrigin.port != 443 ||
                    targetOrigin.host !in artifact.websiteHosts
                ) {
                    return null
                }
                // CopyManga's public link API follows its current web-host preference.
                val manga = SManga.create().apply { url = "/comic/" }
                val websiteOrigin = source.getMangaUrl(manga).toHttpUrlOrNull()?.origin()
                return if (targetOrigin == websiteOrigin) {
                    Website(SourceBrowserClientMode.BrowseWithCookieManager, setOf(targetOrigin.host))
                } else {
                    null
                }
            }
            if (artifact == Picacomic) {
                // The pinned DNS adapter changes API-host resolution. The website uses system DNS.
                val dns = client.dns.javaClass
                if (dns.name != "eu.kanade.tachiyomi.a.a.a.b" || dns.classLoader !== loader) return null
            }
            return Website(artifact.mode, setOf(baseOrigin.host))
        }

        private fun HttpUrl.origin(): HttpUrl = newBuilder().encodedPath("/").query(null).fragment(null).build()
    }
}
