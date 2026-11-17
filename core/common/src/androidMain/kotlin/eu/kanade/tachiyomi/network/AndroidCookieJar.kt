package eu.kanade.tachiyomi.network

import android.webkit.CookieManager
import androidx.webkit.CookieManagerCompat
import androidx.webkit.WebViewFeature
import eu.kanade.tachiyomi.util.system.WebViewUtil
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import java.util.UUID

class AndroidCookieJar : CookieJar {

    private val observationLock = Any()
    private val observedUrls = linkedSetOf<HttpUrl>()
    private val exportEpoch = UUID.randomUUID().toString()

    /**
     * A bounded view of the system authority, not an atomic domain enumeration or a CAS receipt.
     * Revision zero and epoch identify this reader's lifetime only; import must not use them as a
     * native mutation version. Unknown paths never imply deletion.
     */
    fun exportSession(scope: CookieScope, urls: Set<HttpUrl>): AndroidCookieExportResult {
        return AndroidCookieSessions.access { exportNative(scope, urls) }
    }

    private fun exportNative(scope: CookieScope, urls: Set<HttpUrl>): AndroidCookieExportResult {
        val native = manager ?: return AndroidCookieExportResult.NeedsAdapter
        if (urls.size > MAX_URLS || urls.any {
                it.host !in scope.allowedHosts || it.username.isNotEmpty() || it.password.isNotEmpty() ||
                    it.query != null || it.fragment != null || it.encodedPath.length > MAX_PATH_LENGTH
            }
        ) {
            return AndroidCookieExportResult.NeedsAdapter
        }
        val coverage = synchronized(observationLock) {
            urls + observedUrls.filter { it.host in scope.allowedHosts }
        }
        if (coverage.isEmpty() || coverage.size > MAX_URLS) return AndroidCookieExportResult.NeedsAdapter
        return try {
            if (!WebViewFeature.isFeatureSupported(WebViewFeature.GET_COOKIE_INFO)) {
                return AndroidCookieExportResult.NeedsAdapter
            }
            val cookies = linkedMapOf<CookieKey, SessionCookie>()
            for (url in coverage) {
                val lines = CookieManagerCompat.getCookieInfo(native, url.toString())
                if (lines.size > CookieLimits().maxCookies) return AndroidCookieExportResult.NeedsAdapter
                for (line in lines) {
                    val cookie = AndroidNativeCookieInfo.parse(url, line)
                        ?: return AndroidCookieExportResult.NeedsAdapter
                    val previous = cookies.put(cookie.key, cookie)
                    if (previous != null && previous != cookie) return AndroidCookieExportResult.NeedsAdapter
                    if (cookies.size > CookieLimits().maxCookies) return AndroidCookieExportResult.NeedsAdapter
                }
            }
            val snapshot = CookieSnapshot(
                scope,
                0,
                exportEpoch,
                System.currentTimeMillis(),
                cookies.values.toList(),
                CookieCoverage.Urls(coverage),
            )
            if (SourceSessionMerge.validate(snapshot) != null) {
                AndroidCookieExportResult.NeedsAdapter
            } else {
                AndroidCookieExportResult.Exported(snapshot)
            }
        } catch (_: RuntimeException) {
            // Capability failure must never disable local system WebView login or leak native data.
            AndroidCookieExportResult.NeedsAdapter
        }
    }

    private val manager = if (WebViewUtil.storageAccessible) CookieManager.getInstance() else null

    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
        observe(url, cookies.map { it.path })
        val urlString = url.toString()

        if (manager != null) AndroidCookieSessions.save(manager, url, cookies)
    }

    override fun loadForRequest(url: HttpUrl): List<Cookie> {
        return AndroidCookieSessions.access(unknown = true) {
            AndroidCookieSessions.bridgeLoad()
            getNative(url)
        }
    }

    fun get(url: HttpUrl): List<Cookie> {
        return AndroidCookieSessions.access(unknown = true) {
            AndroidCookieSessions.markUnsafe()
            getNative(url)
        }
    }

    private fun getNative(url: HttpUrl): List<Cookie> {
        observe(url)
        val cookies = manager?.getCookie(url.toString())

        return if (cookies != null && cookies.isNotEmpty()) {
            cookies.split(";").mapNotNull { Cookie.parse(url, it) }
        } else {
            emptyList()
        }
    }

    fun remove(url: HttpUrl, cookieNames: List<String>? = null, maxAge: Int = -1): Int {
        return AndroidCookieSessions.access(unknown = true) {
            AndroidCookieSessions.markUnsafe()
            removeNative(url, cookieNames, maxAge)
        }
    }

    private fun removeNative(url: HttpUrl, cookieNames: List<String>?, maxAge: Int): Int {
        val urlString = url.toString()
        val cookies = manager?.getCookie(urlString) ?: return 0

        fun List<String>.filterNames(): List<String> {
            return if (cookieNames != null) {
                this.filter { it in cookieNames }
            } else {
                this
            }
        }

        return cookies.split(";")
            .map { it.substringBefore("=") }
            .filterNames()
            .onEach { manager?.setCookie(urlString, "$it=;Max-Age=$maxAge") }
            .count()
    }

    fun removeAll() {
        AndroidCookieSessions.access(unknown = true) {
            AndroidCookieSessions.markUnsafe()
            manager?.removeAllCookies {}
        }
    }

    private fun observe(url: HttpUrl, paths: List<String> = emptyList()) = synchronized(observationLock) {
        // Request URLs can contain tokens. Only the origin/root and parsed Cookie paths are kept;
        // values remain exclusively in CookieManager. These are candidates, never full-domain coverage.
        for (path in listOf("/") + paths) {
            if (path.length > MAX_PATH_LENGTH) continue
            val candidate = url.newBuilder().username("").password("").encodedPath(path)
                .query(null).fragment(null).build()
            observedUrls.remove(candidate)
            observedUrls.add(candidate)
            if (observedUrls.size > MAX_URLS) observedUrls.remove(observedUrls.first())
        }
    }

    private companion object {
        const val MAX_URLS = 64
        const val MAX_PATH_LENGTH = 2048
    }
}

sealed interface AndroidCookieExportResult {
    data class Exported(val snapshot: CookieSnapshot) : AndroidCookieExportResult
    data object NeedsAdapter : AndroidCookieExportResult
}
