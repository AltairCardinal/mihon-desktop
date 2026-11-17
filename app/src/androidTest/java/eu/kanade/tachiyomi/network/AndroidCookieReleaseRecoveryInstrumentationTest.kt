package eu.kanade.tachiyomi.network

import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.test.platform.app.InstrumentationRegistry
import eu.kanade.presentation.theme.TachiyomiPreviewTheme
import eu.kanade.presentation.webview.WebViewScreenContent
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.HttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.FixMethodOrder
import org.junit.Rule
import org.junit.Test
import org.junit.runners.MethodSorters
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class AndroidCookieReleaseRecoveryInstrumentationTest {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val network get() = Injekt.get<NetworkHelper>()
    private lateinit var root: View
    private var show by mutableStateOf(true)
    private val peers = mutableListOf<FaultWebView>()

    private class FaultWebView(context: android.content.Context, val allowDestroy: AtomicBoolean) : WebView(context) {
        val attempts = AtomicInteger()
        var reallyDestroyed = false
        override fun destroy() {
            attempts.incrementAndGet()
            if (!allowDestroy.get()) throw IllegalStateException("fixed native release fault")
            super.destroy()
            reallyDestroyed = true
        }
    }

    private suspend fun ready() {
        withTimeout(10_000) { while (network.sessions.status != AndroidCookieSessionStatus.Ready) delay(10) }
    }
    private fun mount(url: HttpUrl, faultChildOnly: Boolean = false): AndroidCookieWatch {
        val watch = AndroidCookieChanges.watch(
            CookieScope("release-${url.port}", setOf(url.host)),
            CookieKey("auth", url.host, "/"),
            url,
        )!!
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
                        nativeWebViewFactory = { context ->
                            FaultWebView(context, AtomicBoolean(faultChildOnly && peers.isEmpty())).also {
                                peers.add(it)
                            }
                        },
                    )
                }
            }
        }
        compose.waitUntil(10_000) {
            var loaded = false
            instrumentation.runOnMainSync {
                loaded =
                    peers.firstOrNull()?.let { it.url?.contains("/main") == true && it.progress == 100 } == true
            }
            loaded
        }
        return watch
    }
    private fun observation(watch: AndroidCookieWatch) =
        AndroidCookieChanges.collect(watch, AndroidCookieChanges.begin(watch), network.cookieJar)

    @Test fun aRootExitHasAProcessOwnerRetryAfterTheCompositionIsGone() = runBlocking<Unit> {
        ready()
        MockWebServer().also {
            it.start()
            it.enqueue(MockResponse.Builder().body("fixed page").build())
        }.use { server ->
            val watch = mount(server.url("/main"))
            val peer = peers.single()
            compose.runOnIdle { show = false }
            compose.waitForIdle()
            assertTrue(peer.attempts.get() >= 1)
            assertTrue(!peer.reallyDestroyed)
            assertEquals(AndroidCookieObservation.Busy, observation(watch))
            peer.allowDestroy.set(true)
            compose.waitUntil(10_000) { peer.reallyDestroyed }
            assertTrue(peer.attempts.get() >= 2)
            assertTrue(observation(watch) is AndroidCookieObservation.Observed)
            assertEquals(
                1,
                AndroidCookieChanges.events(watch).events.count {
                    it.origin == AndroidCookieChangeOrigin.WebViewReturn
                },
            )
            AndroidCookieChanges.close(watch)
        }
    }

    @Test fun bPoppedChildFailureSurvivesRootExitWithoutClosingTheActiveParent() = runBlocking<Unit> {
        ready()
        MockWebServer().also {
            it.start()
            repeat(3) { _ -> it.enqueue(MockResponse.Builder().body("fixed page").build()) }
        }.use { server ->
            val watch = mount(server.url("/main"), faultChildOnly = true)
            val parent = peers.single()
            instrumentation.runOnMainSync {
                val handler = android.os.Handler(android.os.Looper.getMainLooper()) { message ->
                    (message.obj as WebView.WebViewTransport).webView!!.loadUrl(server.url("/popup").toString())
                    true
                }
                val message = android.os.Message.obtain(handler).apply { obj = parent.WebViewTransport() }
                assertTrue(parent.webChromeClient!!.onCreateWindow(parent, false, true, message))
            }
            compose.waitForIdle()
            compose.waitUntil(10_000) {
                var loaded = false
                instrumentation.runOnMainSync {
                    loaded =
                        peers.size == 2 && peers[1].url?.contains("/popup") == true && peers[1].progress == 100
                }
                loaded
            }
            val child = peers[1]
            compose.onNodeWithContentDescription("Close tab").performClick()
            compose.waitForIdle()
            assertEquals(0, parent.attempts.get())
            assertTrue(child.attempts.get() >= 1)
            assertEquals(AndroidCookieObservation.Busy, observation(watch))
            compose.runOnIdle { show = false }
            compose.waitForIdle()
            assertTrue(parent.reallyDestroyed)
            assertEquals(AndroidCookieObservation.Busy, observation(watch))
            child.allowDestroy.set(true)
            compose.waitUntil(10_000) { child.reallyDestroyed }
            assertTrue(child.attempts.get() >= 2)
            assertTrue(observation(watch) is AndroidCookieObservation.Observed)
            AndroidCookieChanges.close(watch)
        }
    }

    @Test fun cRealForegroundReentryRetriesOnlyTheExhaustedNativeOwner() = runBlocking<Unit> {
        ready()
        MockWebServer().also {
            it.start()
            it.enqueue(MockResponse.Builder().body("fixed page").build())
        }.use { server ->
            val watch = mount(server.url("/main"))
            val peer = peers.single()
            compose.runOnIdle { show = false }
            compose.waitForIdle()
            compose.waitUntil(10_000) { peer.attempts.get() == 3 }
            assertEquals(AndroidCookieObservation.Busy, observation(watch))
            val process = androidx.lifecycle.ProcessLifecycleOwner.get()
            assertTrue(process.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED))
            compose.activityRule.scenario.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
            compose.waitUntil(10_000) { process.lifecycle.currentState == androidx.lifecycle.Lifecycle.State.CREATED }
            peer.allowDestroy.set(true)
            compose.activityRule.scenario.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
            compose.waitUntil(10_000) { peer.reallyDestroyed }
            assertEquals(4, peer.attempts.get())
            assertTrue(observation(watch) is AndroidCookieObservation.Observed)
            assertEquals(
                1,
                AndroidCookieChanges.events(watch).events.count {
                    it.origin == AndroidCookieChangeOrigin.WebViewReturn
                },
            )
            AndroidCookieChanges.close(watch)
        }
    }

    @Test fun zPersistentNativeFailureIsBoundedAndStaysClosedAfterPageExit() = runBlocking<Unit> {
        ready()
        MockWebServer().also {
            it.start()
            it.enqueue(MockResponse.Builder().body("fixed page").build())
        }.use { server ->
            val watch = mount(server.url("/main"))
            val peer = peers.single()
            compose.runOnIdle { show = false }
            compose.waitForIdle()
            compose.waitUntil(10_000) { peer.attempts.get() == 3 }
            Thread.sleep(600)
            assertEquals(3, peer.attempts.get())
            assertTrue(!peer.reallyDestroyed)
            assertEquals(AndroidCookieObservation.Busy, observation(watch))
            assertTrue(
                AndroidCookieChanges.events(watch).events.none {
                    it.origin == AndroidCookieChangeOrigin.WebViewReturn
                },
            )
            // The fixture deliberately leaves this owned peer pending; the pinned runner ends the process.
        }
    }
}
