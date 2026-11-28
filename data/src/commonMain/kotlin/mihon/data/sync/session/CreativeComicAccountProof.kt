package mihon.data.sync.session

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.Authenticator
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.CookieJar
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import tachiyomi.core.common.util.serialization.parseUniqueJsonObject
import java.io.IOException
import java.util.Base64
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/**
 * The caller owns a validated browser-equivalent route and must recheck that route before claiming the proof.
 * Only its transport configuration is retained: credential, challenge, policy-refresh and observer interceptors
 * are deliberately excluded. A dynamic proxy selector or DNS implementation is not frozen by this class.
 * JWT expiry is an input bound, never an identity proof; identity comes only from the fixed HTTPS endpoint.
 */
class CreativeComicAccountProof(private val clock: () -> Long = System::currentTimeMillis) {
    sealed interface Result {
        class Verified(val accountId: String, val expiresAtMillis: Long) : Result {
            override fun toString(): String = "CreativeComicAccountProof.Verified(<redacted>)"
        }

        data object Rejected : Result
    }

    suspend fun verify(client: OkHttpClient, token: String, userAgent: String? = null): Result {
        val expiry = payload(token)?.let(::expiry) ?: return Result.Rejected
        if (!current(expiry) || (userAgent != null && !validHeader(userAgent))) return Result.Rejected
        val pool = ConnectionPool()
        val sent = AtomicBoolean()
        val isolated = client.newBuilder()
            .apply {
                interceptors().clear()
                networkInterceptors().clear()
            }
            .cookieJar(CookieJar.NO_COOKIES)
            .authenticator(Authenticator.NONE)
            .proxyAuthenticator(Authenticator.NONE)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            // OkHttp may follow a 503 Retry-After: 0 even with transport retries disabled.
            .addNetworkInterceptor { chain ->
                if (!sent.compareAndSet(false, true)) throw IOException("CCC proof request cannot be replayed")
                chain.proceed(chain.request())
            }
            .cache(null)
            .eventListener(EventListener.NONE)
            .connectionPool(pool)
            .callTimeout(
                (client.callTimeoutMillis.takeIf { it in 1..MAX_CALL_MILLIS } ?: MAX_CALL_MILLIS).toLong(),
                TimeUnit.MILLISECONDS,
            )
            .build()
        val request = Request.Builder()
            .url(ENDPOINT)
            .header("Authorization", "Bearer $token")
            .header("device", "web_desktop")
            .header("Accept", "application/json")
            .apply { if (userAgent != null) header("User-Agent", userAgent) }
            .build()
        val call = isolated.newCall(request)
        return try {
            suspendCancellableCoroutine { continuation ->
                continuation.invokeOnCancellation { call.cancel() }
                call.enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        if (continuation.isActive) continuation.resume(Result.Rejected)
                    }

                    override fun onResponse(call: Call, response: Response) {
                        val result = try {
                            response.use { readProof(it, expiry) }
                        } catch (_: Exception) {
                            Result.Rejected
                        }
                        if (continuation.isActive) continuation.resume(result)
                    }
                })
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            Result.Rejected
        } finally {
            call.cancel()
            pool.evictAll()
        }
    }

    private fun readProof(response: Response, expiry: Long): Result {
        if (response.code != 200) return Result.Rejected
        val body = response.body
        if (body.contentLength() > MAX_RESPONSE_BYTES) return Result.Rejected
        val source = body.source()
        if (source.request(MAX_RESPONSE_BYTES + 1L)) return Result.Rejected
        val root = parseUniqueJsonObject(source.readByteArray(), MAX_RESPONSE_BYTES, MAX_JSON_DEPTH)
        val data = root["data"] as? JsonObject ?: return Result.Rejected
        val id = data["id"] as? JsonPrimitive ?: return Result.Rejected
        val identity = id.content
        if (id.isString) {
            if (identity.isEmpty() || identity.length > MAX_ID_CHARS || identity.trim() != identity ||
                identity.any { it.isISOControl() }
            ) {
                return Result.Rejected
            }
        } else if (!positiveInteger.matches(identity) || identity.toLongOrNull() == null) {
            return Result.Rejected
        }
        return if (current(expiry)) Result.Verified(identity, expiry) else Result.Rejected
    }

    private fun current(expiry: Long): Boolean = clock().let { it >= 0 && it < expiry }

    private fun validHeader(value: String): Boolean = value.length in 1..2048 && value.all { it in ' '..'~' }

    companion object {
        const val ENDPOINT = "https://api.creative-comic.tw/member"

        internal fun payload(token: String): JsonObject? {
            if (token.length !in 1..MAX_TOKEN_CHARS) return null
            val segments = token.split('.')
            if (segments.size != 3 || segments.any { !base64Url.matches(it) }) return null
            return try {
                val bytes = Base64.getUrlDecoder().decode(segments[1])
                if (Base64.getUrlEncoder().withoutPadding().encodeToString(bytes) != segments[1]) return null
                parseUniqueJsonObject(bytes, MAX_TOKEN_CHARS, MAX_JSON_DEPTH)
            } catch (_: Exception) {
                null
            }
        }

        internal fun expiry(payload: JsonObject): Long? {
            val exp = payload["exp"] as? JsonPrimitive ?: return null
            if (exp.isString || !positiveInteger.matches(exp.content)) return null
            return exp.content.toLongOrNull()?.takeIf { it <= Long.MAX_VALUE / 1000 }?.times(1000)
        }

        private const val MAX_CALL_MILLIS = 10_000
        private const val MAX_RESPONSE_BYTES = 16_384
        private const val MAX_ID_CHARS = 128
        private const val MAX_TOKEN_CHARS = 8192
        private const val MAX_JSON_DEPTH = 16
        private val positiveInteger = Regex("[1-9][0-9]*")
        private val base64Url = Regex("[A-Za-z0-9_-]+")
    }
}
