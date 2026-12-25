package mihon.data.sync.session

import eu.kanade.tachiyomi.network.CookieKey
import eu.kanade.tachiyomi.network.CookiePartitionKnowledge
import eu.kanade.tachiyomi.network.LocalCookieChanges
import eu.kanade.tachiyomi.network.SessionCookie
import eu.kanade.tachiyomi.network.SessionCookieSameSite
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonPrimitive
import mihon.data.sync.runtime.SourceSessionExchangeCandidate
import mihon.domain.sync.session.AuthMaterialItem
import mihon.domain.sync.session.AuthMaterialKind
import mihon.domain.sync.session.SourceSessionAccountIdentity
import mihon.domain.sync.session.SourceSessionAdapterIdentity
import mihon.domain.sync.session.SourceSessionMaterialKind
import mihon.domain.sync.session.SourceSessionMaterialMetadata
import mihon.domain.sync.session.SourceSessionPortabilityDeclaration
import mihon.domain.sync.session.SourceSessionScope
import mihon.domain.sync.session.SourceSessionSourceTrust
import okhttp3.OkHttpClient
import okio.ByteString.Companion.encodeUtf8
import java.util.concurrent.atomic.AtomicReference

object CreativeComicAccessContract {
    const val PACKAGE = "eu.kanade.tachiyomi.extension.zh.creativecomic"
    const val SIGNER = "9add655a78e96c4ec7a53ef89dccb557cb5d767489fac5e785d671a5a75d4da2"
    const val SOURCE_ID = 8_346_821_279_138_091_413L
    const val VERSION_CODE = 106004L
    const val TOKEN_KEY = "accessToken"
    const val HOST = "www.creative-comic.tw"
    const val ORIGIN = "https://www.creative-comic.tw:443"
    const val API_ORIGIN = "https://api.creative-comic.tw:443"
    const val SCOPE_KEY = "declared-creativecomic-access-token-v1"
    val ADAPTER = SourceSessionAdapterIdentity("creativecomic.access-token", 1)

    private val statisticsKeys = setOf(
        CookieKey("_ga", "creative-comic.tw", "/"),
        CookieKey("_ga_MM3XQ691MT", "creative-comic.tw", "/"),
        CookieKey("_fbp", "creative-comic.tw", "/"),
        CookieKey("_gcl_au", "creative-comic.tw", "/"),
        CookieKey("__lt__cid", HOST, "/"),
        CookieKey("__lt__sid", HOST, "/"),
    )

    /** Only website statistics observed independently of authentication may be discarded from a candidate. */
    fun isStatisticsCookie(cookie: SessionCookie): Boolean {
        val sameSite = if (cookie.name == "_fbp") SessionCookieSameSite.LAX else SessionCookieSameSite.UNSPECIFIED
        return cookie.key in statisticsKeys && !cookie.hostOnly && !cookie.secure && !cookie.httpOnly &&
            cookie.expiresAt != null && cookie.sameSite == sameSite &&
            cookie.partitionKnowledge == CookiePartitionKnowledge.UNPARTITIONED
    }

    internal fun owns(trust: SourceSessionSourceTrust): Boolean = trust.trusted && trust.versionCode == VERSION_CODE &&
        trust.identity.sourceId == SOURCE_ID && trust.identity.ownerPackage == PACKAGE &&
        trust.identity.signerSha256 == SIGNER
}

class CreativeComicAccessSnapshot(val token: String?, val generation: Long) {
    override fun toString() = "CreativeComicAccessSnapshot(<redacted>)"
}

class CreativeComicVerifiedAccess(val token: String, val accountId: String, val expiresAtMillis: Long) {
    override fun toString() = "CreativeComicVerifiedAccess(<redacted>)"
}

/** The platform supplies the existing encrypted slot and pinned plugin replacement, including its request gate. */
interface CreativeComicAccessAuthority {
    val trust: SourceSessionSourceTrust

    /** A null snapshot is unavailable. A snapshot with a null token is a proven blank local authority. */
    suspend fun snapshot(): CreativeComicAccessSnapshot?

    suspend fun replace(
        expected: CreativeComicAccessSnapshot,
        target: CreativeComicVerifiedAccess?,
        permit: PlatformSessionApplyPermit?,
        current: () -> Boolean,
    ): PlatformSessionApplyOutcome
}

/** A fixed, expiring browser bearer. Refresh credentials and Cookie state stay with their original profile. */
class CreativeComicAccessSessionPort(
    private val registration: () -> CreativeComicAccessAuthority?,
    private val client: () -> OkHttpClient,
    private val changes: LocalCookieChanges,
    private val clock: () -> Long,
    private val processEpoch: String,
) : SourceSessionPlatformAdapter {
    override val supportsHotApply = true
    private val accountProof = CreativeComicAccountProof(clock)
    private val observedAccount = AtomicReference<ObservedAccount?>()

    override fun localCookieChanges(authorizationVersion: () -> String) =
        changes.revisionsForScopes(setOf(Contract.SCOPE_KEY), authorizationVersion)

    override fun candidates(spaceId: String, generation: Long): List<SourceSessionExchangeCandidate> =
        listOfNotNull(authority()?.trust?.let(::candidate))

    override fun isCandidateCurrent(candidate: SourceSessionExchangeCandidate) = authority(candidate) != null

    override fun canonicalScopeKey(candidate: SourceSessionExchangeCandidate) = Contract.SCOPE_KEY

    override suspend fun capture(candidate: SourceSessionExchangeCandidate): PlatformSessionCapture? {
        val authority = authority(candidate) ?: return null
        val local = authority.snapshot() ?: return null
        val token = local.token
        val claims = token?.let { claims(it) ?: return null }
        val material = claims?.material(checkNotNull(token))
        val publishable = claims != null && verify(checkNotNull(token), claims) != null
        if (!isLocalGenerationCurrent(candidate, local.generation)) return null
        val account = claims?.account ?: SourceSessionAccountIdentity.Unknown
        observedAccount.set(ObservedAccount(authority.trust.registrationId, account))
        return PlatformSessionCapture(
            canonicalScopeKey = Contract.SCOPE_KEY,
            host = Contract.HOST,
            account = account,
            localOperationGeneration = local.generation,
            explicitDelete = false,
            cookies = emptyList(),
            extraMaterials = listOfNotNull(material),
            canPublish = publishable,
        )
    }

    override suspend fun isLocalGenerationCurrent(
        candidate: SourceSessionExchangeCandidate,
        expectedGen: Long,
    ): Boolean = authority(candidate)?.snapshot()?.generation == expectedGen

    override suspend fun apply(
        candidate: SourceSessionExchangeCandidate,
        cookies: List<SessionCookie>,
        expectedPreimage: List<SessionCookie>,
        clearScope: Boolean,
        extraMaterials: List<AuthMaterialItem>,
    ): PlatformSessionApplyOutcome = PlatformSessionApplyOutcome.NeedsAdapter

    override suspend fun applyGroup(
        candidate: SourceSessionExchangeCandidate,
        cookies: List<SessionCookie>,
        extraMaterials: List<AuthMaterialItem>,
        expectedPreimage: PlatformSessionApplyPreimage,
        clearScope: Boolean,
        permit: PlatformSessionApplyPermit?,
    ): PlatformSessionApplyOutcome {
        val expectedSize = if (clearScope) 0 else 1
        if (permit == null || permit.expectedLocalGeneration != expectedPreimage.localOperationGeneration ||
            cookies.isNotEmpty() || extraMaterials.size != expectedSize
        ) {
            return PlatformSessionApplyOutcome.NeedsAdapter
        }
        val material = extraMaterials.singleOrNull()
        val target = material?.let {
            val claims = claims(it.value) ?: return PlatformSessionApplyOutcome.NeedsAdapter
            if (it != claims.material(it.value) || claims.account != permit.incomingAccount) {
                return PlatformSessionApplyOutcome.NeedsAdapter
            }
            verify(it.value, claims) ?: return PlatformSessionApplyOutcome.NeedsAdapter
        }
        return replace(candidate, expectedPreimage, target, permit)
    }

    override suspend fun clearLocallyRevokedGroup(
        candidate: SourceSessionExchangeCandidate,
        expectedPreimage: PlatformSessionApplyPreimage,
    ): PlatformSessionApplyOutcome = replace(candidate, expectedPreimage, null, null)

    private suspend fun replace(
        candidate: SourceSessionExchangeCandidate,
        preimage: PlatformSessionApplyPreimage,
        target: CreativeComicVerifiedAccess?,
        permit: PlatformSessionApplyPermit?,
    ): PlatformSessionApplyOutcome {
        if (preimage.cookies.isNotEmpty() || preimage.extraMaterials.size > 1) {
            return PlatformSessionApplyOutcome.NeedsAdapter
        }
        val authority = authority(candidate) ?: return PlatformSessionApplyOutcome.NeedsAdapter
        val snapshot = authority.snapshot() ?: return PlatformSessionApplyOutcome.NeedsAdapter
        val token = snapshot.token
        val expected = token?.let { claims(it)?.material(it) ?: return PlatformSessionApplyOutcome.NeedsAdapter }
        if (snapshot.generation != preimage.localOperationGeneration ||
            listOfNotNull(expected) != preimage.extraMaterials ||
            permit?.stillAllowed() == false
        ) {
            return PlatformSessionApplyOutcome.LocalNewerOrConflict
        }
        return authority.replace(snapshot, target, permit) {
            (target == null || clock() in 0L..<target.expiresAtMillis) && isCandidateCurrent(candidate)
        }
    }

    private fun authority() = registration()?.takeIf { Contract.owns(it.trust) }

    private fun authority(request: SourceSessionExchangeCandidate): CreativeComicAccessAuthority? {
        val authority = authority() ?: return null
        val expected = candidate(authority.trust)
        return authority.takeIf {
            expected.catalogRevision == request.catalogRevision && expected.scope.source == request.scope.source &&
                expected.scope.adapter == request.scope.adapter && expected.scope.origins == request.scope.origins &&
                expected.scope.localEpoch == request.scope.localEpoch &&
                expected.scope.sharingSources == request.scope.sharingSources
        }
    }

    private fun candidate(trust: SourceSessionSourceTrust) = SourceSessionExchangeCandidate(
        scope = SourceSessionScope(
            source = trust.identity,
            adapter = Contract.ADAPTER,
            origins = setOf(Contract.ORIGIN, Contract.API_ORIGIN),
            sharingComplete = true,
            account = observedAccount.get()?.takeIf { it.registrationId == trust.registrationId }?.account
                ?: SourceSessionAccountIdentity.Unknown,
            localEpoch = processEpoch,
        ),
        trustedSources = setOf(trust.identity),
        adapterSupported = true,
        catalogRevision = "$processEpoch:${trust.registrationId}",
        materials = listOf(
            SourceSessionMaterialMetadata(
                id = Contract.TOKEN_KEY,
                kind = SourceSessionMaterialKind.ACCESS_TOKEN,
                origin = Contract.ORIGIN,
                key = Contract.TOKEN_KEY,
                attributesComplete = true,
                declared = true,
                accountValidated = true,
                expiryValidated = true,
            ),
        ),
        declaration = SourceSessionPortabilityDeclaration(
            declaredStorage = mapOf(Contract.ORIGIN to setOf(Contract.TOKEN_KEY)),
        ),
    )

    private suspend fun verify(value: String, claims: Claims): CreativeComicVerifiedAccess? = try {
        val proof = accountProof.verify(client(), value) as? CreativeComicAccountProof.Result.Verified
        if (proof != null && proof.accountId == claims.accountId && proof.expiresAtMillis == claims.expiresAtMillis) {
            CreativeComicVerifiedAccess(value, proof.accountId, proof.expiresAtMillis)
        } else {
            null
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }

    private fun claims(value: String): Claims? {
        val payload = CreativeComicAccountProof.payload(value) ?: return null
        val expiry = CreativeComicAccountProof.expiry(payload) ?: return null
        val subject = (payload["sub"] as? JsonPrimitive)?.content ?: return null
        if (subject.length !in 1..128 || subject.trim() != subject || subject.any(Char::isISOControl)) return null
        return Claims(subject, expiry)
    }

    private class ObservedAccount(val registrationId: String, val account: SourceSessionAccountIdentity)

    private class Claims(val accountId: String, val expiresAtMillis: Long) {
        val account = SourceSessionAccountIdentity.Known(
            "ccc-uid-" + "mihon-ccc-account-v1\u0000$accountId".encodeUtf8().sha256().hex(),
        )

        fun material(token: String) = AuthMaterialItem(
            kind = AuthMaterialKind.ACCESS_TOKEN,
            name = Contract.TOKEN_KEY,
            value = token,
            domain = Contract.HOST,
            hostOnly = true,
            path = "/",
            expiresAtMillis = expiresAtMillis,
            secure = true,
            origin = Contract.ORIGIN,
        )
    }
}

private typealias Contract = CreativeComicAccessContract
