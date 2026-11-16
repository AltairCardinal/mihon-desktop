package eu.kanade.tachiyomi.network

import org.junit.Test

class AndroidCookieHttpAttributesTest {
    private val contract = CookieHttpAttributesContract()

    @Test fun partitionedAttributeRejectsEvenWithUnrepresentableValue() =
        contract.partitionedAttributeRejectsEvenWithUnrepresentableValue()

    @Test fun cookieNamesAndValuesAreNotAttributes() = contract.cookieNamesAndValuesAreNotAttributes()
}
