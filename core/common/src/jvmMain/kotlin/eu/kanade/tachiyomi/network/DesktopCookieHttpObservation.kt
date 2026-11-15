package eu.kanade.tachiyomi.network

import okhttp3.Call
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response
import java.io.IOException

/** Raw attributes are evidence for a particular Bridge write, never a second Cookie value write. */
class DesktopCookieHttpObservation(private val owner: DesktopCookieJar) {
    private class Frame(val index: Int, val url: HttpUrl, val code: Int, val headers: List<String>) {
        var receipt: CookieObservationReceipt? = null
        var attributes: Map<CookieKey, CookieAttributes> = emptyMap()
    }

    private class Scope(val observer: DesktopCookieHttpObservation, val trusted: Boolean) {
        var index = -1
        var pending: Frame? = null
        val frames = mutableListOf<Frame>()
        var bytes = 0
        var overflow = false
    }

    val cookieJar: CookieJar = object : CookieJar {
        override fun loadForRequest(url: HttpUrl): List<Cookie> {
            current.get()?.let { scope ->
                // Even an unmanaged nested client sharing this wrapper must consume no outer evidence.
                scope.pending = null
                if (scope.observer === this@DesktopCookieHttpObservation) scope.index++
            }
            return owner.loadForRequest(url)
        }

        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            val scope = current.get()
            val frame = scope?.pending
            scope?.pending = null
            val parsed = frame?.headers?.mapNotNull { raw -> Cookie.parse(url, raw)?.let { raw to it } }
            if (scope?.observer !== this@DesktopCookieHttpObservation || !scope.trusted || scope.overflow ||
                frame == null || frame.url != url || parsed == null || parsed.size != cookies.size ||
                !parsed.zip(cookies).all { (rawCookie, cookie) -> matches(rawCookie.first, rawCookie.second, cookie) }
            ) {
                owner.saveFromResponse(url, cookies)
                return
            }
            frame.receipt = owner.saveForObservation(url, cookies)
            frame.attributes = cookies.zip(parsed).associate { (cookie, rawCookie) ->
                CookieKey(cookie.name, cookie.domain, cookie.path) to CookieAttributes(
                    sameSite(rawCookie.first),
                    CookiePartitionKnowledge.UNPARTITIONED,
                )
            }
            scope.frames += frame
        }
    }

    val bindingInterceptor = Interceptor { chain ->
        val scope = chain.call().tag(Scope::class.java) { Scope(this, trusted(chain.call())) }
        val previous = current.get()
        current.set(scope)
        try {
            val response = chain.proceed(chain.request())
            try {
                val responses = generateSequence(response) { it.priorResponse }.toList().asReversed()
                if (!scope.overflow) {
                    scope.frames.forEach { frame ->
                        val returned = responses.getOrNull(frame.index)
                        if (returned != null && returned.request.url == frame.url && returned.code == frame.code &&
                            returned.headers.values("Set-Cookie") == frame.headers
                        ) {
                            frame.receipt?.let { owner.confirmObserved(it, frame.attributes) }
                        }
                    }
                }
                response
            } catch (failure: Throwable) {
                response.close()
                throw failure
            }
        } finally {
            scope.pending = null
            scope.frames.clear()
            current.set(previous)
        }
    }

    val networkInterceptor = Interceptor { chain ->
        chain.proceed(chain.request()).also { observe(chain.call(), it) }
    }

    /** CacheInterceptor emits the merged 304 or stored response before Bridge consumes its headers. */
    fun cacheHit(call: Call, response: Response) = observe(call, response)

    private fun observe(call: Call, response: Response) {
        val scope = call.tag(Scope::class.java) ?: return
        if (current.get() !== scope || !scope.trusted) return
        val headers = response.headers.values("Set-Cookie")
        if (headers.any(::partitioned)) {
            response.close()
            throw IOException("Cookie attributes require an adapter")
        }
        if (scope.overflow) return
        scope.bytes += headers.sumOf { it.toByteArray(Charsets.UTF_8).size }
        if (scope.index >= 32 || scope.bytes > 65_536) {
            scope.overflow = true
            scope.pending = null
            return
        }
        scope.pending = Frame(scope.index, response.request.url, response.code, headers)
    }

    // OkHttp 5.3.2 has no public Call.client. Its public RealCall getter is an explicitly
    // bounded compatibility adapter: changed implementations/layouts lose knowledge, not Cookies.
    private fun trusted(call: Call): Boolean = runCatching {
        if (call.javaClass.name != "okhttp3.internal.connection.RealCall") return false
        val client = call.javaClass.getMethod("getClient").invoke(call) as? OkHttpClient ?: return false
        client.cookieJar === cookieJar && client.networkInterceptors.firstOrNull() === networkInterceptor &&
            client.interceptors.contains(bindingInterceptor)
    }.getOrDefault(false)

    companion object {
        private val current = ThreadLocal<Scope?>()

        /** CookieManager ABI may receive Cookie.toString(), which cannot prove raw partition absence. */
        fun hasActiveHttpScope(): Boolean = current.get() != null

        private fun partitioned(raw: String): Boolean = raw.split(';').drop(1).any {
            it.substringBefore('=').trim().equals("Partitioned", true)
        }

        private fun matches(raw: String, parsed: Cookie, saved: Cookie): Boolean {
            // Max-Age is relative to each parser's clock; it is not a stable Cookie identity field.
            // The saved expiry is never changed here. Final raw headers still require exact equality.
            val relativeExpiry = raw.split(';').drop(1).any {
                it.substringBefore('=').trim().equals("Max-Age", true)
            }
            return parsed.name == saved.name && parsed.value == saved.value && parsed.domain == saved.domain &&
                parsed.path == saved.path && parsed.hostOnly == saved.hostOnly && parsed.secure == saved.secure &&
                parsed.httpOnly == saved.httpOnly && parsed.persistent == saved.persistent &&
                parsed.sameSite == saved.sameSite && (relativeExpiry || parsed.expiresAt == saved.expiresAt)
        }

        private fun sameSite(raw: String): SessionCookieSameSite {
            val value = raw.split(';').drop(1).lastOrNull {
                it.substringBefore('=').trim().equals("SameSite", true)
            }?.substringAfter('=', "")?.trim()
            return when {
                value == null -> SessionCookieSameSite.UNSPECIFIED
                value.equals("Strict", true) -> SessionCookieSameSite.STRICT
                value.equals("Lax", true) -> SessionCookieSameSite.LAX
                value.equals("None", true) -> SessionCookieSameSite.NONE
                else -> SessionCookieSameSite.UNKNOWN
            }
        }
    }
}
