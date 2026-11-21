package mihon.domain.sync.session

import eu.kanade.tachiyomi.network.CookieKey
import eu.kanade.tachiyomi.network.CookiePartitionKnowledge
import eu.kanade.tachiyomi.network.SessionCookie
import eu.kanade.tachiyomi.network.SessionCookieSameSite
import eu.kanade.tachiyomi.network.SourceSessionMerge
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.security.MessageDigest

enum class SourceSessionCookieDomain { HOST_ONLY, EXACT_SITE_DOMAIN }

/** Host-owned adaptation evidence. Extensions cannot grant themselves a material declaration. */
class SourceSessionCookieContract(
    val id: String,
    val version: Int,
    val ownerPackage: String,
    val signerSha256: String,
    sourceIds: Set<Long>,
    val origin: String,
    cookieKeys: Set<CookieKey>,
    val domain: SourceSessionCookieDomain = SourceSessionCookieDomain.HOST_ONLY,
    val ownerVersionCode: Long? = null,
) {
    val sourceIds = sourceIds.toSet()
    val cookieKeys = cookieKeys.toSet()
    val host: String = origin.toHttpUrlOrNull()?.host.orEmpty()

    init {
        require(id.matches(Regex("[a-zA-Z0-9][a-zA-Z0-9._-]{0,63}")) && version > 0)
        require(ownerPackage.matches(Regex("[A-Za-z][A-Za-z0-9_]*(?:\\.[A-Za-z0-9_]+)+")))
        require(signerSha256.matches(Regex("[0-9a-f]{64}")) && signerSha256 != "0".repeat(64))
        require(this.sourceIds.isNotEmpty() && this.sourceIds.size <= 256 && this.sourceIds.all { it >= 0 })
        require(SourceSessionScope.canonicalOrigin(origin) == origin)
        require(ownerVersionCode == null || ownerVersionCode > 0L)
        if (domain == SourceSessionCookieDomain.EXACT_SITE_DOMAIN) {
            val site = checkNotNull(origin.toHttpUrlOrNull())
            require(site.isHttps && site.port == 443 && site.topPrivateDomain() == host)
        }
        require(this.cookieKeys.isNotEmpty() && this.cookieKeys.size <= 16)
        require(
            this.cookieKeys.all {
                it.canonicalDomain == host && it.partitionKey == null && it.name != "cf_clearance" &&
                    it.name.matches(Regex("[!#$%&'*+.^_`|~0-9A-Za-z-]+")) &&
                    it.path.length <= 2048 && it.path.startsWith('/') &&
                    it.path.none { char -> char <= ' ' || char >= '\u007f' || char in ";?#\\" } &&
                    origin.toHttpUrlOrNull()?.newBuilder()?.encodedPath(it.path)?.build()?.encodedPath == it.path
            },
        )
    }

    fun owns(source: SourceSessionSourceIdentity, sourceOrigin: String, versionCode: Long? = null): Boolean =
        source.ownerPackage == ownerPackage && source.signerSha256 == signerSha256 &&
            source.sourceId in sourceIds && sourceOrigin == origin &&
            (ownerVersionCode == null || ownerVersionCode == versionCode)

    fun project(cookies: List<SessionCookie>): List<SessionCookie> = cookies.filter { it.key in cookieKeys }

    fun accepts(cookie: SessionCookie, nowMillis: Long): Boolean {
        val expiresAt = cookie.expiresAt
        return cookie.key in cookieKeys && acceptsDomain(cookie) &&
            SourceSessionMerge.canonicalCookieDomain(cookie.canonicalDomain) == host && expiresAt != null &&
            expiresAt > nowMillis && cookie.sameSite != SessionCookieSameSite.UNKNOWN &&
            cookie.partitionKnowledge == CookiePartitionKnowledge.UNPARTITIONED && cookie.partitionKey == null
    }

    private fun acceptsDomain(cookie: SessionCookie): Boolean = when (domain) {
        SourceSessionCookieDomain.HOST_ONLY -> cookie.hostOnly
        SourceSessionCookieDomain.EXACT_SITE_DOMAIN -> !cookie.hostOnly && cookie.secure
    }

    /** A new namespace quarantines sourceId/origin-only records and every incompatible material contract. */
    fun canonicalScopeKey(): String {
        val domainMode = when (domain) {
            SourceSessionCookieDomain.HOST_ONLY -> "host-only"
            SourceSessionCookieDomain.EXACT_SITE_DOMAIN -> "exact-site-domain"
        }
        val fields = listOf("declared-cookie-v2", ownerPackage, signerSha256, id, version.toString(), origin) +
            sourceIds.sorted().map(Long::toString) +
            cookieKeys.sortedWith(compareBy({ it.path }, { it.name })).flatMap {
                listOf(it.canonicalDomain, it.path, it.name, domainMode, "unpartitioned", "persistent")
            }
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(fields.joinToString("") { "${it.length}:$it" }.encodeToByteArray())
            .joinToString("") { "%02x".format(it) }
        return "declared-cookie-v2:$digest"
    }

    override fun toString() = "SourceSessionCookieContract(<redacted>)"

    companion object {
        val ADAPTER_IDENTITY = SourceSessionAdapterIdentity("cookie.declared.v2", 2)
    }
}

/** Supported sites are added only after their authentication and expiry semantics have been verified. */
class SourceSessionCookieContracts(contracts: List<SourceSessionCookieContract> = emptyList()) {
    private val contracts = contracts.toList()

    fun find(
        source: SourceSessionSourceIdentity,
        origin: String,
        versionCode: Long? = null,
    ): SourceSessionCookieContract? = contracts.filter { it.owns(source, origin, versionCode) }.singleOrNull()

    fun observedKeysByScope(): Map<String, Set<CookieKey>> = if (contracts.size <= 32) {
        contracts.groupBy(SourceSessionCookieContract::canonicalScopeKey).mapNotNull { (scope, declarations) ->
            declarations.singleOrNull()?.let { scope to it.cookieKeys }
        }.toMap()
    } else {
        emptyMap()
    }

    companion object {
        fun production() = SourceSessionCookieContracts(listOf(KomiicSourceSession.cookieContract))
    }
}

object KomiicSourceSession {
    val cookieContract = SourceSessionCookieContract(
        id = "komiic-access",
        version = 1,
        ownerPackage = "eu.kanade.tachiyomi.extension.zh.komiic",
        signerSha256 = "9add655a78e96c4ec7a53ef89dccb557cb5d767489fac5e785d671a5a75d4da2",
        sourceIds = setOf(792_932_060_924_485_302L),
        origin = "https://komiic.com:443",
        cookieKeys = setOf(CookieKey("komiic-access-token", "komiic.com", "/")),
        domain = SourceSessionCookieDomain.EXACT_SITE_DOMAIN,
        ownerVersionCode = 106011L,
    )
}
