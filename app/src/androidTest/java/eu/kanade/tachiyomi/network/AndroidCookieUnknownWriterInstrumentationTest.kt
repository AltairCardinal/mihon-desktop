package eu.kanade.tachiyomi.network

import android.webkit.CookieManager
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class AndroidCookieUnknownWriterInstrumentationTest {
    @Test fun unknownSaveDoesNotRequireMainAndCannotClaimSettledObservation() = runBlocking<Unit> {
        val network = Injekt.get<NetworkHelper>()
        withTimeout(10_000) { while (network.sessions.status != AndroidCookieSessionStatus.Ready) delay(10) }
        val url = "https://unknown.example.test/".toHttpUrl()
        val jar = AndroidCookieJar()
        val watch = AndroidCookieChanges.watch(
            CookieScope("unknown-writer", setOf(url.host)),
            CookieKey("auth", url.host, "/"),
            url,
        )!!
        val done = CountDownLatch(1)
        var completedWhileMainWaited = false
        lateinit var worker: Thread
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            worker = Thread {
                try {
                    jar.saveFromResponse(
                        url,
                        listOf(
                            Cookie.Builder().name("auth").value("fixed")
                                .hostOnlyDomain(
                                    url.host,
                                ).path("/").expiresAt(System.currentTimeMillis() + 60_000).build(),
                        ),
                    )
                } finally {
                    done.countDown()
                }
            }.apply { start() }
            completedWhileMainWaited = done.await(1500, TimeUnit.MILLISECONDS)
        }
        assertTrue(done.await(12, TimeUnit.SECONDS))
        worker.join(1000)
        assertTrue(CookieManager.getInstance().getCookie(url.toString()).orEmpty().contains("auth=fixed"))
        assertTrue("Unknown local save newly requires the Main Looper", completedWhileMainWaited)
        assertEquals(
            AndroidCookieObservation.NeedsAdapter,
            AndroidCookieChanges.collect(watch, AndroidCookieChanges.begin(watch), jar),
        )
        AndroidCookieChanges.close(watch)
    }
}
