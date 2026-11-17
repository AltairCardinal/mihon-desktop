package eu.kanade.tachiyomi.network

import android.webkit.WebView
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AndroidCookieReleaseFatalInstrumentationTest {
    @Test fun fatalStopLoadingIsNotConvertedIntoSuccessfulNativeRelease() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync {
            var destroyed = false
            var completed = false
            val peer = object : WebView(instrumentation.targetContext) {
                override fun stopLoading() {
                    throw AssertionError("fixed fatal native fault")
                }
                override fun destroy() {
                    destroyed = true
                    super.destroy()
                }
            }
            assertThrows(AssertionError::class.java) {
                AndroidCookieWebViewReleases.release(peer) { completed = true }
            }
            assertFalse(destroyed)
            assertFalse(completed)
            assertTrue(AndroidCookieWebViewReleases.hasPending)
        }
    }

    @Test fun ordinaryStopLoadingFailureStillDestroysTheNativePeer() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync {
            var destroyed = 0
            var completed = 0
            val peer = object : WebView(instrumentation.targetContext) {
                override fun stopLoading() {
                    throw IllegalStateException("fixed ordinary native fault")
                }
                override fun destroy() {
                    destroyed++
                    super.destroy()
                }
            }
            assertTrue(AndroidCookieWebViewReleases.release(peer) { completed++ })
            assertEquals(1, destroyed)
            assertEquals(1, completed)
            assertTrue(AndroidCookieWebViewReleases.release(peer) { completed++ })
            assertEquals(1, destroyed)
            assertEquals(1, completed)
        }
    }
}
