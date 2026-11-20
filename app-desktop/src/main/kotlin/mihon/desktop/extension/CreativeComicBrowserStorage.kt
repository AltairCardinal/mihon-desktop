package mihon.desktop.extension

import eu.kanade.tachiyomi.source.Source
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import okio.ForwardingSource
import okio.buffer
import java.io.IOException
import java.util.concurrent.atomic.AtomicReference

/** Fixed app entry point for the authenticated CCC bytecode. */
internal object CreativeComicBrowserStorage {
    const val RECORD_KEY = "source-session.creativecomic.access-token"
    const val PACKAGE = "eu.kanade.tachiyomi.extension.zh.creativecomic"
    const val SIGNER = "9add655a78e96c4ec7a53ef89dccb557cb5d767489fac5e785d671a5a75d4da2"
    const val SOURCE_ID = 8_346_821_279_138_091_413L
    const val PROVIDER_CLASS = "keiyoushi.source.Generated"
    private const val ORIGIN = "https://www.creative-comic.tw/"
    private const val TOKEN_KEY = "accessToken"
    val BROWSER_ORIGIN = ORIGIN.toHttpUrl()

    private val callers = StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE)
    private val bridgePermit = Any()

    internal fun permitsAccess(candidate: Any): Boolean = candidate === bridgePermit

    /** The pinned SDK reorders Cloudflare and adds these request/response adapters. */
    internal fun matchesManagedInterceptors(source: Source, actual: OkHttpClient, managed: OkHttpClient): Boolean {
        val loader = source.javaClass.classLoader as? ExtensionClassLoader ?: return false
        if (!loader.hasCreativeComicCompatibility) return false
        val registration = loader.creativeComicRegistration(bridgePermit)
        if (actual.interceptors.firstOrNull() !== registration.requestInterceptor()) return false
        val base = managed.interceptors
        val cloudflare = base.firstOrNull { it.javaClass.simpleName == "CloudflareInterceptor" }
        val inherited = base.filterNot { it === cloudflare } + listOfNotNull(cloudflare)
        if (actual.interceptors.filter { it in base } != inherited) return false
        val extras = actual.interceptors.drop(1).filterNot { it in base }
        val networkExtras = actual.networkInterceptors.drop(managed.networkInterceptors.size)
        return extras.map { it.javaClass.name } == listOf(
            "eu.kanade.tachiyomi.a.a.a.n",
            "keiyoushi.a.j",
            "okhttp3.CompressionInterceptor",
        ) && extras.take(2).all { it.javaClass.classLoader === loader } &&
            actual.networkInterceptors.take(managed.networkInterceptors.size) == managed.networkInterceptors &&
            networkExtras.map { it.javaClass.name } == listOf("keiyoushi.a.p", "keiyoushi.a.k") &&
            networkExtras.all { it.javaClass.classLoader === loader }
    }

    @JvmStatic
    suspend fun read(origin: String, key: String, instance: Any): String? {
        check(origin == ORIGIN && key == TOKEN_KEY) { "CCC storage key unavailable" }
        return registration(instance, callers.callerClass).read()
    }

    /** The original source owns the interceptor even when a caller cached its HTTP client. */
    @JvmStatic
    fun requireRequestAccess(instance: Any) {
        if (!registration(instance, callers.callerClass).isOpen()) {
            throw IOException("CCC source registration is closed")
        }
    }

    /** Called only by the fixed source's authenticated Builder override before the original client is built. */
    @JvmStatic
    fun installRequestGate(builder: OkHttpClient.Builder, instance: Any) {
        val owner = registration(instance, callers.callerClass)
        builder.interceptors().add(0, owner.requestInterceptor())
    }

    private fun registration(instance: Any, caller: Class<*>): Registration {
        val source = instance as? Source ?: error("CCC source identity unavailable")
        val loader = source.javaClass.classLoader as? ExtensionClassLoader ?: error("CCC source identity unavailable")
        check(
            source.javaClass.name == PROVIDER_CLASS &&
                caller.name == CreativeComicJvmCompatibility.CLASS_NAME && caller.classLoader === loader &&
                source.id == SOURCE_ID,
        ) { "CCC source identity unavailable" }
        return loader.creativeComicRegistration(bridgePermit)
    }

    /** One snapshot for both the original HTTP and page-key algorithms until this loader is retired. */
    class Registration(val requestGate: CreativeComicRequestGate, private val load: suspend () -> String?) {
        private sealed interface State {
            data object Unread : State
            data object Closed : State
            class Ready(val token: String?) : State
        }

        private val mutex = Mutex()
        private val state = AtomicReference<State>(State.Unread)

        fun isOpen(): Boolean = state.get() !== State.Closed

        fun requestInterceptor(): Interceptor = managedInterceptor

        private val managedInterceptor = Interceptor { chain ->
            val lease = requestGate.enter(::isOpen)
            var received: Response? = null
            try {
                val response = chain.proceed(chain.request())
                received = response
                val body = response.body
                if (body.contentLength() == 0L) {
                    lease.close()
                    response
                } else {
                    val source = object : ForwardingSource(body.source()) {
                        override fun read(sink: Buffer, byteCount: Long): Long = try {
                            super.read(sink, byteCount).also { if (it == -1L) lease.close() }
                        } catch (failure: Throwable) {
                            try {
                                close()
                            } catch (closeFailure: Throwable) {
                                failure.addSuppressed(closeFailure)
                            }
                            throw failure
                        }

                        override fun close() {
                            try {
                                super.close()
                            } finally {
                                lease.close()
                            }
                        }
                    }.buffer()
                    response.newBuilder().body(
                        object : ResponseBody() {
                            override fun contentType() = body.contentType()
                            override fun contentLength() = body.contentLength()
                            override fun source() = source
                        },
                    ).build()
                }
            } catch (failure: Throwable) {
                try {
                    received?.close()
                } catch (closeFailure: Throwable) {
                    failure.addSuppressed(closeFailure)
                } finally {
                    lease.close()
                }
                throw failure
            }
        }

        suspend fun read(): String? = mutex.withLock {
            when (val current = state.get()) {
                is State.Ready -> current.token
                State.Closed -> error("CCC source registration is closed")
                State.Unread -> {
                    val token = load()
                    if (token != null) {
                        check(
                            token.length in 1..8192 && token.none(Char::isISOControl) &&
                                token.encodeToByteArray().size <= 8192,
                        ) { "CCC stored token is unavailable" }
                    }
                    check(state.compareAndSet(State.Unread, State.Ready(token))) { "CCC source registration is closed" }
                    token
                }
            }
        }

        fun close() {
            state.set(State.Closed)
        }
    }
}
