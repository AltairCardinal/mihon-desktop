package eu.kanade.tachiyomi.network

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow

data class LocalCookieChange(val revision: Long, val authorizationVersion: String)

/** Per-scope revisions of local writes. Neither the feed nor its subscribers hold cookie values. */
class LocalCookieChanges {
    class Authorization internal constructor(internal val byObserver: Map<Any, String>)

    private class Observer(val keysByScope: Map<String, Set<CookieKey>>, val authorizationVersion: () -> String) {
        val identity = Any()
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
        emitAll(observe(keysByScope, authorizationVersion))
    }

    /** Non-Cookie adapters use the same authorization-aware feed, with no invented Cookie keys. */
    fun revisionsForScopes(
        scopes: Set<String>,
        authorizationVersion: () -> String,
    ): Flow<Map<String, LocalCookieChange>> =
        flow {
            if (scopes.size !in 1..32 ||
                scopes.any { it.isBlank() || it.length > 2048 || it.any(Char::isISOControl) }
            ) {
                return@flow
            }
            emitAll(observe(scopes.associateWith { emptySet() }, authorizationVersion))
        }

    fun captureScopeAuthorization(): Authorization = authorization()

    fun recordScopes(scopes: Set<String>, authorization: Authorization) = record(
        scopes = scopes,
        authorization = authorization,
    )

    /** Carries a captured grant across the exact catalog transition committed by a local source replacement. */
    fun recordScopesAfterCatalogReplacement(
        scopes: Set<String>,
        authorization: Authorization,
        previousCatalogVersion: String,
        currentCatalogVersion: String,
    ) {
        if (listOf(previousCatalogVersion, currentCatalogVersion).any { it.isEmpty() || ':' in it }) return
        record(
            scopes = scopes,
            authorization = authorization,
            replacement = CatalogReplacement(":$previousCatalogVersion", ":$currentCatalogVersion"),
        )
    }

    private class CatalogReplacement(private val before: String, private val after: String) {
        fun accepts(initial: String, current: String): Boolean =
            initial.endsWith(before) && current == initial.removeSuffix(before) + after
    }

    private fun observe(
        keysByScope: Map<String, Set<CookieKey>>,
        authorizationVersion: () -> String,
    ): Flow<Map<String, LocalCookieChange>> = flow {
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

    internal fun watches(key: CookieKey): Boolean = synchronized(lock) {
        observers.any { observer -> observer.keysByScope.values.any { key in it } }
    }

    internal fun authorization(): Authorization = synchronized(lock) {
        Authorization(observers.associate { it.identity to it.authorizationVersion() })
    }

    internal fun record(
        keys: Set<CookieKey> = emptySet(),
        browserHosts: Set<String> = emptySet(),
        authorization: Authorization = authorization(),
        scopes: Set<String> = emptySet(),
    ) = record(keys, browserHosts, authorization, scopes, replacement = null)

    private fun record(
        keys: Set<CookieKey> = emptySet(),
        browserHosts: Set<String> = emptySet(),
        authorization: Authorization,
        scopes: Set<String>,
        replacement: CatalogReplacement?,
    ) {
        if (keys.isEmpty() && browserHosts.isEmpty() && scopes.isEmpty()) return
        synchronized(lock) {
            if (observers.isEmpty() || version == Long.MAX_VALUE) return
            val revision = ++version
            observers.forEach { observer ->
                val initial = authorization.byObserver[observer.identity] ?: return@forEach
                val current = observer.authorizationVersion()
                val authorized = if (replacement == null) initial == current else replacement.accepts(initial, current)
                if (!authorized) return@forEach
                val affected = observer.keysByScope.filter { (scope, scopeKeys) ->
                    scope in scopes || scopeKeys.any { it in keys || it.canonicalDomain in browserHosts }
                }.keys
                if (affected.isNotEmpty()) {
                    val change = LocalCookieChange(revision, current)
                    observer.revisions.value = observer.revisions.value + affected.associateWith { change }
                }
            }
        }
    }
}
