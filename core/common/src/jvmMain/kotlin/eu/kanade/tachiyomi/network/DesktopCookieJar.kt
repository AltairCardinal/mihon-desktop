package eu.kanade.tachiyomi.network

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * In-memory [CookieJar] for the desktop OkHttp client.
 *
 * When [storageFile] is provided, cookies are persisted to disk as JSON and
 * restored on construction.  Session-only cookies (no explicit expiry) and
 * already-expired cookies are never persisted.
 *
 * Thread-safety: reads and mutations share one lock so a complete login
 * session cannot be observed or persisted partially.
 */
class DesktopCookieJar(
    private val storageFile: File? = null,
    private val persistenceReplace: (source: Path, target: Path) -> Unit = { source, target ->
        Files.move(source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    },
) : CookieJar {

    private val cookieStore = ConcurrentHashMap<String, MutableMap<CookieIdentity, Cookie>>()
    private val mutationLock = Any()
    private val incarnation = UUID.randomUUID().toString()

    private val sameSites = mutableMapOf<CookieIdentity, SessionCookieSameSite>()
    private var revision = 0L
    private var clearSequence = 0L
    private var globalClearGeneration = 0L
    private val domainClearGenerations = mutableMapOf<String, Long>()
    private var lastOrigin = CookieMutationOrigin.LegacySession

    fun snapshot(scope: CookieScope): CookieSnapshot = synchronized(mutationLock) { snapshotLocked(scope) }

    private fun snapshotLocked(scope: CookieScope): CookieSnapshot {
        val immutableScope = scope.copy(
            allowedHosts = scope.allowedHosts.map {
                SourceSessionMerge.canonicalCookieDomain(it)
                    ?: it
            }.toSet(),
        )
        val selected = cookieStore.values.flatMap { it.values }
            .filter { it.expiresAt > System.currentTimeMillis() && it.inScope(immutableScope) }
        val generation = domainClearGenerations.filterKeys { domain ->
            immutableScope.allowedHosts.any { it == domain || it.endsWith(".$domain") || domain.endsWith(".$it") }
        }.values.maxOrNull()?.coerceAtLeast(globalClearGeneration) ?: globalClearGeneration
        return CookieSnapshot(
            immutableScope,
            revision,
            "$incarnation:$generation",
            System.currentTimeMillis(),
            selected.map { it.toSessionCookie() },
            CookieCoverage.FullDomains(immutableScope.allowedHosts + selected.map { it.domain }),
        )
    }

    fun reconcile(
        base: CookieSnapshot,
        web: CookieSnapshot,
        origin: CookieMutationOrigin = CookieMutationOrigin.Browser,
    ): CookieCommitResult = when (
        val result = SourceSessionMerge.reconcile(
            base,
            web,
            snapshot(base.scope),
            System.currentTimeMillis(),
        )
    ) {
        is CookieMergeResult.Merged -> compareAndSet(base.scope, result, origin)
        is CookieMergeResult.Conflict -> CookieCommitResult.Conflict(result.keys)
        is CookieMergeResult.Rejected -> CookieCommitResult.Rejected(result.reason)
    }

    fun compareAndSet(
        scope: CookieScope,
        merged: CookieMergeResult.Merged,
        origin: CookieMutationOrigin = CookieMutationOrigin.Browser,
    ): CookieCommitResult {
        val frozenScope = scope.copy(allowedHosts = scope.allowedHosts.toSet())
        val frozen = merged.copy(cookies = merged.cookies.toList(), delta = CookieDelta(merged.delta.changes.toList()))
        return synchronized(mutationLock) {
            val current = snapshotLocked(frozenScope)
            if (frozen.expectedRevision != revision ||
                frozen.epoch != current.epoch
            ) {
                return@synchronized CookieCommitResult.Stale
            }
            val proposed = current.copy(
                cookies = frozen.cookies,
                coverage = CookieCoverage.FullDomains(
                    current.scope.allowedHosts + current.cookies.map {
                        it.canonicalDomain
                    } +
                        frozen.cookies.map { it.canonicalDomain },
                ),
            )
            SourceSessionMerge.validateImport(current, proposed)?.let {
                return@synchronized CookieCommitResult.Rejected(it)
            }
            try {
                transaction(origin) {
                    cookieStore.values.forEach { cookies -> cookies.values.removeAll { it.inScope(current.scope) } }
                    cookieStore.entries.removeIf { it.value.isEmpty() }
                    retainAttributes()
                    proposed.cookies.forEach { putCookie(it.canonicalDomain, it.toOkHttpCookie(), it.sameSite) }
                }
                CookieCommitResult.Committed(snapshotLocked(frozenScope))
            } catch (_: Exception) {
                CookieCommitResult.PersistenceFailure
            }
        }
    }

    /** Preserves raw attribute knowledge and rejects unsupported partitioned headers before mutation. */
    fun receiveSetCookie(
        url: HttpUrl,
        headers: List<String>,
        origin: CookieMutationOrigin = CookieMutationOrigin.Http,
    ): RawCookieResult {
        if (headers.isEmpty()) return RawCookieResult.Applied(0)
        if (headers.size > CookieLimits().maxCookies ||
            headers.sumOf { it.toByteArray(Charsets.UTF_8).size.toLong() } > CookieLimits().maxTotalBytes
        ) {
            return RawCookieResult.Invalid
        }
        val parsedByKey = linkedMapOf<CookieIdentity, Pair<Cookie, SessionCookieSameSite>>()
        for (header in headers) {
            val attributes = header.split(';').drop(1).map {
                it.substringBefore('=').trim().lowercase() to
                    it.substringAfter('=', "").trim()
            }
            if (attributes.any { it.first == "partitioned" }) return RawCookieResult.NeedsAdapter
            val sameSite = when (attributes.lastOrNull { it.first == "samesite" }?.second?.lowercase()) {
                null -> SessionCookieSameSite.UNSPECIFIED
                "none" -> SessionCookieSameSite.NONE
                "lax" -> SessionCookieSameSite.LAX
                "strict" -> SessionCookieSameSite.STRICT
                else -> return RawCookieResult.NeedsAdapter
            }
            val cookie = Cookie.parse(url, header) ?: return RawCookieResult.Invalid
            parsedByKey[CookieIdentity.from(cookie)] = cookie to sameSite
        }
        val parsed = parsedByKey.values.toList()
        val scope = CookieScope("raw-header", setOf(url.host))
        return synchronized(mutationLock) {
            val current = snapshotLocked(scope)
            val imported = parsed.map { (cookie, sameSite) ->
                cookie.toSessionCookie().copy(
                    sameSite = sameSite,
                    expiresAt = cookie.expiresAt.takeIf {
                        cookie.persistent
                    }?.coerceAtLeast(0),
                )
            }
            val validation = SourceSessionMerge.validate(current.copy(cookies = imported))
            if (validation !=
                null
            ) {
                return@synchronized if (validation ==
                    CookieRejection.NeedsAdapter
                ) {
                    RawCookieResult.NeedsAdapter
                } else {
                    RawCookieResult.Invalid
                }
            }
            try {
                transaction(origin) { parsed.forEach { (cookie, sameSite) -> putCookie(url.host, cookie, sameSite) } }
                RawCookieResult.Applied(parsed.size)
            } catch (_: Exception) {
                RawCookieResult.PersistenceFailure
            }
        }
    }

    private fun Cookie.inScope(scope: CookieScope): Boolean = scope.allowedHosts.any {
        it == domain || (!hostOnly && it.endsWith(".$domain"))
    }

    private fun Cookie.toSessionCookie() = SessionCookie(
        name, value, domain, hostOnly, path, expiresAt.takeIf { persistent }, secure, httpOnly,
        sameSites[CookieIdentity.from(this)] ?: SessionCookieSameSite.UNKNOWN,
    )

    private fun SessionCookie.toOkHttpCookie(): Cookie = Cookie.Builder().name(name).value(value)
        .apply { if (hostOnly) hostOnlyDomain(canonicalDomain) else domain(canonicalDomain) }
        .path(path).apply {
            this@toOkHttpCookie.expiresAt?.let { expiresAt(it) }
            if (secure) secure()
            if (httpOnly) httpOnly()
        }
        .applySessionSameSite(sameSite).build()

    private fun advanceRevision(origin: CookieMutationOrigin) {
        check(revision != Long.MAX_VALUE) { "Cookie revision exhausted" }
        revision++
        lastOrigin = origin
    }

    private fun retainAttributes() {
        sameSites.keys.retainAll(cookieStore.values.flatMap { it.keys }.toSet())
    }

    private fun transaction(origin: CookieMutationOrigin, action: () -> Unit) {
        val previousStore = snapshotCookieStore()
        val previousAttributes = sameSites.toMap()
        val previousRevision = revision
        val previousOrigin = lastOrigin
        val previousFile = snapshotStorageFile()
        try {
            action()
            advanceRevision(origin)
            persistToDiskOrThrow()
        } catch (error: Exception) {
            restoreCookieStore(previousStore)
            sameSites.clear()
            sameSites.putAll(previousAttributes)
            revision = previousRevision
            lastOrigin = previousOrigin
            try {
                restoreStorageFile(previousFile)
            } catch (
                rollbackError: Exception,
            ) {
                error.addSuppressed(rollbackError)
            }
            throw error
        }
    }

    init {
        if (storageFile != null) loadFromDisk()
    }

    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
        synchronized(mutationLock) {
            for (cookie in cookies) {
                putCookie(url.host, cookie)
            }
            if (cookies.isNotEmpty()) advanceRevision(CookieMutationOrigin.Http)
            persistToDisk()
        }
    }

    override fun loadForRequest(url: HttpUrl): List<Cookie> {
        val now = System.currentTimeMillis()
        return synchronized(mutationLock) {
            cookieStore.values
                .asSequence()
                .flatMap { it.values.asSequence() }
                .filter { it.expiresAt > now && it.matches(url) }
                .sortedWith(
                    compareByDescending<Cookie> { it.path.length }
                        .thenBy { it.name }
                        .thenBy { it.domain }
                        .thenBy { it.path },
                )
                .toList()
        }
    }

    fun get(url: HttpUrl): List<Cookie> = loadForRequest(url)

    fun remove(url: HttpUrl, cookieNames: List<String>) {
        synchronized(mutationLock) {
            val domain = url.host
            val domainCookies = cookieStore[domain] ?: return
            for (name in cookieNames) {
                domainCookies.keys.removeAll { it.name == name }
            }
            if (domainCookies.isEmpty()) cookieStore.remove(domain)
            retainAttributes()
            if (cookieNames.isNotEmpty()) advanceRevision(CookieMutationOrigin.Manual)
            persistToDisk()
        }
    }

    fun addManual(url: HttpUrl, name: String, value: String) {
        val cookie = Cookie.Builder()
            .name(name)
            .value(value)
            .domain(url.host)
            .path("/")
            .expiresAt(System.currentTimeMillis() + 365L * 24 * 3600 * 1000) // 1 year
            .build()
        synchronized(mutationLock) {
            putCookie(url.host, cookie)
            advanceRevision(CookieMutationOrigin.Manual)
            persistToDisk()
        }
    }

    fun clear() {
        synchronized(mutationLock) {
            cookieStore.clear()
            sameSites.clear()
            globalClearGeneration = ++clearSequence
            advanceRevision(CookieMutationOrigin.Clear)
            persistToDisk()
        }
    }

    /** Removes all cookies for the supplied hosts and their subdomains. */
    fun clearDomains(domains: Set<String>): Int {
        return synchronized(mutationLock) {
            val normalized = domains.map { it.lowercase().trimStart('.') }.filter { it.isNotBlank() }.toSet()
            val affected = linkedSetOf<String>()
            val clearedCookieDomains = linkedSetOf<String>()
            for ((bucket, cookies) in cookieStore.entries.toList()) {
                val wholeBucket = normalized.any { domain ->
                    bucket.equals(domain, true) ||
                        bucket.endsWith(".$domain", true)
                }
                val removed = cookies.values.filter { cookie ->
                    wholeBucket || normalized.any { domain ->
                        cookie.domain == domain || cookie.domain.endsWith(".$domain") ||
                            (!cookie.hostOnly && domain.endsWith(".${cookie.domain}"))
                    }
                }
                if (removed.isNotEmpty()) {
                    affected += bucket
                    clearedCookieDomains += removed.map { it.domain }
                    removed.forEach { cookies.remove(CookieIdentity.from(it)) }
                    if (cookies.isEmpty()) cookieStore.remove(bucket)
                }
            }
            if (normalized.isNotEmpty()) {
                val generation = ++clearSequence
                (normalized + clearedCookieDomains).forEach { domainClearGenerations[it] = generation }
                retainAttributes()
                advanceRevision(CookieMutationOrigin.Clear)
                persistToDisk()
            }
            affected.size
        }
    }

    /** Replaces a login target's complete cookie set and persists it as one transaction. */
    @Throws(Exception::class)
    fun commitAuthenticatedSession(url: HttpUrl, cookies: List<Cookie>) {
        synchronized(mutationLock) {
            val domain = url.host
            transaction(CookieMutationOrigin.LegacySession) {
                removeCookiesDeliverableToHost(domain)
                cookies.forEach { putCookie(domain, it) }
            }
        }
    }

    private fun putCookie(bucket: String, cookie: Cookie, sameSite: SessionCookieSameSite = cookie.sessionSameSite()) {
        val identity = CookieIdentity.from(cookie)
        cookieStore.values.forEach { it.remove(identity) }
        cookieStore.entries.removeIf { it.value.isEmpty() }
        cookieStore.getOrPut(bucket) { linkedMapOf() }[identity] = cookie
        sameSites[identity] = sameSite
    }

    private fun removeCookiesDeliverableToHost(targetHost: String) {
        val normalizedTarget = targetHost.lowercase().trimStart('.')
        cookieStore.values.forEach { cookies ->
            cookies.values.removeAll { cookie ->
                val cookieDomain = cookie.domain.lowercase().trimStart('.')
                if (cookie.hostOnly) {
                    normalizedTarget == cookieDomain
                } else {
                    normalizedTarget == cookieDomain || normalizedTarget.endsWith(".$cookieDomain")
                }
            }
        }
        cookieStore.entries.removeIf { it.value.isEmpty() }
        retainAttributes()
    }

    private fun snapshotCookieStore(): Map<String, MutableMap<CookieIdentity, Cookie>> =
        cookieStore.mapValues { (_, cookies) -> cookies.toMutableMap() }

    private fun restoreCookieStore(snapshot: Map<String, MutableMap<CookieIdentity, Cookie>>) {
        cookieStore.clear()
        snapshot.forEach { (domain, cookies) -> cookieStore[domain] = cookies.toMutableMap() }
    }

    // ── Persistence ────────────────────────────────────────────────────────────

    private fun loadFromDisk() {
        val file = storageFile ?: return
        if (!file.exists()) return
        try {
            val text = file.readText(Charsets.UTF_8)
            val root = json.parseToJsonElement(text).jsonObject
            val store = if (root["formatVersion"]?.jsonPrimitive?.intOrNull != null) {
                json.decodeFromString<PersistedCookieStore>(text).also {
                    require(it.formatVersion == 2 && it.revision >= 0 && it.clearSequence >= 0)
                    require(
                        it.globalClearGeneration in 0..it.clearSequence &&
                            it.domainClearGenerations.values.all { generation -> generation in 0..it.clearSequence },
                    )
                }
            } else {
                null
            }
            val persisted = store?.cookies ?: json.decodeFromString<Map<String, List<PersistedCookie>>>(text)
            val now = System.currentTimeMillis()
            // Construct the entire group before publishing either cookies or its stamp.
            val restored = persisted.flatMap { (domain, cookies) ->
                cookies.filter { it.expiresAt > now }.map { Triple(domain, it.toCookie(), it.sameSite) }
            }
            if (store != null) {
                revision = store.revision
                clearSequence = store.clearSequence
                globalClearGeneration = store.globalClearGeneration
                domainClearGenerations.putAll(store.domainClearGenerations)
                lastOrigin = store.lastOrigin
            }
            restored.forEach { (domain, cookie, sameSite) -> putCookie(domain, cookie, sameSite) }
        } catch (_: Exception) {
            // Corrupt or unreadable file — start fresh
            cookieStore.clear()
            sameSites.clear()
            domainClearGenerations.clear()
            revision = 0
            clearSequence = 0
            globalClearGeneration = 0
            lastOrigin = CookieMutationOrigin.LegacySession
        }
    }

    private fun persistToDisk() {
        try {
            persistToDiskOrThrow()
        } catch (_: Exception) {
            // Best-effort: ignore I/O failures silently
        }
    }

    private fun persistToDiskOrThrow() {
        val file = storageFile ?: return
        val parent = file.absoluteFile.parentFile
        parent?.mkdirs()
        val now = System.currentTimeMillis()
        val toSave = cookieStore.entries.associate { (domain, cookies) ->
            domain to cookies.values
                .filter { it.persistent && it.expiresAt > now }
                .map { PersistedCookie.from(it, sameSites[CookieIdentity.from(it)] ?: SessionCookieSameSite.UNKNOWN) }
        }.filterValues { it.isNotEmpty() }
        val temporary = File.createTempFile("${file.name}.", ".tmp", parent)
        try {
            temporary.writeText(
                json.encodeToString(
                    PersistedCookieStore(
                        2,
                        revision,
                        clearSequence,
                        globalClearGeneration,
                        domainClearGenerations.toMap(),
                        lastOrigin,
                        toSave,
                    ),
                ),
                Charsets.UTF_8,
            )
            persistenceReplace(temporary.toPath(), file.toPath())
        } finally {
            temporary.delete()
        }
    }

    private fun snapshotStorageFile(): StorageFileSnapshot? {
        val file = storageFile ?: return null
        val target = file.toPath()
        return if (Files.exists(target)) {
            StorageFileSnapshot(existed = true, bytes = Files.readAllBytes(target))
        } else {
            StorageFileSnapshot(existed = false)
        }
    }

    private fun restoreStorageFile(snapshot: StorageFileSnapshot?) {
        val file = storageFile ?: return
        val state = snapshot ?: return
        val target = file.toPath()
        if (!state.existed) {
            Files.deleteIfExists(target)
            return
        }

        val parent = file.absoluteFile.parentFile
        parent?.mkdirs()
        val temporary = File.createTempFile("${file.name}.rollback.", ".tmp", parent)
        try {
            Files.write(temporary.toPath(), checkNotNull(state.bytes))
            try {
                Files.move(
                    temporary.toPath(),
                    target,
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temporary.toPath(), target, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            temporary.delete()
        }
    }

    companion object {
        private val json = Json { ignoreUnknownKeys = true }
    }
}

@Serializable
enum class CookieMutationOrigin { Http, Manual, Clear, LegacySession, Browser, NativeAbi, Remote }

sealed interface RawCookieResult {
    data class Applied(val count: Int) : RawCookieResult
    data object NeedsAdapter : RawCookieResult
    data object Invalid : RawCookieResult
    data object PersistenceFailure : RawCookieResult
}

sealed interface CookieCommitResult {
    data class Committed(val snapshot: CookieSnapshot) : CookieCommitResult
    data object Stale : CookieCommitResult
    data class Rejected(val reason: CookieRejection) : CookieCommitResult
    data class Conflict(val keys: Set<CookieKey>) : CookieCommitResult
    data object PersistenceFailure : CookieCommitResult
}

private data class CookieIdentity(
    val name: String,
    val domain: String,
    val path: String,
) {
    companion object {
        fun from(cookie: Cookie) = CookieIdentity(
            name = cookie.name,
            domain = cookie.domain.lowercase().trimStart('.'),
            path = cookie.path,
        )
    }
}

private data class StorageFileSnapshot(
    val existed: Boolean,
    val bytes: ByteArray? = null,
)

@Serializable
private data class PersistedCookie(
    val name: String,
    val value: String,
    val domain: String,
    val path: String,
    val expiresAt: Long,
    val secure: Boolean,
    val httpOnly: Boolean,
    val hostOnly: Boolean = false,
    val sameSite: SessionCookieSameSite = SessionCookieSameSite.UNKNOWN,
) {
    override fun toString(): String = "PersistedCookie(<redacted>)"

    fun toCookie(): Cookie = Cookie.Builder()
        .name(name)
        .value(value)
        .apply { if (hostOnly) hostOnlyDomain(domain) else domain(domain) }
        .path(path)
        .expiresAt(expiresAt)
        .apply { if (secure) secure() }
        .apply { if (httpOnly) httpOnly() }
        .applySessionSameSite(sameSite)
        .build()

    companion object {
        fun from(cookie: Cookie, sameSite: SessionCookieSameSite) = PersistedCookie(
            name = cookie.name,
            value = cookie.value,
            domain = cookie.domain,
            path = cookie.path,
            expiresAt = cookie.expiresAt,
            secure = cookie.secure,
            httpOnly = cookie.httpOnly,
            hostOnly = cookie.hostOnly,
            sameSite = sameSite,
        )
    }
}

@Serializable
private data class PersistedCookieStore(
    val formatVersion: Int,
    val revision: Long,
    val clearSequence: Long,
    val globalClearGeneration: Long,
    val domainClearGenerations: Map<String, Long>,
    val lastOrigin: CookieMutationOrigin,
    val cookies: Map<String, List<PersistedCookie>>,
) {
    override fun toString(): String = "PersistedCookieStore(revision=$revision)"
}

private fun Cookie.sessionSameSite(): SessionCookieSameSite = when (sameSite?.lowercase()) {
    "none" -> SessionCookieSameSite.NONE
    "lax" -> SessionCookieSameSite.LAX
    "strict" -> SessionCookieSameSite.STRICT
    else -> SessionCookieSameSite.UNKNOWN
}

private fun Cookie.Builder.applySessionSameSite(value: SessionCookieSameSite): Cookie.Builder = apply {
    when (value) {
        SessionCookieSameSite.NONE -> sameSite("None")
        SessionCookieSameSite.LAX -> sameSite("Lax")
        SessionCookieSameSite.STRICT -> sameSite("Strict")
        SessionCookieSameSite.UNKNOWN, SessionCookieSameSite.UNSPECIFIED -> Unit
    }
}
