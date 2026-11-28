package mihon.data.sync.session

import eu.kanade.tachiyomi.network.SessionCookie
import eu.kanade.tachiyomi.network.await
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import mihon.domain.sync.session.CopyMangaWebsiteSession
import mihon.domain.sync.session.SourceSessionAccountIdentity
import mihon.domain.sync.session.SourceSessionLogoutContract
import mihon.domain.sync.session.SourceSessionScope
import mihon.domain.sync.session.SourceSessionSourceTrust
import okhttp3.CacheControl
import okhttp3.CookieJar
import okhttp3.EventListener
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/** Uses only the declared first-party browser bearer to ask the website who it authenticates. */
class CopyMangaWebsiteSessionHttp(private val clientProvider: () -> OkHttpClient) {
    suspend fun account(cookie: SessionCookie, nowMillis: Long): SourceSessionAccountIdentity.Known? {
        if (!CopyMangaWebsiteSession.cookieContract.accepts(cookie, nowMillis)) return null
        val endpoint = CopyMangaWebsiteSession.ORIGIN.toHttpUrl()
            .newBuilder().encodedPath(CopyMangaWebsiteSession.IDENTITY_PATH).build()
        val authorization = "Token ${cookie.value}"
        val request = Request.Builder().url(endpoint)
            .header("Authorization", authorization)
            .header("Accept", "application/json")
            .header("Referer", "${endpoint.scheme}://${endpoint.host}/web/person/home")
            .cacheControl(CacheControl.Builder().noCache().noStore().build()).build()
        return websiteCall {
            client().newCall(request).await().use { response ->
                val network = response.networkResponse ?: return@use null
                if (response.code != 200 || network.code != 200 || response.priorResponse != null ||
                    response.cacheResponse != null || network.request.url != endpoint ||
                    network.request.method != "GET" ||
                    network.request.headers.values("Authorization") != listOf(authorization)
                ) {
                    return@use null
                }
                val bytes = response.peekBody(MAX_IDENTITY_BYTES + 1L).bytes()
                if (bytes.size > MAX_IDENTITY_BYTES) return@use null
                val payload =
                    Json.parseToJsonElement(bytes.decodeToString(throwOnInvalidSequence = true)) as? JsonObject
                        ?: return@use null
                if ((payload["code"] as? JsonPrimitive)?.content != "200") return@use null
                val results = payload["results"] as? JsonObject ?: return@use null
                val identity = (results["user_id"] as? JsonPrimitive)?.content
                    ?.takeIf {
                        it.length in 1..128 && it.all { ch -> ch.isLetterOrDigit() || ch in "_-" } &&
                            it != "null"
                    }
                    ?: return@use null
                val digest = MessageDigest.getInstance("SHA-256").digest(identity.encodeToByteArray())
                    .joinToString("") { "%02x".format(it) }
                SourceSessionAccountIdentity.Known(digest)
            }
        }
    }

    suspend fun logout(
        contract: SourceSessionLogoutContract,
        cookie: SessionCookie,
        nowMillis: Long,
    ): Boolean {
        if (contract.cookieContract !== CopyMangaWebsiteSession.cookieContract ||
            contract.encodedPath != CopyMangaWebsiteSession.LOGOUT_PATH ||
            !contract.cookieContract.accepts(cookie, nowMillis)
        ) {
            return false
        }
        val request = SourceSessionLogoutHttp.request(contract).newBuilder()
            .header("Authorization", "Token ${cookie.value}")
            .header("Referer", "https://www.copy4000.com/")
            .header("Content-Type", "application/json")
            .build()
        return websiteCall {
            client().newCall(request).await().use { response ->
                SourceSessionLogoutHttp.verifies(contract, listOf(cookie), response, nowMillis)
            }
        } == true
    }

    private fun client() = clientProvider().newBuilder().apply {
        // Keep the host TLS, DNS and proxy profile without plugin headers, logging or native jar writes.
        interceptors().clear()
        networkInterceptors().clear()
        eventListener(EventListener.NONE)
        cookieJar(CookieJar.NO_COOKIES)
        cache(null)
        authenticator(okhttp3.Authenticator.NONE)
        followRedirects(false)
        followSslRedirects(false)
        callTimeout(10, TimeUnit.SECONDS)
    }.build()

    private suspend fun <T> websiteCall(action: suspend () -> T): T? = withContext(Dispatchers.IO) {
        try {
            action()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        private const val MAX_IDENTITY_BYTES = 64 * 1024

        /** The website origin is obtained through the pinned provider's normal work link method. */
        fun websiteOrigin(source: HttpSource, trust: SourceSessionSourceTrust): String? {
            if (!trust.trusted || !CopyMangaWebsiteSession.cookieContract.owns(
                    trust.identity,
                    CopyMangaWebsiteSession.ORIGIN,
                    trust.versionCode,
                )
            ) {
                return null
            }
            val url = runCatching {
                val probe = SManga.create().apply { this.url = "/comic/mihon-website-account" }
                source.getMangaUrl(probe).toHttpUrlOrNull()
            }.getOrNull() ?: return null
            if (url.username.isNotEmpty() || url.password.isNotEmpty()) return null
            val origin = SourceSessionScope.canonicalOrigin(
                url.newBuilder().encodedPath("/").query(null).fragment(null).build().toString(),
            )
            return origin?.takeIf { it == CopyMangaWebsiteSession.ORIGIN }
        }
    }
}
