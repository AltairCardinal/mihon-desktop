package eu.kanade.tachiyomi.network

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertNull
import org.junit.Test

class AndroidNativeCookieInfoTest {
    @Test
    fun unfamiliarOrIncompleteNativeSchemaIsNotGuessed() {
        val url = "https://example.test/".toHttpUrl()
        for (line in listOf(
            "a=b; domain=example.test; path=/; Secure=x",
            "a=b; domain=example.test; path=/; HttpOnly=x",
            "a=b; domain=example.test; path=/; Priority=High",
            "a=b; path=/",
            "a=b; domain=example.test",
            "a=b; domain=example.test; path=/; SameSite=other",
            "a=b; domain=example.test; path=/; SameSite",
            "a=b; domain=example.test; path=/; SameSite=",
        )) {
            assertNull("Unknown attributes must not acquire export authority", AndroidNativeCookieInfo.parse(url, line))
        }
    }
}
