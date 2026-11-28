package eu.kanade.tachiyomi.data.sync

import android.content.Context
import android.util.Log
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.core.content.ContextCompat
import androidx.test.platform.app.InstrumentationRegistry
import androidx.webkit.ProfileStore
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

class AndroidCreativeComicReturnStorageInstrumentationTest {
    @Test
    fun pageGetterOverrideIsAnUnsafeReadProbe() = runBlocking<Unit> {
        guarded { context, _ ->
            withPage(context) { view ->
                evaluate(view, "localStorage.setItem('accessToken','stored-synthetic'); true")
                evaluate(view, "Storage.prototype.getItem = () => 'page-substitute'; true")
                assertEquals("\"page-substitute\"", evaluate(view, "localStorage.getItem('accessToken')"))
                Log.i("CccReturnStorage", "Native page-realm probe observed a substituted getter result")
            }
        }
    }

    @Test
    fun productionReadUsesOfflineDefaultDocumentAndRetainsItsLease() = runBlocking<Unit> {
        guarded { context, _ ->
            withPage(context) { hostile ->
                evaluate(
                    hostile,
                    "localStorage.setItem('accessToken','stored-synthetic'); " +
                        "localStorage.setItem('neighbor','keep'); true",
                )
                evaluate(hostile, "Storage.prototype.getItem = () => 'page-substitute'; true")
                val current = AtomicBoolean(true)
                val result = AndroidCreativeComicSiteStorage.readAccessToken(context, current::get)
                assertTrue(
                    "The production fixed reader must return the stored value",
                    result is AndroidCreativeComicSiteStorage.ReadResult.Value,
                )
                val value = result as AndroidCreativeComicSiteStorage.ReadResult.Value
                assertEquals("stored-synthetic", value.value)
                assertFalse(value.toString().contains(value.value))
                assertTrue(value.isCurrent())
                current.set(false)
                assertFalse(value.isCurrent())
                assertEquals(
                    AndroidCreativeComicSiteStorage.ReadResult.Unavailable,
                    AndroidCreativeComicSiteStorage.readAccessToken(context, current::get),
                )
                evaluate(hostile, "localStorage.removeItem('accessToken'); true")
                assertEquals(
                    AndroidCreativeComicSiteStorage.ReadResult.Absent,
                    AndroidCreativeComicSiteStorage.readAccessToken(context) { true },
                )
                evaluate(hostile, "localStorage.setItem('accessToken','x'.repeat(8193)); true")
                assertEquals(
                    AndroidCreativeComicSiteStorage.ReadResult.Unavailable,
                    AndroidCreativeComicSiteStorage.readAccessToken(context) { true },
                )
                evaluate(hostile, "localStorage.setItem('accessToken','x'.repeat(8192)); true")
                val maximum = AndroidCreativeComicSiteStorage.readAccessToken(context) { true }
                assertTrue(maximum is AndroidCreativeComicSiteStorage.ReadResult.Value)
                assertEquals(8192, (maximum as AndroidCreativeComicSiteStorage.ReadResult.Value).value.length)
                evaluate(hostile, "localStorage.setItem('accessToken','bad'+String.fromCharCode(1)); true")
                assertEquals(
                    AndroidCreativeComicSiteStorage.ReadResult.Unavailable,
                    AndroidCreativeComicSiteStorage.readAccessToken(context) { true },
                )
                evaluate(hostile, "localStorage.setItem('accessToken','界'.repeat(4096)); true")
                assertEquals(
                    AndroidCreativeComicSiteStorage.ReadResult.Unavailable,
                    AndroidCreativeComicSiteStorage.readAccessToken(context) { true },
                )
            }
            assertTrue(AndroidCreativeComicSiteStorage.clear(context) { true })
            withPage(context) { view ->
                assertEquals("null", evaluate(view, "localStorage.getItem('accessToken')"))
                assertEquals("\"keep\"", evaluate(view, "localStorage.getItem('neighbor')"))
            }
        }
    }

    @Test
    fun productionReadBindsExactNamedProfilesAndNeverFallsBackToDefault() = runBlocking<Unit> {
        guarded { context, _ ->
            check(WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE))
            val first = withContext(Dispatchers.Main) { Named("ccc-return-${UUID.randomUUID()}") }
            val second = withContext(Dispatchers.Main) { Named("ccc-return-${UUID.randomUUID()}") }
            withPage(context) { evaluate(it, "localStorage.setItem('accessToken','default-token'); true") }
            withPage(context, first) { evaluate(it, "localStorage.setItem('accessToken','named-a'); true") }
            withPage(context, second) { evaluate(it, "localStorage.setItem('accessToken','named-b'); true") }
            for ((profile, expected) in listOf(first to "named-a", second to "named-b")) {
                val result = AndroidCreativeComicSiteStorage.readAccessToken(context, profile) { true }
                assertTrue(result is AndroidCreativeComicSiteStorage.ReadResult.Value)
                assertEquals(expected, (result as AndroidCreativeComicSiteStorage.ReadResult.Value).value)
            }
            val rejected = object : AndroidCreativeComicSiteStorage.ReadProfile {
                override fun bind(view: WebView): Boolean = false
                override fun verify(view: WebView): Boolean = error("Rejected binding must not be verified")
            }
            assertEquals(
                AndroidCreativeComicSiteStorage.ReadResult.Unavailable,
                AndroidCreativeComicSiteStorage.readAccessToken(context, rejected) { true },
            )
            val wrong = object : AndroidCreativeComicSiteStorage.ReadProfile {
                override fun bind(view: WebView): Boolean = first.bind(view)
                override fun verify(view: WebView): Boolean = second.verify(view)
            }
            assertEquals(
                AndroidCreativeComicSiteStorage.ReadResult.Unavailable,
                AndroidCreativeComicSiteStorage.readAccessToken(context, wrong) { true },
            )
            val noBinding = object : AndroidCreativeComicSiteStorage.ReadProfile {
                override fun bind(view: WebView): Boolean = true
                override fun verify(view: WebView): Boolean = true
            }
            assertEquals(
                AndroidCreativeComicSiteStorage.ReadResult.Unavailable,
                AndroidCreativeComicSiteStorage.readAccessToken(context, noBinding) { true },
            )
            withPage(context, first) {
                assertEquals("\"named-a\"", evaluate(it, "localStorage.getItem('accessToken')"))
            }
            withPage(context, origin = ADJACENT) {
                evaluate(it, "localStorage.setItem('accessToken','adjacent'); true")
            }
            AndroidCreativeComicSiteStorage.readAccessToken(context, first) { true }
            withPage(context, origin = ADJACENT) {
                assertEquals("\"adjacent\"", evaluate(it, "localStorage.getItem('accessToken')"))
            }
        }
    }

    private suspend fun guarded(block: suspend (Context, MockWebServer) -> Unit) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        MockWebServer().use { proxy ->
            proxy.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest) = MockResponse(code = 403)
            }
            proxy.start(InetAddress.getByName("127.0.0.1"), 0)
            setProxy(context, proxy.port)
            try {
                block(context, proxy)
                assertEquals("Offline documents must not issue even proxy requests", 0, proxy.requestCount)
            } finally {
                setProxy(context, null)
            }
        }
    }

    private suspend fun withPage(
        context: Context,
        profile: AndroidCreativeComicSiteStorage.ReadProfile? = null,
        origin: String = ORIGIN,
        block: suspend (WebView) -> Unit,
    ) = withContext(Dispatchers.Main) {
        val view = WebView(context)
        try {
            if (profile != null) check(profile.bind(view) && profile.verify(view))
            view.settings.javaScriptEnabled = true
            view.settings.domStorageEnabled = true
            view.settings.blockNetworkLoads = true
            withTimeout(10_000) {
                suspendCancellableCoroutine { done ->
                    view.webViewClient = object : WebViewClient() {
                        override fun onPageFinished(view: WebView, url: String) {
                            if (url == origin && done.isActive) done.resume(Unit)
                        }
                    }
                    view.loadDataWithBaseURL(
                        origin,
                        "<p>Controlled native read fixture</p>",
                        "text/html",
                        "UTF-8",
                        origin,
                    )
                }
            }
            block(view)
        } finally {
            withContext(NonCancellable) { view.destroy() }
        }
    }

    private suspend fun evaluate(view: WebView, expression: String): String = withContext(Dispatchers.Main) {
        withTimeout(10_000) {
            suspendCancellableCoroutine { done ->
                view.evaluateJavascript(expression) { if (done.isActive) done.resume(it) }
            }
        }
    }

    private suspend fun setProxy(context: Context, port: Int?) = withContext(Dispatchers.Main) {
        check(WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE))
        withTimeout(10_000) {
            suspendCancellableCoroutine { done ->
                val complete = Runnable { if (done.isActive) done.resume(Unit) }
                val controller = ProxyController.getInstance()
                if (port == null) {
                    controller.clearProxyOverride(ContextCompat.getMainExecutor(context), complete)
                } else {
                    controller.setProxyOverride(
                        ProxyConfig.Builder().addProxyRule("http://127.0.0.1:$port").build(),
                        ContextCompat.getMainExecutor(context),
                        complete,
                    )
                }
            }
        }
    }

    private class Named(private val name: String) : AndroidCreativeComicSiteStorage.ReadProfile {
        private val profile = ProfileStore.getInstance().getOrCreateProfile(name)
        override fun bind(view: WebView): Boolean {
            WebViewCompat.setProfile(view, name)
            return verify(view)
        }

        override fun verify(view: WebView): Boolean = WebViewCompat.getProfile(view).let {
            it.name == name && it.cookieManager === profile.cookieManager
        }
    }

    private companion object {
        const val ORIGIN = "https://www.creative-comic.tw/"
        const val ADJACENT = "https://www.creative-comic.tw:4443/"
    }
}
