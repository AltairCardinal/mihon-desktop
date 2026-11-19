package mihon.data.sync.session

import eu.kanade.tachiyomi.network.CookieKey
import eu.kanade.tachiyomi.network.SessionCookie
import mihon.domain.sync.session.SourceSessionLogoutContract
import okhttp3.CacheControl
import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

/** Shared HTTP evidence only. Each platform separately proves the exact native write and generation. */
object SourceSessionLogoutHttp {
    fun request(contract: SourceSessionLogoutContract): Request {
        val endpoint = contract.cookieContract.origin.toHttpUrlOrNull()!!.newBuilder()
            .encodedPath(contract.encodedPath).build()
        return Request.Builder().url(endpoint).post(ByteArray(0).toRequestBody())
            .cacheControl(CacheControl.Builder().noCache().noStore().build()).build()
    }

    fun verifies(
        contract: SourceSessionLogoutContract,
        preimage: List<SessionCookie>,
        response: Response,
        nowMillis: Long,
    ): Boolean {
        val endpoint = request(contract).url
        val network = response.networkResponse ?: return false
        val sent = network.request.headers.values("Cookie").flatMap { it.split(';') }.map { it.trim() }
        val exactPreimage = preimage.isNotEmpty() &&
            preimage.map { it.key }.toSet() == contract.cookieContract.cookieKeys &&
            preimage.map { it.name }.distinct().size == preimage.size &&
            preimage.all { cookie ->
                sent.filter { it.substringBefore('=') == cookie.name } ==
                    listOf("${cookie.name}=${cookie.value}")
            }
        val rawDeletionHeaders = network.headers.values("Set-Cookie")
        val deletes = rawDeletionHeaders.mapNotNull { line ->
            Cookie.parse(endpoint, line)?.takeIf { it.persistent && it.hostOnly && it.expiresAt <= nowMillis }
                ?.let { CookieKey(it.name, it.domain, it.path) }
        }.toSet()
        return response.code == 204 && network.code == 204 && response.priorResponse == null &&
            network.request.url == endpoint && network.request.method == "POST" && exactPreimage &&
            deletes == contract.cookieContract.cookieKeys && rawDeletionHeaders.size == deletes.size &&
            response.headers.values("Set-Cookie") == rawDeletionHeaders
    }
}
