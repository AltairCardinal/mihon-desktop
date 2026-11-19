package mihon.data.sync

import kotlinx.coroutines.runBlocking
import mihon.data.sync.http.SyncHttpBodyLimit
import mihon.data.sync.http.SyncHttpClient
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class SyncHttpResponseBoundaryIntegrationTest {
    @Test
    fun `request byte cap bounds unknown length stream and preserves ordinary response default`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val http = SyncHttpClient(OkHttpClient(), setOf(server.url("/").host), maxBodyBytes = 1024)
            server.enqueue(MockResponse.Builder().chunkedBody("x".repeat(256), 8).build())
            val limited = http.request(server.url("/auth").toString(), "GET").newBuilder()
                .tag(SyncHttpBodyLimit::class.java, SyncHttpBodyLimit(16)).build()
            assertEquals(true, runCatching { http.execute(limited) }.isFailure)
            server.enqueue(MockResponse(body = "x".repeat(256)))
            assertEquals(256, http.execute(http.request(server.url("/books").toString(), "GET")).body.size)
        }
    }

    @Test
    fun `response byte limit accepts limit minus one and limit but rejects limit plus one`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val limit = 16
            val http = SyncHttpClient(OkHttpClient(), setOf(server.url("/").host), maxBodyBytes = limit.toLong())

            for (size in listOf(limit - 1, limit, limit + 1)) {
                val body = "x".repeat(size)
                server.enqueue(MockResponse(body = body))
                val result = runCatching { http.execute(http.request(server.url("/response").toString(), "GET")) }
                assertEquals(size > limit, result.isFailure, "unexpected result for a $size byte response")
                if (size <= limit) assertEquals(body, result.getOrThrow().body.decodeToString())
            }
        }
    }
}
