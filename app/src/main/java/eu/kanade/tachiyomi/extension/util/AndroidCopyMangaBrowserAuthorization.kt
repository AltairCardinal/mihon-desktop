package eu.kanade.tachiyomi.extension.util

import android.content.SharedPreferences
import androidx.preference.EditTextPreference
import androidx.preference.PreferenceScreen
import androidx.preference.SwitchPreferenceCompat
import androidx.webkit.WebViewFeature
import eu.kanade.tachiyomi.extension.ExtensionManager
import eu.kanade.tachiyomi.network.AndroidCookieExportResult
import eu.kanade.tachiyomi.network.CookieKey
import eu.kanade.tachiyomi.network.CookieScope
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.network.SessionCookieSameSite
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.online.HttpSource
import eu.kanade.tachiyomi.util.lang.Hash
import okhttp3.CacheControl
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.i18n.session.SourceSessionMR
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.DataInputStream
import java.io.File

/** Selects website authorization or the unchanged authorization interceptor in the pinned APK. */
internal class AndroidCopyMangaBrowserAuthorization private constructor(
    private val source: HttpSource,
    private val preferences: SharedPreferences,
    private val preferencesType: Class<*>,
    private val pluginAuthorization: Interceptor,
) : Interceptor {
    private val rejected = linkedSetOf<String>()

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val attempt = request.tag(WebsiteToken::class.java) ?: return chain.proceed(request)
        val untagged = request.newBuilder().tag(WebsiteToken::class.java, null)
        val fingerprint = Hash.sha256(attempt.value)
        if (!request.url.isOrigin(API) || request.header("Authorization") != null ||
            synchronized(rejected) { fingerprint in rejected }
        ) {
            return chain.proceed(untagged.build())
        }

        val authorization = "Token ${attempt.value}"
        val authorized = untagged.header("Authorization", authorization)
            .cacheControl(WEBSITE_CACHE_CONTROL)
            .build()
        return chain.proceed(authorized).also { response ->
            if (response.code == 401 && response.request.url.isOrigin(API) &&
                response.request.header("Authorization") == authorization
            ) {
                synchronized(rejected) {
                    rejected.add(fingerprint)
                    if (rejected.size > 16) rejected.remove(rejected.first())
                }
            }
        }
    }

    private fun selectAuthorization(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val websiteSelected = websiteChoice(request) ?: return pluginAuthorization.intercept(chain)
        val token = websiteToken()
        if (token == null) {
            return if (websiteSelected) chain.proceed(request) else pluginAuthorization.intercept(chain)
        }
        // The original header interceptor runs next and adjusts Cache-Control. Send the token only after it.
        return chain.proceed(request.newBuilder().tag(WebsiteToken::class.java, WebsiteToken(token)).build())
    }

    private class WebsiteToken(val value: String) {
        override fun toString() = "WebsiteToken(<redacted>)"
    }

    /** Null leaves this request to the original plugin; true selects a website account even if it is signed out. */
    private fun websiteChoice(request: Request): Boolean? {
        if (!request.url.isOrigin(API) || request.header("Authorization") != null ||
            request.url.encodedPath == "/api/v3/login" || request.url.encodedPath == "/system/config/2020/1"
        ) {
            return null
        }
        return try {
            if (!preferences.getBoolean(ENABLE_LOGIN, false) || !isWebsiteConfigured() || !isCurrent()) return null
            val explicit = preferences.getBoolean(WEBSITE_ACCOUNT, false)
            explicit.takeIf { it || !hasPluginToken() }
        } catch (_: Exception) {
            null
        }
    }

    private fun websiteToken(): String? {
        return try {
            val jar = Injekt.get<NetworkHelper>().cookieJar
            val captured = jar.exportDeclaredSession(COOKIE_SCOPE, COOKIE_ROOT, setOf(TOKEN_KEY))
                as? AndroidCookieExportResult.Exported ?: return null
            val cookie = captured.snapshot.cookies.singleOrNull() ?: return null
            val expiresAt = cookie.expiresAt ?: return null
            cookie.value.takeIf {
                !cookie.hostOnly && !cookie.secure && !cookie.httpOnly &&
                    cookie.sameSite != SessionCookieSameSite.UNKNOWN && expiresAt > System.currentTimeMillis() &&
                    it.length in 1..8192 && it.all { char -> char in '!'..'~' && char != ',' }
            }
        } catch (_: Exception) {
            // Unreadable or unsupported native and plugin settings retain normal source behavior.
            null
        }
    }

    private fun isWebsiteConfigured() = configuredOrigin("getHttpApiDomain").isOrigin(API) &&
        configuredOrigin("getHttpWebViewDomain").isOrigin(WEBSITE) &&
        WebViewFeature.isFeatureSupported(WebViewFeature.GET_COOKIE_INFO)

    private fun hasPluginToken() = !preferences.getString("v2.key.copy_manga_token", "").isNullOrEmpty()

    private fun isCurrent(): Boolean {
        if (Injekt.get<SourceManager>().get(source.id) !== source) return false
        val trust = Injekt.get<ExtensionManager>().sourceSessionTrust(source)
        return trust.trusted && trust.identity.ownerPackage == PACKAGE && trust.identity.signerSha256 == SIGNER &&
            trust.versionCode == VERSION
    }

    private fun configuredOrigin(getter: String): HttpUrl? =
        (preferencesType.getMethod(getter, SharedPreferences::class.java).invoke(null, preferences) as? String)
            ?.toHttpUrlOrNull()

    private fun HttpUrl?.isOrigin(host: String): Boolean =
        this != null && isHttps && port == 443 && this.host == host && username.isEmpty() && password.isEmpty()

    companion object {
        private const val PACKAGE = "eu.kanade.tachiyomi.extension.zh.copymanga"
        private const val SIGNER = "896d1ca35175c42baf61b1a157e4354df9568beed4ccc82a03762d1167005e79"
        private const val VERSION = 87L
        private const val SOURCE_ID = 6_696_312_508_930_833_206L
        private const val APK_SIZE = 461_211
        private const val APK_SHA256 = "b05df0a61a305cf7025c99a277767d192a253437c34f7b0f69a58527c67cf298"
        private const val WEBSITE = "www.copy4000.com"
        private const val API = "api.copy4000.com"
        private const val ENABLE_LOGIN = "v2.key.enable_login"
        private const val MANUAL_LOGIN = "v2.key.login_credentials"
        private const val WEBSITE_ACCOUNT = "__mihon_copy_manga_prefer_website"
        private val COOKIE_ROOT = "https://copy4000.com/".toHttpUrl()
        private val COOKIE_SCOPE = CookieScope("host:copy4000.com", setOf(COOKIE_ROOT.host))
        private val TOKEN_KEY = CookieKey("token", COOKIE_ROOT.host, "/")
        private val WEBSITE_CACHE_CONTROL = CacheControl.Builder().noCache().noStore().build()

        fun bindIfPinned(
            packageName: String,
            version: Long,
            signer: String?,
            archive: File,
            loader: ClassLoader,
            sources: List<Source>,
        ) {
            if (packageName != PACKAGE || version != VERSION || signer != SIGNER || !matchesArchive(archive)) return
            val source = sources.singleOrNull() as? HttpSource ?: error("Pinned CopyManga source is missing")
            val type = source.javaClass
            check(source.id == SOURCE_ID && type.name == "$PACKAGE.CopyManga" && type.classLoader === loader)
            val clientField = type.getDeclaredField("client").apply { isAccessible = true }
            val preferenceField = type.getDeclaredField("preferences").apply { isAccessible = true }
            check(clientField.type == OkHttpClient::class.java && preferenceField.type == SharedPreferences::class.java)
            val original = clientField.get(source) as OkHttpClient
            check(original === source.client && original.cookieJar === CookieJar.NO_COOKIES)
            val authorization = original.interceptors.single {
                it.javaClass.name == "$PACKAGE.interceptor.AuthorizationInterceptor"
            }
            check(authorization.javaClass.classLoader === loader)
            val preferences = preferenceField.get(source) as SharedPreferences
            val bridge = AndroidCopyMangaBrowserAuthorization(
                source,
                preferences,
                loader.loadClass("$PACKAGE.PreferencesKt"),
                authorization,
            )
            val wrapped = original.newBuilder().apply {
                interceptors()[original.interceptors.indexOf(authorization)] = Interceptor(bridge::selectAuthorization)
            }.addInterceptor(bridge).build()
            clientField.set(source, wrapped)
            check(source.client === wrapped) { "Pinned CopyManga client binding failed" }
        }

        fun bindLoginPreference(source: HttpSource, screen: PreferenceScreen) {
            if (source.id != SOURCE_ID || source.javaClass.name != "$PACKAGE.CopyManga") return
            val bridge = source.client.interceptors.filterIsInstance<AndroidCopyMangaBrowserAuthorization>()
                .singleOrNull()?.takeIf { it.source === source } ?: return
            val login = screen.findPreference<SwitchPreferenceCompat>(ENABLE_LOGIN) ?: return
            val manual = screen.findPreference<EditTextPreference>(MANUAL_LOGIN) ?: return
            val original = login.onPreferenceChangeListener ?: return
            val originalSummary = login.summary
            val websiteSummary = SourceSessionMR.strings.source_session_copy_manga_website_login.getString(
                screen.context,
            )
            fun supportsWebsite() = runCatching { bridge.isWebsiteConfigured() }.getOrDefault(false)
            fun isCurrent() = runCatching { bridge.isCurrent() }.getOrDefault(false)
            if (supportsWebsite() && isCurrent()) login.summary = websiteSummary
            login.setOnPreferenceChangeListener { preference, value ->
                if (!isCurrent()) return@setOnPreferenceChangeListener false
                val useWebsite = supportsWebsite()
                login.summary = if (useWebsite) websiteSummary else originalSummary
                if (value == true && useWebsite) {
                    // Keep the V1 editor and the switch's existing persistence, without starting the V2 copy.
                    manual.isVisible = true
                    true
                } else {
                    original.onPreferenceChange(preference, value)
                }
            }

            val showAccountChoice = runCatching {
                bridge.hasPluginToken() || bridge.preferences.getBoolean(WEBSITE_ACCOUNT, false)
            }.getOrDefault(false)
            if (supportsWebsite() && isCurrent() && showAccountChoice) {
                screen.addPreference(
                    SwitchPreferenceCompat(screen.context).apply {
                        key = WEBSITE_ACCOUNT
                        title = SourceSessionMR.strings.source_session_copy_manga_website_account.getString(context)
                        summary =
                            SourceSessionMR.strings.source_session_copy_manga_website_account_summary.getString(context)
                        setDefaultValue(false)
                        setOnPreferenceChangeListener { _, _ -> supportsWebsite() && isCurrent() }
                    },
                )
            }
        }

        private fun matchesArchive(archive: File): Boolean {
            if (archive.length() != APK_SIZE.toLong()) return false
            val bytes = ByteArray(APK_SIZE)
            DataInputStream(archive.inputStream()).use { input ->
                input.readFully(bytes)
                if (input.read() != -1) return false
            }
            return Hash.sha256(bytes) == APK_SHA256
        }
    }
}
