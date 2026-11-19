package eu.kanade.tachiyomi.network

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow

data class LocalCookieChange(val revision: Long, val authorizationVersion: String)

/** Per-scope revisions of local writes. Neither the feed nor its subscribers hold cookie values. */
class LocalCookieChanges {
    private class Observer(val keysByScope: Map<String, Set<CookieKey>>, val authorizationVersion: () -> String) {
        val revisions = MutableStateFlow<Map<String, LocalCookieChange>>(emptyMap())
    }

    private val lock = Any()
    private val observers = mutableSetOf<Observer>()
    private var version = 0L

    fun revisions(
        keysByScope: Map<String, Set<CookieKey>>,
        authorizationVersion: () -> String,
    ): Flow<Map<String, LocalCookieChange>> = flow {
        if (keysByScope.isEmpty() || keysByScope.size > 32 || keysByScope.values.any { it.size !in 1..16 }) {
            return@flow
        }
        val observer = Observer(keysByScope.mapValues { it.value.toSet() }, authorizationVersion)
        synchronized(lock) {
            if (observers.size >= 8) return@flow
            observers += observer
        }
        try {
            emitAll(observer.revisions)
        } finally {
            synchronized(lock) { observers -= observer }
        }
    }

    fun watches(key: CookieKey): Boolean = synchronized(lock) {
        observers.any { observer -> observer.keysByScope.values.any { key in it } }
    }

    fun record(keys: Set<CookieKey> = emptySet(), browserHosts: Set<String> = emptySet()) {
        if (keys.isEmpty() && browserHosts.isEmpty()) return
        synchronized(lock) {
            if (observers.isEmpty() || version == Long.MAX_VALUE) return
            val revision = ++version
            observers.forEach { observer ->
                val affected = observer.keysByScope.filterValues { scopeKeys ->
                    scopeKeys.any { it in keys || it.canonicalDomain in browserHosts }
                }.keys
                if (affected.isNotEmpty()) {
                    val change = LocalCookieChange(revision, observer.authorizationVersion())
                    observer.revisions.value = observer.revisions.value + affected.associateWith { change }
                }
            }
        }
    }
}
