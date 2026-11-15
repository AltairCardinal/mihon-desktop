package sb02.fixture

import android.webkit.CookieManager
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl

/** A separately loaded extension-owned jar using the Android compatibility ABI. */
class CookieManagerJar : CookieJar {
    override fun loadForRequest(url: HttpUrl): List<Cookie> {
        val result = mutableListOf<Cookie>()
        val header = CookieManager.getInstance().getCookie(url.toString()) ?: return result
        for (pair in header.split(';')) Cookie.parse(url, pair.trim())?.let(result::add)
        return result
    }

    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
        for (cookie in cookies) CookieManager.getInstance().setCookie(url.toString(), cookie.toString())
    }
}
