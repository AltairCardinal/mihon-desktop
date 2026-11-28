package eu.kanade.tachiyomi.network

import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.test.platform.app.InstrumentationRegistry
import eu.kanade.presentation.theme.TachiyomiPreviewTheme
import eu.kanade.presentation.webview.WebViewScreenContent
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.util.concurrent.atomic.AtomicInteger

class AndroidCookieWebViewOwnerInstrumentationTest {
    @get:Rule val compose = createComposeRule()

    @Test fun nativePopupCallbackKeepsTheParentAndOnlyReturnsAfterTheOwnerLeaves() = runBlocking<Unit> {
        val network = Injekt.get<NetworkHelper>()
        withTimeout(10_000) { while (network.sessions.status != AndroidCookieSessionStatus.Ready) delay(10) }
        MockWebServer().also { it.start() }.use { server ->
            val mainRequests = AtomicInteger()
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.url.encodedPath == "/popup") {
                        return MockResponse.Builder()
                            .body("popup session")
                            .addHeader("Set-Cookie", "screen_auth=fixed; Path=/; Max-Age=3600; HttpOnly; SameSite=Lax")
                            .build()
                    }
                    if (request.url.encodedPath == "/main") mainRequests.incrementAndGet()
                    return MockResponse.Builder().body(
                        "<html><meta name=viewport content='width=device-width,initial-scale=1'>" +
                            "<body style='margin:0'><button style='position:fixed;inset:0;width:100%;height:100%' " +
                            "onclick=\"window.open('/popup')\">test popup</button></body></html>",
                    ).build()
                }
            }
            val url = server.url("/main")
            val watch = AndroidCookieChanges.watch(
                CookieScope("screen-owner", setOf(url.host)),
                CookieKey("screen_auth", url.host, "/"),
                url,
            )!!
            var show by mutableStateOf(true)
            lateinit var root: View
            compose.setContent {
                root = LocalView.current.rootView
                TachiyomiPreviewTheme {
                    if (show) {
                        WebViewScreenContent(
                            onNavigateUp = { show = false },
                            initialTitle = "fixture",
                            url = url.toString(),
                            onShare = {},
                            onOpenInBrowser = {},
                            onClearCookies = {},
                        )
                    }
                }
            }
            fun current(path: String? = null): WebView? {
                fun find(view: View): WebView? {
                    if (view is WebView && view.isShown &&
                        (path == null || view.url?.contains(path) == true)
                    ) {
                        return view
                    }
                    if (view is ViewGroup) {
                        for (index in 0 until view.childCount) {
                            find(view.getChildAt(index))?.let { return it }
                        }
                    }
                    return null
                }
                var found: WebView? = null
                InstrumentationRegistry.getInstrumentation().runOnMainSync { found = find(root) }
                return found
            }
            suspend fun page(path: String): WebView {
                var found: WebView? = null
                kotlinx.coroutines.withTimeoutOrNull(15_000) {
                    while (found == null) {
                        val view = current(path)
                        var matches = false
                        InstrumentationRegistry.getInstrumentation().runOnMainSync {
                            matches = view?.url?.contains(path) == true && view.progress == 100
                        }
                        if (matches) found = view else delay(30)
                    }
                }
                assertTrue(
                    "Native fixture page not ready: $path; main=${mainRequests.get()}; current=${current() != null}",
                    found != null,
                )
                return found!!
            }
            val parent = page("/main")
            assertEquals(
                AndroidCookieObservation.Busy,
                AndroidCookieChanges.collect(watch, AndroidCookieChanges.begin(watch), network.cookieJar),
            )
            // Drive the actual installed native callback and its production transport/window stack.
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                val transport = parent.WebViewTransport()
                val handler = android.os.Handler(android.os.Looper.getMainLooper()) { message ->
                    (message.obj as WebView.WebViewTransport).webView!!.loadUrl(server.url("/popup").toString())
                    true
                }
                val message = android.os.Message.obtain(handler).apply { obj = transport }
                assertTrue(parent.webChromeClient!!.onCreateWindow(parent, false, true, message))
            }
            compose.waitForIdle()
            val popup = page("/popup")
            assertNotSame(parent, popup)
            compose.onNodeWithContentDescription("Close tab").performClick()
            compose.waitForIdle()
            withTimeout(10_000) {
                var restored = false
                while (!restored) {
                    InstrumentationRegistry.getInstrumentation().runOnMainSync {
                        restored = parent.isAttachedToWindow && parent.isShown
                    }
                    if (!restored) delay(30)
                }
            }
            val document = java.util.concurrent.CountDownLatch(1)
            var originalDocument = false
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                parent.evaluateJavascript("document.body.textContent") {
                    originalDocument = it.contains("test popup")
                    document.countDown()
                }
            }
            assertTrue(document.await(10, java.util.concurrent.TimeUnit.SECONDS))
            assertTrue("Parent retained its original native document", originalDocument)
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                org.junit.Assert.assertFalse(popup.isAttachedToWindow)
            }
            assertEquals(1, mainRequests.get())
            assertEquals(
                AndroidCookieObservation.Busy,
                AndroidCookieChanges.collect(watch, AndroidCookieChanges.begin(watch), network.cookieJar),
            )
            compose.runOnIdle { show = false }
            compose.waitForIdle()
            assertTrue(
                AndroidCookieChanges.events(watch).events.any {
                    it.origin == AndroidCookieChangeOrigin.WebViewReturn
                },
            )
            val captured = AndroidCookieChanges.collect(watch, AndroidCookieChanges.begin(watch), network.cookieJar)
                as AndroidCookieObservation.Observed
            assertEquals(AndroidCookieObservationKind.Present, captured.kind)
            assertEquals("Unknown", captured.account)
            AndroidCookieChanges.close(watch)
        }
    }
}
