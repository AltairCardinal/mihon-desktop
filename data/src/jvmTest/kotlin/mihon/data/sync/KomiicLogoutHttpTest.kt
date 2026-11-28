package mihon.data.sync

import eu.kanade.tachiyomi.network.CookieKey
import eu.kanade.tachiyomi.network.CookiePartitionKnowledge
import eu.kanade.tachiyomi.network.SessionCookie
import eu.kanade.tachiyomi.network.SessionCookieSameSite
import mihon.data.sync.session.SourceSessionLogoutHttp
import mihon.domain.sync.session.KomiicSourceSession
import mihon.domain.sync.session.SourceSessionCookieContract
import mihon.domain.sync.session.SourceSessionCookieDomain
import mihon.domain.sync.session.SourceSessionLogoutContract
import mihon.domain.sync.session.SourceSessionLogoutContracts
import mihon.domain.sync.session.SourceSessionLogoutResponseEvidence
import okhttp3.Headers
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class KomiicLogoutHttpTest {
    private val now = 1_800_000_000_000L

    @Test
    fun `Komiic response evidence requires an explicit fixed plugin declaration`() {
        val default = contract().copy(responseEvidence = SourceSessionLogoutResponseEvidence.HOST_ONLY_NO_CONTENT)
        response(default).use { response ->
            assertFalse(SourceSessionLogoutHttp.verifies(default, listOf(cookie()), response, now))
        }
        response(default, headers = listOf(deletionHeaders()[1]), status = 204).use { response ->
            assertFalse(SourceSessionLogoutHttp.verifies(default, listOf(cookie()), response, now))
        }
        assertThrows(IllegalArgumentException::class.java) { contract(versionCode = 106010L) }
        assertThrows(IllegalArgumentException::class.java) { contract().copy(encodedPath = "/neighbor") }
    }

    @Test
    fun `real Komiic three-scope deletion response proves the declared domain logout`() {
        val contract = checkNotNull(SourceSessionLogoutContracts.production().find(KomiicSourceSession.cookieContract))
        response(contract).use { response ->
            assertTrue(SourceSessionLogoutHttp.verifies(contract, listOf(cookie()), response, now))
        }
    }

    @Test
    fun `wrong domain wrong path and duplicate scope cannot prove Komiic logout`() {
        val contract = contract()
        val malformed = listOf(
            deletionHeaders().map { it.replace("Domain=komiic.com", "Domain=other.example") },
            deletionHeaders().map { it.replace("Domain=komiic.test", "Domain=other.example") },
            deletionHeaders().map { it.replace("Path=/;", "Path=/neighbor;") },
            deletionHeaders() + deletionHeaders().last(),
            deletionHeaders().dropLast(1) + deletionHeaders().first(),
            deletionHeaders().drop(1),
            deletionHeaders().map { it.replace("Max-Age=0", "Max-Age=3600") },
            deletionHeaders().map { it.replace("Max-Age=0", "Max-Age=-1") },
            deletionHeaders().map { it.replace("Max-Age=0", "Expires=Thu, 01 Jan 1970 00:00:00 GMT") },
            deletionHeaders().map { it.replace("; Secure", "") },
            deletionHeaders().map { "$it; Partitioned" },
            deletionHeaders().map { "$it; Path=/" },
            deletionHeaders().map { it.replace("Max-Age=0", "Max-Age=0; Max-Age=3600") },
        )
        for ((index, headers) in malformed.withIndex()) {
            response(contract, headers = headers).use { response ->
                assertFalse(
                    SourceSessionLogoutHttp.verifies(contract, listOf(cookie()), response, now),
                    "Malformed deletion case $index",
                )
            }
        }
    }

    @Test
    fun `only the exact sent preimage and declared scope can prove logout`() {
        val contract = contract()
        val states = listOf(
            emptyList(),
            listOf(cookie().copy(path = "/neighbor")),
            listOf(cookie().copy(canonicalDomain = "komiic.test")),
            listOf(cookie().copy(hostOnly = true)),
            listOf(cookie().copy(secure = false)),
            listOf(cookie().copy(expiresAt = now - 1)),
            listOf(cookie(), cookie()),
        )
        for (preimage in states) {
            response(contract).use { response ->
                assertFalse(SourceSessionLogoutHttp.verifies(contract, preimage, response, now))
            }
        }
        for (sent in listOf("", "komiic-access-token=other", "komiic-access-token=value; komiic-access-token=value")) {
            response(contract, sentCookie = sent).use { response ->
                assertFalse(SourceSessionLogoutHttp.verifies(contract, listOf(cookie()), response, now))
            }
        }
    }

    @Test
    fun `cached synthetic redirect and changed bridge responses cannot prove Komiic logout`() {
        val contract = contract()
        val valid = response(contract)
        try {
            val synthetic = valid.newBuilder().networkResponse(null).build()
            synthetic.use { assertFalse(SourceSessionLogoutHttp.verifies(contract, listOf(cookie()), it, now)) }
            val inserted = response(contract, headers = deletionHeaders().dropLast(1)).newBuilder()
                .headers(deletionResponseHeaders(deletionHeaders())).build()
            inserted.use { assertFalse(SourceSessionLogoutHttp.verifies(contract, listOf(cookie()), it, now)) }
            val changedStatus = valid.newBuilder().code(204).build()
            changedStatus.use { assertFalse(SourceSessionLogoutHttp.verifies(contract, listOf(cookie()), it, now)) }
            val redirected = valid.newBuilder().priorResponse(valid.networkResponse).build()
            redirected.use { assertFalse(SourceSessionLogoutHttp.verifies(contract, listOf(cookie()), it, now)) }
            for (target in listOf("https://komiic.com/auth/other", "https://komiic.test/auth/logout")) {
                response(contract, actualUrl = target).use {
                    assertFalse(SourceSessionLogoutHttp.verifies(contract, listOf(cookie()), it, now))
                }
            }
            response(contract, actualMethod = "GET").use {
                assertFalse(SourceSessionLogoutHttp.verifies(contract, listOf(cookie()), it, now))
            }
        } finally {
            valid.close()
        }
    }

    private fun contract(versionCode: Long = 106011L) = SourceSessionLogoutContract(
        SourceSessionCookieContract(
            "komiic-access",
            1,
            "eu.kanade.tachiyomi.extension.zh.komiic",
            "9add655a78e96c4ec7a53ef89dccb557cb5d767489fac5e785d671a5a75d4da2",
            setOf(792_932_060_924_485_302L),
            "https://komiic.com:443",
            setOf(CookieKey("komiic-access-token", "komiic.com", "/")),
            SourceSessionCookieDomain.EXACT_SITE_DOMAIN,
            ownerVersionCodes = setOf(versionCode),
        ),
        "/auth/logout",
        SourceSessionLogoutResponseEvidence.KOMIIC_EXACT_SITE_DOMAIN,
    )

    private fun cookie() = SessionCookie(
        "komiic-access-token",
        "value",
        "komiic.com",
        false,
        "/",
        now + 3_600_000,
        true,
        false,
        SessionCookieSameSite.UNSPECIFIED,
        partitionKnowledge = CookiePartitionKnowledge.UNPARTITIONED,
    )

    private fun deletionHeaders() = listOf(
        "komiic-access-token=; Domain=komiic.test; Path=/; Max-Age=0; Secure",
        "komiic-access-token=; Path=/; Max-Age=0; Secure",
        "komiic-access-token=; Domain=komiic.com; Path=/; Max-Age=0; Secure",
    )

    private fun deletionResponseHeaders(values: List<String>) = Headers.Builder().apply {
        values.forEach { add("Set-Cookie", it) }
    }.build()

    private fun response(
        contract: SourceSessionLogoutContract,
        headers: List<String> = deletionHeaders(),
        sentCookie: String = "komiic-access-token=value",
        actualUrl: String = "https://komiic.com/auth/logout",
        actualMethod: String = "POST",
        status: Int = 200,
    ): Response {
        val action = SourceSessionLogoutHttp.request(contract)
        val sent = Request.Builder().url(actualUrl)
            .method(actualMethod, if (actualMethod == "POST") action.body else null)
            .header("Cookie", sentCookie).build()
        val raw = Response.Builder().request(sent).protocol(Protocol.HTTP_1_1).code(status).message("OK")
            .headers(deletionResponseHeaders(headers)).build()
        return raw.newBuilder().request(action).networkResponse(raw).body("".toResponseBody()).build()
    }
}
