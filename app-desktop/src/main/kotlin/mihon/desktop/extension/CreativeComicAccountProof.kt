package mihon.desktop.extension

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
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
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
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
internal class CreativeComicAccountProof(private val clock: () -> Long = System::currentTimeMillis) {
    sealed interface Result {
        class Verified(val accountId: String, val expiresAtMillis: Long) : Result {
            override fun toString(): String = "CreativeComicAccountProof.Verified(<redacted>)"
        }

        data object Rejected : Result
    }

    suspend fun verify(client: OkHttpClient, token: String, userAgent: String? = null): Result {
        val expiry = expiresAt(token) ?: return Result.Rejected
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
            .url("https://api.creative-comic.tw/member")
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
        val bytes = body.byteStream().readNBytes(MAX_RESPONSE_BYTES + 1)
        if (bytes.size > MAX_RESPONSE_BYTES) return Result.Rejected
        val root = parseObject(decodeUtf8(bytes)) ?: return Result.Rejected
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

    private fun expiresAt(token: String): Long? {
        return try {
            if (token.length !in 1..8192) return null
            val segments = token.split('.')
            if (segments.size != 3 || segments.any { !base64Url.matches(it) }) return null
            val payloadBytes = Base64.getUrlDecoder().decode(segments[1])
            if (Base64.getUrlEncoder().withoutPadding().encodeToString(payloadBytes) != segments[1]) return null
            val payload = parseObject(decodeUtf8(payloadBytes)) ?: return null
            val exp = payload["exp"] as? JsonPrimitive ?: return null
            if (exp.isString || !positiveInteger.matches(exp.content)) return null
            val seconds = exp.content.toLongOrNull() ?: return null
            if (seconds > Long.MAX_VALUE / 1000) return null
            seconds * 1000
        } catch (_: Exception) {
            null
        }
    }

    private fun current(expiry: Long): Boolean = clock().let { it >= 0 && it < expiry }

    private fun validHeader(value: String): Boolean = value.length in 1..2048 && value.all { it in ' '..'~' }

    private fun decodeUtf8(bytes: ByteArray): String = Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
        .decode(ByteBuffer.wrap(bytes)).toString()

    /** Bound nesting before invoking the shared JSON decoder, including untrusted JWT payloads. */
    private fun parseObject(raw: String): JsonObject? {
        var depth = 0
        var quoted = false
        var escaped = false
        raw.forEach { char ->
            if (quoted) {
                if (escaped) {
                    escaped = false
                } else {
                    when (char) {
                        '\\' -> escaped = true
                        '"' -> quoted = false
                    }
                }
            } else {
                when (char) {
                    '"' -> quoted = true
                    '{', '[' -> if (++depth > 16) return null
                    '}', ']' -> if (--depth < 0) return null
                }
            }
        }
        if (quoted || depth != 0) return null
        return Json.parseToJsonElement(raw) as? JsonObject
    }

    private companion object {
        const val MAX_CALL_MILLIS = 10_000
        const val MAX_RESPONSE_BYTES = 16_384
        const val MAX_ID_CHARS = 128
        val positiveInteger = Regex("[1-9][0-9]*")
        val base64Url = Regex("[A-Za-z0-9_-]+")
    }
}
