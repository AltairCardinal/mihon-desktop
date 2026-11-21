package mihon.data.sync.session

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mihon.domain.sync.session.ZaimanhuaAccessTokenContract
import okhttp3.CookieJar
import okhttp3.OkHttpClient
import okhttp3.Request

/** No plugin credential interceptor, Cookie, redirect, or HTTP cache may turn this proof into a different login. */
class ZaimanhuaAccountProof(private val clientProvider: () -> OkHttpClient) {
    constructor(client: OkHttpClient) : this({ client })

    suspend fun accepts(token: String, claims: ZaimanhuaAccessTokenContract.Claims): Boolean = withContext(
        Dispatchers.IO,
    ) {
        val client = clientProvider().newBuilder().cookieJar(CookieJar.NO_COOKIES).cache(null)
            .followRedirects(false).followSslRedirects(false).build()
        client.newCall(
            Request.Builder().url("https://account-api.zaimanhua.com/v1/userInfo/get")
                .header("Authorization", "Bearer $token").header("Referer", "https://www.zaimanhua.com/").build(),
        ).execute().use { response ->
            if (!response.isSuccessful) return@use false
            val bytes = response.peekBody(65537).bytes()
            if (bytes.size > 65536) return@use false
            val result = Json.parseToJsonElement(bytes.decodeToString(throwOnInvalidSequence = true)).jsonObject
            result["errno"]?.jsonPrimitive?.content == "0" &&
                result["data"]?.jsonObject?.get("userInfo")?.jsonObject?.get("uid")?.jsonPrimitive?.content
                    ?.let(claims::matchesUserId) == true
        }
    }
}
