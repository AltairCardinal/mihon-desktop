package mihon.domain.sync.session

import eu.kanade.tachiyomi.network.CookieKey
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * A host-issued confirmation ticket for one already published/applied local session.
 * These fields are not authority by themselves: the exchange owner must match its issued ticket
 * and durable local record before accepting a platform completion. No credential values are held.
 */
data class SourceSessionLogoutTicket(
    val id: String,
    val spaceId: String,
    val generation: Long,
    val canonicalScopeKey: String,
    val source: SourceSessionSourceIdentity,
    val registrationId: String,
    val recordId: String,
    val loginEpoch: String,
    val materialDigestHex: String,
    val localOperationGeneration: Long,
    val issuedAtMillis: Long,
    val expiresAtMillis: Long,
) {
    override fun toString() = "SourceSessionLogoutTicket(<redacted>)"
}

/**
 * Completion of a confirmed, declared source HTTP action and an exact native Cookie readback.
 * Capture only peeks this proof. It is acknowledged after the corresponding Revoke is durable;
 * a network retry must use that same outbox record instead of executing the site action again.
 */
class SourceSessionLogoutProof(
    val ticket: SourceSessionLogoutTicket,
    val completedAtMillis: Long,
    val localOperationGeneration: Long,
    verifiedCookieKeys: Set<CookieKey>,
) {
    val verifiedCookieKeys = verifiedCookieKeys.toSet()

    override fun toString() = "SourceSessionLogoutProof(<redacted>)"
}

enum class SourceSessionLogoutResponseEvidence {
    HOST_ONLY_NO_CONTENT,
    KOMIIC_EXACT_SITE_DOMAIN,
    COPY_MANGA_WEBSITE,
}

/** Host-owned evidence for a particular signed source, not an extension-authored URL callback. */
data class SourceSessionLogoutContract(
    val cookieContract: SourceSessionCookieContract,
    val encodedPath: String,
    val responseEvidence: SourceSessionLogoutResponseEvidence =
        SourceSessionLogoutResponseEvidence.HOST_ONLY_NO_CONTENT,
) {
    init {
        val root = requireNotNull(cookieContract.origin.toHttpUrlOrNull())
        require(encodedPath.startsWith('/') && !encodedPath.startsWith("//"))
        require(encodedPath.length <= 2048 && encodedPath.none { it <= ' ' || it in "?#\\" })
        require(root.newBuilder().encodedPath(encodedPath).build().encodedPath == encodedPath)
        if (responseEvidence == SourceSessionLogoutResponseEvidence.COPY_MANGA_WEBSITE) {
            require(cookieContract === CopyMangaWebsiteSession.cookieContract)
            require(encodedPath == CopyMangaWebsiteSession.LOGOUT_PATH)
        }
        if (responseEvidence == SourceSessionLogoutResponseEvidence.KOMIIC_EXACT_SITE_DOMAIN) {
            require(
                cookieContract.canonicalScopeKey() == KomiicSourceSession.cookieContract.canonicalScopeKey() &&
                    cookieContract.ownerVersionCodes == KomiicSourceSession.cookieContract.ownerVersionCodes &&
                    encodedPath == "/auth/logout",
            )
        }
    }
}

class SourceSessionLogoutContracts(contracts: List<SourceSessionLogoutContract> = emptyList()) {
    private val contracts = contracts.toList()

    fun find(cookieContract: SourceSessionCookieContract?): SourceSessionLogoutContract? =
        cookieContract?.let { cookie ->
            contracts.singleOrNull { it.cookieContract.canonicalScopeKey() == cookie.canonicalScopeKey() }
        }

    companion object {
        fun production() = SourceSessionLogoutContracts(
            listOf(
                SourceSessionLogoutContract(
                    KomiicSourceSession.cookieContract,
                    "/auth/logout",
                    SourceSessionLogoutResponseEvidence.KOMIIC_EXACT_SITE_DOMAIN,
                ),
                SourceSessionLogoutContract(
                    CopyMangaWebsiteSession.cookieContract,
                    CopyMangaWebsiteSession.LOGOUT_PATH,
                    SourceSessionLogoutResponseEvidence.COPY_MANGA_WEBSITE,
                ),
            ),
        )
    }
}
