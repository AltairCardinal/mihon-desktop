package mihon.desktop.extension

import kotlinx.coroutines.runBlocking
import mihon.data.sync.session.ZaimanhuaAccountProof
import mihon.domain.sync.session.ZaimanhuaAccessTokenContract
import okhttp3.Cache
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.IOException
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger

@Tag("real-source-account")
class ZaimanhuaProofRoutingTest {
    @Test
    fun `account proof resolves the source route after installation and excludes ambient Cookie and cache`(
        @TempDir root: File,
    ) =
        runBlocking<Unit> {
            val staleCalls = AtomicInteger()
            val siteCalls = AtomicInteger()
            val stale = OkHttpClient.Builder().addInterceptor {
                staleCalls.incrementAndGet()
                throw IOException("Synthetic stale global route")
            }.build()
            val uid = "fixture-route-account"
            val payload = """{"uid":"$uid","exp":4102444800}"""
            val token = "fixture.${Base64.getUrlEncoder().withoutPadding().encodeToString(
                payload.toByteArray(),
            )}.fixture"
            val claims = checkNotNull(ZaimanhuaAccessTokenContract.decode(token))
            Sb07LoopbackTransport(setOf("account-api.zaimanhua.com")) { request ->
                assertEquals("Bearer $token", request.headers["Authorization"])
                assertTrue(request.headers["Cookie"].isNullOrEmpty())
                val actualUid = if (siteCalls.incrementAndGet() == 1) uid else "fixture-other-account"
                Sb07LoopbackTransport.Response(
                    body = """{"errno":0,"data":{"userInfo":{"uid":"$actualUid"}}}""",
                    headers = Headers.headersOf("Cache-Control", "public, max-age=3600"),
                )
            }.use { transport ->
                val cache = Cache(root.resolve("cache"), 1024 * 1024)
                val ambient = object : CookieJar {
                    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) = Unit
                    override fun loadForRequest(url: HttpUrl) = listOf(
                        Cookie.Builder()
                            .name("ambient-auth").value("fixture-cookie").domain(url.host).build(),
                    )
                }
                val routed = transport.client(OkHttpClient.Builder().cache(cache).cookieJar(ambient).build())
                var selected = stale
                val proof = ZaimanhuaAccountProof { selected }
                selected = routed
                try {
                    assertTrue(
                        runCatching { proof.accepts(token, claims) }.getOrDefault(false),
                        "Proof must resolve the source route after the source becomes registered",
                    )
                    assertEquals(0, staleCalls.get())
                    assertTrue(!proof.accepts(token, claims), "Proof must not reuse a cached account response")
                    assertEquals(2, siteCalls.get())
                } finally {
                    routed.connectionPool.evictAll()
                    stale.connectionPool.evictAll()
                    cache.close()
                }
            }
        }
}
