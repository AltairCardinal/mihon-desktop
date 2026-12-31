package mihon.desktop.network

import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.Request
import java.lang.ref.WeakReference
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Shared only by the source loads started by one global search. */
internal class SearchVerificationPrompts : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<SearchVerificationPrompts>

    private val prompted = mutableSetOf<Pair<String?, HttpUrl>>()

    @Synchronized
    fun claim(extension: String?, site: HttpUrl): Boolean = prompted.add(extension to site)
}

/** An extension may create a Call here and subscribe to its Rx clone on another thread. */
internal class SourceQueryVerification private constructor(
    val source: HttpSource,
    val prompts: SearchVerificationPrompts?,
) {
    private val requests = mutableListOf<WeakReference<Request>>()

    companion object {
        private val current = ThreadLocal<SourceQueryVerification>()
        private val active = mutableSetOf<SourceQueryVerification>()

        suspend fun <T> during(source: Source, block: suspend () -> T): T {
            if (source !is HttpSource) return block()
            val query = SourceQueryVerification(source, currentCoroutineContext()[SearchVerificationPrompts])
            synchronized(active) { active.add(query) }
            return try {
                withContext(current.asContextElement(query)) { block() }
            } finally {
                synchronized(active) { active.remove(query) }
            }
        }

        fun track(request: Request) {
            val query = current.get() ?: return
            synchronized(active) { query.requests.add(WeakReference(request)) }
        }

        // A clone shares the original Request. Never infer ownership from a URL or choose between two live owners.
        fun owner(request: Request): SourceQueryVerification? = synchronized(active) {
            active.singleOrNull { query -> query.requests.any { it.get() === request } }
        }
    }
}
