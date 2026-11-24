package mihon.domain.sync.session

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.Base64

abstract class ZaimanhuaAccessTokenContractTest {
    @Test
    fun `pending native state excludes unknown versions while ordinary and unrelated sources still load`() {
        val contract = ZaimanhuaAccessTokenContract
        assertTrue(contract.allowsSourceLoad(contract.PACKAGE, contract.VERSION_CODE + 1, contract.SIGNER, true, true))
        assertFalse(contract.allowsSourceLoad(contract.PACKAGE, contract.VERSION_CODE + 2, contract.SIGNER, true, true))
        assertFalse(contract.allowsSourceLoad(contract.PACKAGE, contract.VERSION_CODE, "0".repeat(64), true, true))
        assertFalse(contract.allowsSourceLoad(contract.PACKAGE, contract.VERSION_CODE, contract.SIGNER, true, false))
        assertTrue(contract.allowsSourceLoad(contract.PACKAGE, contract.VERSION_CODE, contract.SIGNER, true, true))
        assertTrue(contract.allowsSourceLoad(contract.PACKAGE, null, null, false, false))
        assertTrue(contract.allowsSourceLoad("fixture.unrelated", null, null, true, false))
    }

    private fun token(payload: String): String =
        "fixture.${Base64.getUrlEncoder().withoutPadding().encodeToString(payload.toByteArray())}.fixture"

    @Test
    fun `same user and expiry claims map to the same private account on both platforms`() {
        val first = requireNotNull(ZaimanhuaAccessTokenContract.decode(token("""{"uid":123,"exp":100,"nbf":1}""")))
        val second = requireNotNull(ZaimanhuaAccessTokenContract.decode(token("""{"uid":"123","exp":200}""")))
        assertEquals(first.account, second.account)
        assertTrue(first.matchesUserId("123"))
        assertFalse(first.matchesUserId("124"))
        assertEquals(100_000L, first.expiresAtMillis)
        assertTrue(first.activeAt(1000))
        assertFalse(first.activeAt(999))
        assertFalse(first.activeAt(100_000))
        assertFalse(first.toString().contains("123"))
    }

    @Test
    fun `claims reject ambiguous expiry malformed payload and missing account`() {
        listOf(
            "{}", """{"uid":1,"exp":"100"}""", """{"uid":1,"exp":1.5}""",
            """{"uid":1,"exp":9223372036854775807}""", """{"uid":null,"exp":100}""",
            """{"uid":"","exp":100}""", """{"uid":1,"exp":100,"nbf":"1"}""", "[1,2]",
            """{"uid":true,"exp":100}""",
        ).forEach { assertNull(ZaimanhuaAccessTokenContract.decode(token(it))) }
        listOf("", "a.b", "a.b.c.d", "a.!!.c", "a.b.c\n").forEach {
            assertNull(ZaimanhuaAccessTokenContract.decode(it))
        }
        val invalidUtf8 = "{\"uid\":\"".toByteArray() + byteArrayOf(-1) + "\",\"exp\":100}".toByteArray()
        assertNull(
            ZaimanhuaAccessTokenContract.decode(
                "fixture.${Base64.getUrlEncoder().withoutPadding().encodeToString(invalidUtf8)}.fixture",
            ),
        )
    }

    @Test
    fun `only an exact current token material can enter the preference contract`() {
        val value = token("""{"uid":"fixture","exp":100,"nbf":1}""")
        val item = ZaimanhuaAccessTokenContract.rawMaterial(value)
        assertNotNull(ZaimanhuaAccessTokenContract.accepts(item, 50_000))
        assertNull(ZaimanhuaAccessTokenContract.accepts(item, 100_000))
        assertNull(ZaimanhuaAccessTokenContract.accepts(item, 0))
        listOf(
            item.copy(name = "PASSWORD"), item.copy(kind = AuthMaterialKind.STORAGE),
            item.copy(origin = "https://account-api.zaimanhua.com:443"), item.copy(expiresAtMillis = 200_000),
            item.copy(domain = "other.zaimanhua.com"), item.copy(hostOnly = false),
            item.copy(path = "/neighbor"), item.copy(secure = false), item.copy(httpOnly = true),
        ).forEach { assertNull(ZaimanhuaAccessTokenContract.accepts(it, 50_000)) }
    }
}
