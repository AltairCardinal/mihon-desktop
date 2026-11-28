package eu.kanade.tachiyomi.network

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

class AndroidCookieNavigationOverflowInstrumentationTest {
    @Test fun revisitingSixteenthHostStaysSupportedAndSeventeenthMarksUnsupported() = runBlocking {
        val network = Injekt.get<NetworkHelper>()
        withTimeout(10_000) { while (network.sessions.status != AndroidCookieSessionStatus.Ready) delay(10) }
        val url = "https://nav-1.example.test/".toHttpUrl()
        val watch = AndroidCookieChanges.watch(
            CookieScope("nav-overflow-art", setOf(url.host)),
            CookieKey("auth", url.host, "/"),
            url,
        )!!
        try {
            val visit = AndroidCookieChanges.openWebView(url)
            for (index in 2..16) {
                AndroidCookieChanges.webViewNavigation(visit, "https://nav-$index.example.test/".toHttpUrl())
            }
            val beforeRevisit = AndroidCookieChanges.events(watch).events.last().operation
            AndroidCookieChanges.webViewNavigation(visit, "https://nav-16.example.test/history".toHttpUrl())
            val afterRevisit = AndroidCookieChanges.events(watch).events.last().operation
            AndroidCookieChanges.returnFromWebView(visit)

            assertTrue(afterRevisit > beforeRevisit)
            val seqAfterRevisit = AndroidCookieChanges.events(watch).events.last().sequence
            assertFalse(AndroidCookieChanges.events(watch, seqAfterRevisit).rescanRequired)
            assertTrue(
                AndroidCookieChanges.collect(
                    watch,
                    AndroidCookieChanges.begin(watch),
                    network.cookieJar,
                ) is AndroidCookieObservation.Observed,
            )

            // Now exceed 16 distinct hosts in a single visit and verify process-level unsupported latch.
            val overflowVisit = AndroidCookieChanges.openWebView(url)
            for (index in 2..16) {
                AndroidCookieChanges.webViewNavigation(overflowVisit, "https://nav-$index.example.test/".toHttpUrl())
            }
            AndroidCookieChanges.webViewNavigation(overflowVisit, "https://nav-17.example.test/".toHttpUrl())
            AndroidCookieChanges.returnFromWebView(overflowVisit)

            val seqAfterOverflow = AndroidCookieChanges.events(watch).events.last().sequence
            assertTrue(AndroidCookieChanges.events(watch, seqAfterOverflow).rescanRequired)
            assertEquals(
                AndroidCookieObservation.NeedsAdapter,
                AndroidCookieChanges.collect(
                    watch,
                    AndroidCookieChanges.begin(watch),
                    network.cookieJar,
                ),
            )
        } finally {
            AndroidCookieChanges.close(watch)
        }
    }
}
