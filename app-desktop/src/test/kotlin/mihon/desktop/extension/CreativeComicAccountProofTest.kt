package mihon.desktop.extension

import kotlinx.coroutines.runBlocking
import mihon.data.sync.session.CreativeComicAccountProof
import okhttp3.Authenticator
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class CreativeComicAccountProofTest {
    private val now = 1_800_000_000_000L
    private val token = jwt("{\"exp\":1800000060,\"sub\":\"untrusted-jwt-user\"}")

    @Test
    fun `proof uses fixed TLS endpoint server identity and isolated credentials`() = runBlocking {
        val sideEffects = AtomicInteger()
        val base = OkHttpClient.Builder()
            .cookieJar(object : CookieJar {
                override fun loadForRequest(url: HttpUrl): List<Cookie> {
                    sideEffects.incrementAndGet()
                    return listOf(Cookie.Builder().name("private").value("secret").domain(url.host).build())
                }
                override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
                    sideEffects.incrementAndGet()
                }
            })
            .addInterceptor { chain ->
                sideEffects.incrementAndGet()
                chain.proceed(chain.request().newBuilder().header("X-Private", "secret").build())
            }
            .addNetworkInterceptor { chain ->
                sideEffects.incrementAndGet()
                chain.proceed(chain.request())
            }
            .authenticator(
                Authenticator { _, _ ->
                    sideEffects.incrementAndGet()
                    null
                },
            )
            .proxyAuthenticator(
                Authenticator { _, _ ->
                    sideEffects.incrementAndGet()
                    null
                },
            )
            .build()
        Sb07LoopbackTransport(setOf("api.creative-comic.tw")) {
            Sb07LoopbackTransport.Response(
                body = "{\"data\":{\"id\":\"server-account\"}}",
                headers = Headers.headersOf("Set-Cookie", "private=changed; Path=/; Secure"),
            )
        }.use { transport ->
            val result = CreativeComicAccountProof { now }.verify(transport.client(base), token, "Frozen UA")
            val verified = assertInstanceOf(CreativeComicAccountProof.Result.Verified::class.java, result)
            assertEquals("server-account", verified.accountId)
            assertEquals(1_800_000_060_000L, verified.expiresAtMillis)
            assertFalse(verified.toString().contains("server-account"))
            assertFalse(verified.toString().contains(token))
            val request = transport.requests.single()
            assertEquals("api.creative-comic.tw", request.host)
            assertEquals("/member", request.path)
            assertEquals("GET", request.method)
            assertEquals("Bearer $token", request.headers["Authorization"])
            assertEquals("web_desktop", request.headers["device"])
            assertEquals("Frozen UA", request.headers["User-Agent"])
            assertEquals(null, request.headers["Cookie"])
            assertEquals(null, request.headers["X-Private"])
            assertEquals(0, sideEffects.get())
            assertTrue(transport.deniedHosts.isEmpty())
            assertTrue(transport.deniedSocketRoutes.isEmpty())
        }
    }

    @Test
    fun `invalid expiry and malformed tokens never make a request`() = runBlocking {
        Sb07LoopbackTransport(setOf("api.creative-comic.tw")) {
            Sb07LoopbackTransport.Response(body = "{\"data\":{\"id\":1}}")
        }.use { transport ->
            val proof = CreativeComicAccountProof { now }
            val client = transport.client(OkHttpClient())
            listOf(
                "invalid",
                jwt("{}"),
                jwt("{\"exp\":1800000000}"),
                jwt("{\"exp\":-1}"),
                jwt("{\"exp\":9223372036854775807}"),
                jwt("{\"exp\":1800000001.5}"),
                jwt("{\"exp\":\"1800000060\"}"),
                "x".repeat(8193),
            ).forEach { invalid ->
                assertEquals(CreativeComicAccountProof.Result.Rejected, proof.verify(client, invalid))
            }
            assertTrue(transport.arrivals.isEmpty())
        }
    }

    @Test
    fun `redirect and unauthorized responses do not follow or refresh`() = runBlocking {
        val authCalls = AtomicInteger()
        val base = OkHttpClient.Builder().authenticator(
            Authenticator { _, _ ->
                authCalls.incrementAndGet()
                null
            },
        ).build()
        listOf(302, 401).forEach { code ->
            Sb07LoopbackTransport(setOf("api.creative-comic.tw", "other.example")) {
                Sb07LoopbackTransport.Response(
                    code = code,
                    body = "{\"data\":{\"id\":\"not-proof\"}}",
                    headers = Headers.headersOf(
                        "Location",
                        "https://other.example/leak",
                        "WWW-Authenticate",
                        "Basic realm=test",
                    ),
                )
            }.use { transport ->
                assertEquals(
                    CreativeComicAccountProof.Result.Rejected,
                    CreativeComicAccountProof { now }.verify(transport.client(base), token),
                )
                assertEquals(1, transport.arrivals.size)
                assertEquals("api.creative-comic.tw", transport.arrivals.single().host)
                assertEquals(0, authCalls.get())
            }
        }
    }

    @Test
    fun `only bounded structured server identity is accepted`() = runBlocking {
        listOf(
            "{}",
            "{\"data\":{}}",
            "{\"data\":{\"id\":null}}",
            "{\"data\":{\"id\":true}}",
            "{\"data\":{\"id\":\"\"}}",
            "{\"data\":{\"id\":0}}",
            " ".repeat(17000),
        ).forEach { body ->
            Sb07LoopbackTransport(setOf("api.creative-comic.tw")) {
                Sb07LoopbackTransport.Response(body = body)
            }.use { transport ->
                assertEquals(
                    CreativeComicAccountProof.Result.Rejected,
                    CreativeComicAccountProof { now }.verify(transport.client(OkHttpClient()), token),
                )
                assertEquals(1, transport.arrivals.size)
            }
        }
        Sb07LoopbackTransport(setOf("api.creative-comic.tw")) {
            Sb07LoopbackTransport.Response(body = "{\"data\":{\"id\":42}}")
        }.use { transport ->
            val result = CreativeComicAccountProof { now }.verify(transport.client(OkHttpClient()), token)
            assertEquals(
                "42",
                assertInstanceOf(CreativeComicAccountProof.Result.Verified::class.java, result).accountId,
            )
        }
    }

    @Test
    fun `account and expiry must each have an unambiguous source`() = runBlocking {
        val proof = CreativeComicAccountProof { now }
        val base = OkHttpClient()
        listOf(
            """{"data":{"id":"first","id":"second"}}""",
            """{"data":{"id":"first"},"data":{"id":"second"}}""",
            """{"data":{"id":"first","\u0069d":"second"}}""",
        ).forEach { response ->
            Sb07LoopbackTransport(setOf("api.creative-comic.tw")) {
                Sb07LoopbackTransport.Response(body = response)
            }.use { transport ->
                assertEquals(CreativeComicAccountProof.Result.Rejected, proof.verify(transport.client(base), token))
                assertEquals(1, transport.arrivals.size)
            }
        }
        Sb07LoopbackTransport(setOf("api.creative-comic.tw")) {
            Sb07LoopbackTransport.Response(body = """{"data":{"id":"account"}}""")
        }.use { transport ->
            val duplicateExpiry = jwt("""{"exp":1,"exp":1800000060}""")
            assertEquals(
                CreativeComicAccountProof.Result.Rejected,
                proof.verify(transport.client(base), duplicateExpiry),
            )
            assertTrue(transport.arrivals.isEmpty())
        }
    }

    @Test
    fun `streamed account response is bounded without a content length`() = runBlocking {
        val identity = """{"data":{"id":"account"}}"""
        val response = identity.padEnd(16_384)
        val proof = CreativeComicAccountProof { now }
        for (body in listOf(response, "$response ")) {
            Sb07LoopbackTransport(setOf("api.creative-comic.tw")) {
                Sb07LoopbackTransport.Response(body = body, chunked = true)
            }.use { transport ->
                val result = proof.verify(transport.client(OkHttpClient()), token)
                if (body == response) {
                    assertEquals(
                        "account",
                        assertInstanceOf(CreativeComicAccountProof.Result.Verified::class.java, result).accountId,
                    )
                } else {
                    assertEquals(CreativeComicAccountProof.Result.Rejected, result)
                }
                assertEquals(1, transport.arrivals.size)
            }
        }
    }

    @Test
    fun `service unavailable does not replay the proof request`() = runBlocking {
        Sb07LoopbackTransport(setOf("api.creative-comic.tw")) {
            Sb07LoopbackTransport.Response(
                code = 503,
                headers = Headers.headersOf("Retry-After", "0"),
            )
        }.use { transport ->
            val result = CreativeComicAccountProof { now }.verify(transport.client(OkHttpClient()), token)
            assertEquals(CreativeComicAccountProof.Result.Rejected, result)
            assertEquals(1, transport.arrivals.size)
        }
    }

    @Test
    fun `expiry is rechecked after HTTP proof`() = runBlocking {
        val current = AtomicLong(now)
        Sb07LoopbackTransport(setOf("api.creative-comic.tw")) {
            current.set(1_800_000_060_000L)
            Sb07LoopbackTransport.Response(body = "{\"data\":{\"id\":42}}")
        }.use { transport ->
            assertEquals(
                CreativeComicAccountProof.Result.Rejected,
                CreativeComicAccountProof(current::get).verify(transport.client(OkHttpClient()), token),
            )
            assertEquals(1, transport.arrivals.size)
        }
    }

    private fun jwt(payload: String): String {
        fun encode(
            value: String,
        ) = Base64.getUrlEncoder().withoutPadding().encodeToString(value.toByteArray(Charsets.UTF_8))
        val header = encode("{\"alg\":\"HS256\"}")
        val signature = encode("synthetic-signature")
        return "$header.${encode(payload)}.$signature"
    }
}
