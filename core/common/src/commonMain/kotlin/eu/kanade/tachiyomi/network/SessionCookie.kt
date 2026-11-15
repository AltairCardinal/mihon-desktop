package eu.kanade.tachiyomi.network

import kotlinx.serialization.Serializable
import okhttp3.HttpUrl

@Serializable
enum class SessionCookieSameSite { UNKNOWN, UNSPECIFIED, NONE, LAX, STRICT }

@Serializable
enum class CookiePartitionKnowledge { UNKNOWN, UNPARTITIONED, PARTITIONED }

@Serializable
data class SessionCookie(
    val name: String,
    val value: String,
    val canonicalDomain: String,
    val hostOnly: Boolean,
    val path: String,
    val expiresAt: Long?,
    val secure: Boolean,
    val httpOnly: Boolean,
    val sameSite: SessionCookieSameSite,
    val partitionKey: String? = null,
    val partitionKnowledge: CookiePartitionKnowledge = CookiePartitionKnowledge.UNKNOWN,
) {
    val key: CookieKey get() = CookieKey(name, canonicalDomain, path, partitionKey)
    override fun toString(): String = "SessionCookie(<redacted>)"
}

@Serializable
data class CookieKey(
    val name: String,
    val canonicalDomain: String,
    val path: String,
    val partitionKey: String? = null,
) {
    override fun toString(): String = "CookieKey(<redacted>)"
}

/** Local Cookie allowlist only; source, extension and account identity belong to the higher-level owner. */
@Serializable
data class CookieScope(val id: String, val allowedHosts: Set<String>) {
    override fun toString(): String = "CookieScope(<redacted>, hostCount=${allowedHosts.size})"
}

sealed interface CookieCoverage {
    /** Exactly these canonical Cookie domains, with every path enumerated; does not include subdomains. */
    data class FullDomains(val domains: Set<String>) : CookieCoverage {
        override fun toString(): String = "FullDomains(count=${domains.size})"
    }

    /** A URL/path read never proves that a missing Cookie was deleted. */
    data class Urls(val urls: Set<HttpUrl>) : CookieCoverage {
        override fun toString(): String = "Urls(count=${urls.size})"
    }
}

data class CookieSnapshot(
    val scope: CookieScope,
    val revision: Long,
    val epoch: String,
    val capturedAtMillis: Long,
    val cookies: List<SessionCookie>,
    val coverage: CookieCoverage,
    val explicitDeletes: Set<CookieKey> = emptySet(),
) {
    override fun toString(): String = "CookieSnapshot(revision=$revision, cookieCount=${cookies.size})"
}

data class CookieCapabilities(val sameSite: Boolean = true, val partitioned: Boolean = false)

/** Per-snapshot bounds; overflowing or unrepresentable imports fail as a whole. */
data class CookieLimits(
    val maxCookies: Int = 4096,
    val maxCookieBytes: Int = 20_480,
    val maxTotalBytes: Long = 4L * 1024 * 1024,
)

sealed interface CookieChange {
    val key: CookieKey
    data class Upsert(val cookie: SessionCookie) : CookieChange {
        override val key: CookieKey get() = cookie.key
    }
    data class ExplicitDelete(override val key: CookieKey) : CookieChange
    data class Expired(override val key: CookieKey) : CookieChange
    data class MissingFromFullSnapshot(override val key: CookieKey) : CookieChange
    data class Unknown(override val key: CookieKey) : CookieChange
}

data class CookieDelta(val changes: List<CookieChange>) {
    val changedKeys: Set<CookieKey> get() = changes.filterNot {
        it is CookieChange.Unknown
    }.mapTo(linkedSetOf()) { it.key }
    override fun toString(): String = "CookieDelta(changeCount=${changes.size})"
}

enum class CookieRejection {
    ScopeMismatch,
    EpochMismatch,
    RevisionMismatch,
    InvalidCookie,
    InvalidSnapshot,
    BudgetExceeded,
    NeedsAdapter,
}

sealed interface CookieMergeResult {
    data class Merged(
        val cookies: List<SessionCookie>,
        val delta: CookieDelta,
        val expectedRevision: Long,
        val epoch: String,
    ) : CookieMergeResult {
        override fun toString(): String = "Merged(cookieCount=${cookies.size}, expectedRevision=$expectedRevision)"
    }
    data class Conflict(val keys: Set<CookieKey>) : CookieMergeResult
    data class Rejected(val reason: CookieRejection) : CookieMergeResult
}
