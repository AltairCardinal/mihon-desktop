package mihon.desktop.extension

import okhttp3.Dns
import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList

class Sb07LoopbackTransportTest {
    @Test
    fun `undeclared hosts and a replaced DNS cannot create an external connection`() {
        Sb07LoopbackTransport(setOf("account-fixture.invalid")) {
            error("Rejected fixture routes must not reach an HTTP server")
        }.use { fixture ->
            val client = fixture.client(OkHttpClient())
            val customDns = client.newBuilder().dns(
                Dns {
                    listOf(InetAddress.getByAddress(byteArrayOf(192.toByte(), 0, 2, 1)))
                },
            ).build()
            try {
                assertThrows(IllegalStateException::class.java) {
                    client.newCall(Request.Builder().url("https://undeclared.invalid/").build()).execute().close()
                }
                assertThrows(IllegalStateException::class.java) {
                    customDns.newCall(
                        Request.Builder().url("https://account-fixture.invalid/").build(),
                    ).execute().close()
                }
                assertEquals(0, fixture.requests.size)
            } finally {
                client.connectionPool.evictAll()
                client.dispatcher.executorService.shutdown()
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["http", "https"])
    fun `physical routing preserves original URL and the complete interceptor chain`(scheme: String) {
        val observed = CopyOnWriteArrayList<String>()
        val base = OkHttpClient.Builder().addInterceptor { chain ->
            observed += chain.request().url.toString()
            chain.proceed(chain.request().newBuilder().header("X-Original-Interceptor", "executed").build())
        }.build()
        Sb07LoopbackTransport(setOf("account-fixture.invalid")) { request ->
            assertEquals("account-fixture.invalid", request.host)
            assertEquals("executed", request.headers["X-Original-Interceptor"])
            assertEquals("/original?fixture=1", request.path)
            Sb07LoopbackTransport.Response(
                body = "actual local HTTP",
                headers = Headers.headersOf("X-Fixture", "local"),
            )
        }.use { fixture ->
            val client = fixture.client(base)
            val url = "$scheme://account-fixture.invalid/original?fixture=1"
            try {
                client.newCall(Request.Builder().url(url).build()).execute().use { response ->
                    assertEquals(200, response.code)
                    assertEquals("actual local HTTP", response.body.string())
                    assertEquals("local", response.header("X-Fixture"))
                    assertEquals(url, response.request.url.toString())
                }
                assertEquals(listOf(url), observed)
                assertEquals(1, fixture.requests.size)
            } finally {
                client.connectionPool.evictAll()
                client.dispatcher.executorService.shutdown()
            }
        }
    }
}
