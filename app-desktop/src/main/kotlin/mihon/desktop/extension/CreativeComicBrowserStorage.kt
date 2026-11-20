package mihon.desktop.extension

import eu.kanade.tachiyomi.source.Source
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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

    private val callers = StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE)
    private val bridgePermit = Any()

    internal fun permitsAccess(candidate: Any): Boolean = candidate === bridgePermit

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
    class Registration(private val load: suspend () -> String?) {
        private sealed interface State {
            data object Unread : State
            data object Closed : State
            class Ready(val token: String?) : State
        }

        private val mutex = Mutex()
        private val state = AtomicReference<State>(State.Unread)

        fun isOpen(): Boolean = state.get() !== State.Closed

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
