package mihon.data.sync.session

import eu.kanade.tachiyomi.network.CookieKey
import eu.kanade.tachiyomi.network.SessionCookie
import mihon.domain.sync.session.CopyMangaWebsiteSession
import mihon.domain.sync.session.SourceSessionCookieDomain
import mihon.domain.sync.session.SourceSessionLogoutContract
import mihon.domain.sync.session.SourceSessionLogoutResponseEvidence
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
        if (contract.responseEvidence == SourceSessionLogoutResponseEvidence.COPY_MANGA_WEBSITE) {
            val cookie = preimage.singleOrNull()?.takeIf { contract.cookieContract.accepts(it, nowMillis) }
                ?: return false
            val raw = network.headers.values("Set-Cookie")
            val tokenDeletion = raw.filter { it.substringBefore('=').trim() == CopyMangaWebsiteSession.key.name }
                .singleOrNull() ?: return false
            val attributes = tokenDeletion.split(';').drop(1).map { it.trim() }
            val names = attributes.map { it.substringBefore('=').lowercase() }
            val expires = Cookie.parse(endpoint, tokenDeletion) ?: return false
            return response.code == 200 && network.code == 200 && response.cacheResponse == null &&
                response.priorResponse == null && response.request.url == endpoint &&
                network.request.url == endpoint && network.request.method == "POST" &&
                network.request.headers.values("Authorization") == listOf("Token ${cookie.value}") &&
                response.headers.values("Set-Cookie") == raw &&
                names.distinct().size == names.size && "partitioned" !in names &&
                attributes.singleOrNull { it.substringBefore('=').equals("max-age", ignoreCase = true) }
                    ?.substringAfter('=', "")?.trim() == "0" &&
                expires.persistent && expires.expiresAt <= nowMillis && !expires.hostOnly &&
                CookieKey(expires.name, expires.domain, expires.path) == CopyMangaWebsiteSession.key
        }
        val sent = network.request.headers.values("Cookie").flatMap { it.split(';') }.map { it.trim() }
        val exactPreimage = preimage.isNotEmpty() &&
            preimage.map { it.key }.toSet() == contract.cookieContract.cookieKeys &&
            preimage.map { it.name }.distinct().size == preimage.size &&
            preimage.all { cookie ->
                sent.filter { it.substringBefore('=') == cookie.name } ==
                    listOf("${cookie.name}=${cookie.value}")
            }
        val rawDeletionHeaders = network.headers.values("Set-Cookie")
        val commonEvidence = response.priorResponse == null &&
            network.request.url == endpoint && network.request.method == "POST" && exactPreimage &&
            response.headers.values("Set-Cookie") == rawDeletionHeaders
        if (!commonEvidence) return false
        if (contract.responseEvidence == SourceSessionLogoutResponseEvidence.KOMIIC_EXACT_SITE_DOMAIN) {
            return response.code == 200 && network.code == 200 && response.cacheResponse == null &&
                response.request.url == endpoint && response.request.method == "POST" &&
                preimage.all { contract.cookieContract.accepts(it, nowMillis) } &&
                verifiesKomiicDeletions(rawDeletionHeaders, nowMillis)
        }
        val deletes = rawDeletionHeaders.mapNotNull { line ->
            Cookie.parse(endpoint, line)?.takeIf { it.persistent && it.hostOnly && it.expiresAt <= nowMillis }
                ?.let { CookieKey(it.name, it.domain, it.path) }
        }.toSet()
        return contract.cookieContract.domain == SourceSessionCookieDomain.HOST_ONLY &&
            response.code == 204 && network.code == 204 &&
            deletes == contract.cookieContract.cookieKeys && rawDeletionHeaders.size == deletes.size
    }

    /** The legacy test-domain header is recognized as evidence only; it never becomes a native write target. */
    private fun verifiesKomiicDeletions(headers: List<String>, nowMillis: Long): Boolean {
        if (headers.size != 3) return false
        val scopes = headers.map { line ->
            val attributes = line.split(';').drop(1).map { it.trim() }
            val names = attributes.map { it.substringBefore('=').lowercase() }
            if (names.distinct().size != names.size || "partitioned" in names) return false
            val maxAge = attributes.singleOrNull { it.substringBefore('=').equals("max-age", ignoreCase = true) }
                ?.substringAfter('=', "")?.trim()
            if (maxAge != "0") return false
            val domain = attributes.singleOrNull { it.substringBefore('=').equals("domain", ignoreCase = true) }
                ?.substringAfter('=', "")?.trim()?.removePrefix(".")?.lowercase()
            if (domain != null && domain !in setOf("komiic.com", "komiic.test")) return false
            // Parse the otherwise inapplicable legacy Domain header without requesting or mutating that domain.
            val url = checkNotNull("https://${domain ?: "komiic.com"}/auth/logout".toHttpUrlOrNull())
            val cookie = Cookie.parse(url, line) ?: return false
            if (cookie.name != "komiic-access-token" || !cookie.persistent || !cookie.secure ||
                cookie.path != "/" || cookie.expiresAt > nowMillis || cookie.hostOnly != (domain == null)
            ) {
                return false
            }
            cookie.domain to cookie.hostOnly
        }
        return scopes.toSet() == setOf("komiic.test" to false, "komiic.com" to true, "komiic.com" to false)
    }
}
