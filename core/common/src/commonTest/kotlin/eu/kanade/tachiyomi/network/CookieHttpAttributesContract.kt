package eu.kanade.tachiyomi.network

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue

class CookieHttpAttributesContract {
    fun partitionedAttributeRejectsEvenWithUnrepresentableValue() {
        for (header in listOf("a=b; Partitioned", "a=b; pArTiTiOnEd; Secure", "a=b; Partitioned=unknown")) {
            assertTrue(CookieHttpAttributes.hasPartitioned(header))
        }
    }

    fun cookieNamesAndValuesAreNotAttributes() {
        for (header in listOf("Partitioned=value; Path=/", "a=Partitioned; SameSite=Strict", "a=b; NotPartitioned")) {
            assertFalse(CookieHttpAttributes.hasPartitioned(header))
        }
    }
}
