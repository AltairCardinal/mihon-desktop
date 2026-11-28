package eu.kanade.tachiyomi.network

import android.os.Bundle
import android.util.Log
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import org.json.JSONObject
import org.junit.Assert.assertTrue
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Research-only native API adapter. It never caches Cookie values or grants production ownership. */
internal object SessionApplicationResearch {
    const val PROFILE = "rs03e_hot_20261117_150435"
    const val HOT_AUTH = "rs03e_hot_auth"
    private val events = AtomicInteger()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    val network get() = Injekt.get<NetworkHelper>()

    fun report(phase: String, vararg fields: Pair<String, Any?>) {
        val row = JSONObject().put("label", InstrumentationRegistry.getArguments().getString("rs03cLabel"))
            .put("phase", phase).put("sequence", events.incrementAndGet())
            .put("elapsed", android.os.SystemClock.elapsedRealtime())
        fields.forEach { (key, value) -> row.put(key, value ?: JSONObject.NULL) }
        Log.i("RS03E_RESEARCH", row.toString())
        instrumentation.sendStatus(0, Bundle().apply { putString("stream", "RS03E_RESEARCH $row\n") })
    }

    fun <T> main(block: () -> T): T {
        var result: Result<T>? = null
        instrumentation.runOnMainSync { result = runCatching(block) }
        return result!!.getOrThrow()
    }

    suspend fun ready() {
        withTimeout(10_000) { while (network.sessions.status != AndroidCookieSessionStatus.Ready) delay(10) }
        report(
            "app-ready",
            "application" to instrumentation.targetContext.applicationContext.javaClass.name,
            "package" to instrumentation.targetContext.packageName,
            "sessions" to network.sessions.status.name,
            "webViewVersion" to WebView.getCurrentWebViewPackage()?.versionName,
        )
    }

    fun gate(phase: String) {
        val owner = AndroidCookieSessions
        val type = owner.javaClass
        val lock = type.getDeclaredField("lock").apply { isAccessible = true }.get(owner)!!
        synchronized(lock) {
            fun value(name: String): Any? = type.getDeclaredField(name).apply { isAccessible = true }.get(owner)
            report(
                phase,
                "everCreated" to value("everCreated"),
                "unsafe" to value("unsafe"),
                "activeCalls" to (value("calls") as Set<*>).size,
                "nativePending" to value("nativePending"),
            )
        }
    }

    fun set(manager: CookieManager, url: HttpUrl, line: String): Boolean {
        val done = CountDownLatch(1)
        var accepted = false
        main {
            manager.setCookie(url.toString(), line) {
                accepted = it
                done.countDown()
            }
        }
        assertTrue("Native callback completed", done.await(10, TimeUnit.SECONDS))
        return accepted
    }

    fun cookie(manager: CookieManager, url: HttpUrl, name: String, expected: String): Boolean =
        manager.getCookie(url.toString()).orEmpty().split(';').any { it.trim() == "$name=$expected" }

    fun page(profile: String?, url: HttpUrl, userAgent: String): WebView {
        val done = CountDownLatch(1)
        val view = main {
            assertTrue(AndroidCookieSessions.allowWebView())
            WebView(instrumentation.targetContext).apply {
                if (profile != null) androidx.webkit.WebViewCompat.setProfile(this, profile)
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.userAgentString = userAgent
                webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView, target: String?) {
                        done.countDown()
                    }
                }
                loadUrl(url.toString())
            }
        }
        assertTrue("Native page completed", done.await(15, TimeUnit.SECONDS))
        return view
    }

    fun js(view: WebView, code: String): String {
        val done = CountDownLatch(1)
        var result = ""
        main {
            view.evaluateJavascript(code) {
                result = it
                done.countDown()
            }
        }
        assertTrue("Native script completed", done.await(10, TimeUnit.SECONDS))
        return result
    }

    fun release(views: List<WebView>) {
        val done = CountDownLatch(views.size)
        main { views.forEach { view -> AndroidCookieWebViewReleases.release(view) { done.countDown() } } }
        assertTrue("Owned native releases completed", done.await(10, TimeUnit.SECONDS))
    }

    class NativeJar(private val manager: () -> CookieManager) : CookieJar {
        override fun loadForRequest(url: HttpUrl): List<Cookie> = manager().getCookie(url.toString()).orEmpty()
            .split(';').mapNotNull { Cookie.parse(url, it.trim()) }
        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            val native = manager()
            cookies.forEach { assertTrue("Research native save accepted", set(native, url, it.toString())) }
        }
    }
}
