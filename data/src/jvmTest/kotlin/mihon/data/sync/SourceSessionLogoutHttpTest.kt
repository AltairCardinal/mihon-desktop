package mihon.data.sync

import eu.kanade.tachiyomi.network.CookieKey
import eu.kanade.tachiyomi.network.CookiePartitionKnowledge
import eu.kanade.tachiyomi.network.SessionCookie
import eu.kanade.tachiyomi.network.SessionCookieSameSite
import mihon.data.sync.session.SourceSessionLogoutHttp
import mihon.domain.sync.session.SourceSessionCookieContract
import mihon.domain.sync.session.SourceSessionLogoutContract
import mihon.domain.sync.session.SourceSessionScope
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test

class SourceSessionLogoutHttpTest {
    @Test
    fun `default host-only contract proves only the complete HTTP 204 deletion`() {
        MockWebServer().use { server ->
            server.start()
            val contract = contract(server, setOf("sid"))
            val client = OkHttpClient()
            for (code in listOf(204, 200)) {
                server.enqueue(
                    MockResponse.Builder().code(code)
                        .addHeader("Set-Cookie", "sid=; Path=/; Max-Age=0").build(),
                )
                val request = SourceSessionLogoutHttp.request(contract).newBuilder()
                    .header("Cookie", "sid=value").build()
                client.newCall(request).execute().use { response ->
                    assertEquals(
                        code == 204,
                        SourceSessionLogoutHttp.verifies(
                            contract,
                            listOf(cookie(server)),
                            response,
                            System.currentTimeMillis(),
                        ),
                    )
                }
            }
        }
    }

    @Test
    fun `partial preimage cannot prove logout of a complete declared group`() {
        MockWebServer().use { server ->
            server.start()
            val contract = contract(server, setOf("sid", "access"))
            server.enqueue(
                MockResponse.Builder().code(204)
                    .addHeader("Set-Cookie", "sid=; Path=/; Max-Age=0")
                    .addHeader("Set-Cookie", "access=; Path=/; Max-Age=0").build(),
            )
            val request = SourceSessionLogoutHttp.request(contract).newBuilder().header("Cookie", "sid=value").build()
            OkHttpClient().newCall(request).execute().use { response ->
                assertFalse(
                    SourceSessionLogoutHttp.verifies(
                        contract,
                        listOf(cookie(server)),
                        response,
                        System.currentTimeMillis(),
                    ),
                )
            }
        }
    }

    @Test
    fun `interceptor inserted deletion header is not server logout evidence`() {
        MockWebServer().use { server ->
            server.start()
            val contract = contract(server, setOf("sid"))
            server.enqueue(MockResponse(code = 204))
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                chain.proceed(chain.request()).newBuilder()
                    .addHeader("Set-Cookie", "sid=; Path=/; Max-Age=0").build()
            }.build()
            val request = SourceSessionLogoutHttp.request(contract).newBuilder().header("Cookie", "sid=value").build()
            client.newCall(request).execute().use { response ->
                assertFalse(
                    SourceSessionLogoutHttp.verifies(
                        contract,
                        listOf(cookie(server)),
                        response,
                        System.currentTimeMillis(),
                    ),
                )
            }
        }
    }

    private fun cookie(server: MockWebServer) = SessionCookie(
        "sid", "value", server.url("/").host, true, "/", System.currentTimeMillis() + 3600000,
        false, true, SessionCookieSameSite.LAX, partitionKnowledge = CookiePartitionKnowledge.UNPARTITIONED,
    )

    private fun contract(server: MockWebServer, names: Set<String>) = SourceSessionLogoutContract(
        SourceSessionCookieContract(
            "fixture-logout",
            1,
            "fixture.source",
            "a".repeat(64),
            setOf(1L),
            SourceSessionScope.canonicalOrigin(server.url("/").toString())!!,
            names.mapTo(linkedSetOf()) { CookieKey(it, server.url("/").host, "/") },
        ),
        "/logout",
    )
}
