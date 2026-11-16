package eu.kanade.tachiyomi.network

import okhttp3.Call
import okhttp3.CookieJar
import okhttp3.EventListener
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response
import java.io.IOException

/** Checks raw attributes before Bridge's single existing system Cookie write; stores no values. */
internal class AndroidCookieHttpGuard(private val owner: CookieJar) {
    val networkInterceptor = Interceptor { chain ->
        chain.proceed(chain.request()).also { response ->
            if (managed(chain.call())) check(response)
        }
    }

    val eventListenerFactory = EventListener.Factory {
        object : EventListener() {
            // CacheInterceptor emits both stored hits and merged 304 headers before Bridge saves.
            override fun cacheHit(call: Call, response: Response) {
                if (managed(call)) check(response)
            }
        }
    }

    private fun check(response: Response) {
        if (response.headers.values("Set-Cookie").any(CookieHttpAttributes::hasPartitioned)) {
            response.close()
            throw IOException("Cookie attributes require an adapter")
        }
    }

    /**
     * OkHttp 5.3.2 exposes no public Call.client. This bounded adapter follows its public RealCall
     * getter. A changed client/layout, private Jar, reordered guard or replaced listener leaves
     * this managed guarantee; it never grants raw knowledge to a foreign Cookie owner.
     */
    private fun managed(call: Call): Boolean = runCatching {
        if (call.javaClass.name != "okhttp3.internal.connection.RealCall") return false
        val client = call.javaClass.getMethod("getClient").invoke(call) as? OkHttpClient ?: return false
        client.cookieJar === owner && client.networkInterceptors.firstOrNull() === networkInterceptor &&
            client.eventListenerFactory === eventListenerFactory
    }.getOrDefault(false)
}
