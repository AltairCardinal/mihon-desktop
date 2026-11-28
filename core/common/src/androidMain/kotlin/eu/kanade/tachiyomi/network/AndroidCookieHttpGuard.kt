package eu.kanade.tachiyomi.network

import okhttp3.Call
import okhttp3.CookieJar
import okhttp3.EventListener
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.TrailersSource
import okio.Buffer
import okio.ForwardingSource
import okio.buffer
import java.io.IOException

/** Checks raw attributes before Bridge's single existing system Cookie write; stores no values. */
internal class AndroidCookieHttpGuard(private val owner: CookieJar) {
    @Volatile private var pinnedClients = emptySet<OkHttpClient>()

    fun pinClients(vararg clients: OkHttpClient) {
        pinnedClients = clients.toSet()
    }

    val bindingInterceptor = Interceptor { chain ->
        if (managed(chain.call())) {
            val routes = AndroidCookieSessions.callRoutes(chain.call())
            val response = AndroidCookieSessions.bind(chain.call()) { chain.proceed(chain.request()) }
            if (routes == null) response else pinResponse(response, routes)
        } else {
            chain.proceed(chain.request())
        }
    }
    val networkInterceptor = Interceptor { chain ->
        chain.proceed(chain.request()).also { response ->
            if (managed(chain.call())) {
                AndroidCookieSessions.prove(chain.call())
                check(response)
            }
        }
    }

    val eventListenerFactory = EventListener.Factory {
        object : EventListener() {
            override fun callStart(call: Call) {
                val client = clientOf(call)
                if (client != null && managed(client)) AndroidCookieSessions.callStart(call, client in pinnedClients)
            }
            override fun callEnd(call: Call) {
                AndroidCookieSessions.callFinished(call)
            }
            override fun callFailed(call: Call, ioe: IOException) {
                AndroidCookieSessions.callFinished(call)
            }

            // CacheInterceptor emits both stored hits and merged 304 headers before Bridge saves.
            override fun cacheHit(call: Call, response: Response) {
                if (managed(call)) {
                    AndroidCookieSessions.prove(call)
                    check(response)
                }
            }
        }
    }

    private fun pinResponse(response: Response, routes: AndroidCookieSessions.CallRoutes): Response {
        val original = response.body
        val body = object : ResponseBody() {
            private val stream = object : ForwardingSource(original.source()) {
                override fun read(sink: Buffer, byteCount: Long) =
                    AndroidCookieSessions.bindBody(routes) { super.read(sink, byteCount) }

                override fun close() = AndroidCookieSessions.bindBody(routes) { super.close() }
            }.buffer()

            override fun contentType() = original.contentType()
            override fun contentLength() = original.contentLength()
            override fun source() = stream
        }
        return response.newBuilder().body(body).trailers(object : TrailersSource {
            override fun get() = AndroidCookieSessions.bindBody(routes) { response.trailers() }
            override fun peek() = AndroidCookieSessions.bindBody(routes) { response.peekTrailers() }
        }).build()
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
    private fun managed(call: Call): Boolean = clientOf(call)?.let(::managed) == true

    private fun managed(client: OkHttpClient): Boolean =
        client.cookieJar === owner && client.networkInterceptors.firstOrNull() === networkInterceptor &&
            client.eventListenerFactory === eventListenerFactory && client.interceptors.contains(bindingInterceptor)

    private fun clientOf(call: Call): OkHttpClient? = runCatching {
        if (call.javaClass.name != "okhttp3.internal.connection.RealCall") return null
        call.javaClass.getMethod("getClient").invoke(call) as? OkHttpClient
    }.getOrNull()
}
