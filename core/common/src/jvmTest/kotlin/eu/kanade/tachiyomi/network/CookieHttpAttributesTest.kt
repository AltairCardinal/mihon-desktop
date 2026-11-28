package eu.kanade.tachiyomi.network

import org.junit.jupiter.api.Test

class CookieHttpAttributesTest {
    private val contract = CookieHttpAttributesContract()

    @Test fun partitionedAttributeRejectsEvenWithUnrepresentableValue() =
        contract.partitionedAttributeRejectsEvenWithUnrepresentableValue()

    @Test fun cookieNamesAndValuesAreNotAttributes() = contract.cookieNamesAndValuesAreNotAttributes()
}
