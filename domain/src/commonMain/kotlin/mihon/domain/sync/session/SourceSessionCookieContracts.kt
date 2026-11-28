package mihon.domain.sync.session

import eu.kanade.tachiyomi.network.CookieKey
import eu.kanade.tachiyomi.network.CookiePartitionKnowledge
import eu.kanade.tachiyomi.network.SessionCookie
import eu.kanade.tachiyomi.network.SessionCookieSameSite
import eu.kanade.tachiyomi.network.SourceSessionMerge
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.security.MessageDigest

enum class SourceSessionCookieDomain {
    HOST_ONLY,
    EXACT_SITE_DOMAIN,
    SECURE_HOST_OR_EXACT_SITE_DOMAIN,
    COPY_MANGA_WEBSITE,
}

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
    ownerVersionCodes: Set<Long> = emptySet(),
    private val requireSecureHttpOnly: Boolean = false,
    private val anonymousKey: CookieKey? = null,
) {
    val sourceIds = sourceIds.toSet()
    val cookieKeys = cookieKeys.toSet()
    val ownerVersionCodes = ownerVersionCodes.toSet()
    val host: String = if (domain == SourceSessionCookieDomain.COPY_MANGA_WEBSITE) {
        CopyMangaWebsiteSession.COOKIE_DOMAIN
    } else {
        origin.toHttpUrlOrNull()?.host.orEmpty()
    }

    init {
        require(id.matches(Regex("[a-zA-Z0-9][a-zA-Z0-9._-]{0,63}")) && version > 0)
        require(ownerPackage.matches(Regex("[A-Za-z][A-Za-z0-9_]*(?:\\.[A-Za-z0-9_]+)+")))
        require(signerSha256.matches(Regex("[0-9a-f]{64}")) && signerSha256 != "0".repeat(64))
        require(this.sourceIds.isNotEmpty() && this.sourceIds.size <= 256 && this.sourceIds.all { it >= 0 })
        require(SourceSessionScope.canonicalOrigin(origin) == origin)
        require(!requireSecureHttpOnly || origin.toHttpUrlOrNull()?.isHttps == true)
        require(this.ownerVersionCodes.all { it > 0L })
        if (domain == SourceSessionCookieDomain.COPY_MANGA_WEBSITE) {
            require(id == "copy-manga-website" && version == 1)
            require(owns(CopyMangaWebsiteSession.source, CopyMangaWebsiteSession.ORIGIN, 87L))
            require(this.sourceIds == setOf(CopyMangaWebsiteSession.source.sourceId))
            require(this.ownerVersionCodes == setOf(87L))
            require(
                this.cookieKeys == setOf(CopyMangaWebsiteSession.key) && !requireSecureHttpOnly && anonymousKey == null,
            )
        } else if (domain != SourceSessionCookieDomain.HOST_ONLY) {
            val site = checkNotNull(origin.toHttpUrlOrNull())
            require(site.isHttps && site.port == 443 && site.topPrivateDomain() == host)
        }
        require(this.cookieKeys.isNotEmpty() && this.cookieKeys.size <= 16)
        require(anonymousKey == null || (this.cookieKeys.size > 1 && anonymousKey in this.cookieKeys))
        if (domain == SourceSessionCookieDomain.SECURE_HOST_OR_EXACT_SITE_DOMAIN) {
            require(this.cookieKeys.size == 1)
        }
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
            (ownerVersionCodes.isEmpty() || (versionCode != null && versionCode in ownerVersionCodes))

    fun project(cookies: List<SessionCookie>): List<SessionCookie> = cookies.filter { it.key in cookieKeys }

    /** An anonymous companion remains in the local comparison preimage, but grants no session to publish. */
    fun portableGroup(managed: List<SessionCookie>, nowMillis: Long): List<SessionCookie>? {
        if (managed.any { !accepts(it, nowMillis) }) return null
        if (managed.isEmpty() || (anonymousKey != null && managed.singleOrNull()?.key == anonymousKey)) {
            return emptyList()
        }
        return managed.takeIf { it.size == cookieKeys.size && it.map { cookie -> cookie.key }.toSet() == cookieKeys }
    }

    fun accepts(cookie: SessionCookie, nowMillis: Long): Boolean {
        val expiresAt = cookie.expiresAt
        return cookie.key in cookieKeys && acceptsDomain(cookie) &&
            (!requireSecureHttpOnly || (cookie.secure && cookie.httpOnly)) &&
            SourceSessionMerge.canonicalCookieDomain(cookie.canonicalDomain) == host && expiresAt != null &&
            expiresAt > nowMillis && cookie.sameSite != SessionCookieSameSite.UNKNOWN &&
            cookie.partitionKnowledge == CookiePartitionKnowledge.UNPARTITIONED && cookie.partitionKey == null
    }

    private fun acceptsDomain(cookie: SessionCookie): Boolean = when (domain) {
        SourceSessionCookieDomain.HOST_ONLY -> cookie.hostOnly
        SourceSessionCookieDomain.EXACT_SITE_DOMAIN -> !cookie.hostOnly && cookie.secure
        SourceSessionCookieDomain.SECURE_HOST_OR_EXACT_SITE_DOMAIN -> cookie.secure
        SourceSessionCookieDomain.COPY_MANGA_WEBSITE ->
            !cookie.hostOnly && !cookie.secure && !cookie.httpOnly &&
                CopyMangaWebsiteSession.isBearer(cookie.value)
    }

    /** Distinct native Cookie slots must never replace one another through a single-key patch. */
    fun hasDomainShapeConflict(before: List<SessionCookie>, after: List<SessionCookie>): Boolean =
        domain == SourceSessionCookieDomain.SECURE_HOST_OR_EXACT_SITE_DOMAIN &&
            (before + after).map { it.hostOnly }.distinct().size > 1

    /** A new namespace quarantines sourceId/origin-only records and every incompatible material contract. */
    fun canonicalScopeKey(): String {
        val domainMode = when (domain) {
            SourceSessionCookieDomain.HOST_ONLY -> "host-only"
            SourceSessionCookieDomain.EXACT_SITE_DOMAIN -> "exact-site-domain"
            SourceSessionCookieDomain.SECURE_HOST_OR_EXACT_SITE_DOMAIN -> "secure-host-or-exact-site-domain"
            SourceSessionCookieDomain.COPY_MANGA_WEBSITE -> "copy-manga-website-domain"
        }
        val fields = listOf("declared-cookie-v2", ownerPackage, signerSha256, id, version.toString(), origin) +
            sourceIds.sorted().map(Long::toString) +
            cookieKeys.sortedWith(compareBy({ it.path }, { it.name })).flatMap {
                listOf(it.canonicalDomain, it.path, it.name, domainMode, "unpartitioned", "persistent")
            } + listOfNotNull(
                "secure-http-only".takeIf { requireSecureHttpOnly },
                anonymousKey?.let { "anonymous:${it.canonicalDomain}:${it.path}:${it.name}" },
            )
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
            declarations.singleOrNull()?.let { contract ->
                // A WebView return names its visited host. This alias is a dirty signal only.
                val keys = if (contract === CopyMangaWebsiteSession.cookieContract) {
                    contract.cookieKeys + CopyMangaWebsiteSession.key.copy(canonicalDomain = "www.copy4000.com")
                } else {
                    contract.cookieKeys
                }
                scope to keys
            }
        }.toMap()
    } else {
        emptyMap()
    }

    companion object {
        fun production() = SourceSessionCookieContracts(
            listOf(
                KomiicSourceSession.cookieContract,
                NHentaiNetSourceSession.cookieContract,
                ZerobywSourceSession.cookieContract,
                CopyMangaWebsiteSession.cookieContract,
            ),
        )
    }
}

/** The site's remember-me login uses this host-only pair. A session-only login stays on the device. */
object ZerobywSourceSession {
    private const val HOST = "www.zerobyw33.com"
    const val URL_PREFERENCE = "overrideBaseUrl"

    fun secureDefault(current: String): String? = if (current.trimEnd('/') == "http://$HOST") "https://$HOST" else null

    val cookieContract = SourceSessionCookieContract(
        id = "zerobyw-remember-login",
        version = 1,
        ownerPackage = "eu.kanade.tachiyomi.extension.zh.zerobyw",
        signerSha256 = "9add655a78e96c4ec7a53ef89dccb557cb5d767489fac5e785d671a5a75d4da2",
        sourceIds = setOf(8_743_284_448_117_690_086L),
        origin = "https://$HOST:443",
        cookieKeys = setOf(CookieKey("W6vj_2132_auth", HOST, "/"), CookieKey("W6vj_2132_saltkey", HOST, "/")),
        ownerVersionCodes = setOf(106002L),
        requireSecureHttpOnly = true,
        anonymousKey = CookieKey("W6vj_2132_saltkey", HOST, "/"),
    )
}

/** The pinned source reads this one browser Cookie from its root. Refresh and API keys stay local. */
object NHentaiNetSourceSession {
    val cookieContract = SourceSessionCookieContract(
        id = "nhentai-net-access",
        version = 1,
        ownerPackage = "eu.kanade.tachiyomi.extension.all.nhentai",
        signerSha256 = "a5e2027162d4b7294d54fd069af923eee4078cc097765d3a0d84a747d3a8356e",
        sourceIds = setOf(
            7_309_872_737_163_460_316L,
            3_122_156_392_225_024_195L,
            4_726_175_775_739_752_699L,
            2_203_215_402_871_965_477L,
        ),
        origin = "https://nhentai.net:443",
        cookieKeys = setOf(CookieKey("access_token", "nhentai.net", "/")),
        domain = SourceSessionCookieDomain.SECURE_HOST_OR_EXACT_SITE_DOMAIN,
        ownerVersionCodes = setOf(104062L, 106001L),
    )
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
        ownerVersionCodes = setOf(106011L),
    )
}

/** The signed 1.6.87 extension and the single official website are the entire transferable scope. */
object CopyMangaWebsiteSession {
    const val ORIGIN = "https://www.copy4000.com:443"
    const val COOKIE_DOMAIN = "copy4000.com"
    const val IDENTITY_PATH = "/api/v2/web/user/info"
    const val LOGOUT_PATH = "/api/v1/logout"

    val source = SourceSessionSourceIdentity(
        6_696_312_508_930_833_206L,
        "eu.kanade.tachiyomi.extension.zh.copymanga",
        "896d1ca35175c42baf61b1a157e4354df9568beed4ccc82a03762d1167005e79",
    )
    val key = CookieKey("token", COOKIE_DOMAIN, "/")
    val cookieContract = SourceSessionCookieContract(
        id = "copy-manga-website",
        version = 1,
        ownerPackage = source.ownerPackage,
        signerSha256 = source.signerSha256,
        sourceIds = setOf(source.sourceId),
        origin = ORIGIN,
        cookieKeys = setOf(key),
        domain = SourceSessionCookieDomain.COPY_MANGA_WEBSITE,
        ownerVersionCodes = setOf(87L),
    )

    fun isBearer(value: String): Boolean = value.length in 1..8192 &&
        value.all { it in '!'..'~' && it !in "\",;\\" }
}
