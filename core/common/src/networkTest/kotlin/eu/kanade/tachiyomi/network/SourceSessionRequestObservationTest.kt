package eu.kanade.tachiyomi.network

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class SourceSessionRequestObservationTest {
    @Test
    fun `a drain waits for the single observation before releasing the original response`() = runBlocking<Unit> {
        val gate = SourceSessionRequestGate()
        val observing = CountDownLatch(1)
        val release = CountDownLatch(1)
        val observations = AtomicInteger()
        val client = client(gate) {
            observations.incrementAndGet()
            observing.countDown()
            check(release.await(5, TimeUnit.SECONDS))
        }
        val response = client.newCall(Request.Builder().url("https://fixture.invalid").build()).execute()
        val reading = async(Dispatchers.IO) { response.use { it.body.string() } }
        try {
            assertTrue(observing.await(5, TimeUnit.SECONDS))
            assertFalse(gate.closeAndAwait(0))
        } finally {
            release.countDown()
        }
        assertEquals("fixture", reading.await())
        response.close()
        assertEquals(1, observations.get())
        assertTrue(gate.closeAndAwait(100))
        assertTrue(gate.reopen())
    }

    @Test
    fun `failed persistence releases ownership once and propagates the failure`() = runBlocking<Unit> {
        val gate = SourceSessionRequestGate()
        val observations = AtomicInteger()
        val client = client(gate) {
            observations.incrementAndGet()
            throw IOException("Synthetic metadata failure")
        }
        val response = client.newCall(Request.Builder().url("https://fixture.invalid").build()).execute()
        assertThrows(IOException::class.java) { response.use { it.body.string() } }
        response.close()
        assertEquals(1, observations.get())
        assertTrue(gate.closeAndAwait(100))
    }

    private fun client(gate: SourceSessionRequestGate, observe: () -> Unit) = OkHttpClient.Builder()
        .addInterceptor(gate.observingInterceptor({ true }, observe))
        .addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body("fixture".toResponseBody()).build()
        }.build()
}
