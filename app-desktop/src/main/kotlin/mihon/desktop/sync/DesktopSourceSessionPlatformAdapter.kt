package mihon.desktop.sync

import eu.kanade.tachiyomi.network.CookieCommitResult
import eu.kanade.tachiyomi.network.CookieDelta
import eu.kanade.tachiyomi.network.CookieMergeResult
import eu.kanade.tachiyomi.network.CookieMutationOrigin
import eu.kanade.tachiyomi.network.CookieScope
import eu.kanade.tachiyomi.network.CookieSnapshot
import eu.kanade.tachiyomi.network.DesktopCookieJar
import eu.kanade.tachiyomi.network.SessionCookie
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.onStart
import mihon.data.sync.runtime.SourceSessionExchangeCandidate
import mihon.data.sync.session.CopyMangaWebsiteSessionHttp
import mihon.data.sync.session.CreativeComicAccessContract
import mihon.data.sync.session.CreativeComicAccessSessionPort
import mihon.data.sync.session.DeclaredCookieSessionCatalog
import mihon.data.sync.session.InstalledCookieSessionSource
import mihon.data.sync.session.PlatformSessionApplyOutcome
import mihon.data.sync.session.PlatformSessionApplyPermit
import mihon.data.sync.session.PlatformSessionApplyPreimage
import mihon.data.sync.session.PlatformSessionCapture
import mihon.data.sync.session.SourceSessionPlatformAdapter
import mihon.data.sync.session.ZaimanhuaAccountProof
import mihon.data.sync.session.ZaimanhuaTokenSessionPort
import mihon.desktop.extension.DesktopZaimanhuaSessionAuthority
import mihon.domain.sync.security.SyncSecureStore
import mihon.domain.sync.session.AuthMaterialItem
import mihon.domain.sync.session.CopyMangaWebsiteSession
import mihon.domain.sync.session.SourceSessionAccountIdentity
import mihon.domain.sync.session.SourceSessionCookieContract
import mihon.domain.sync.session.SourceSessionCookieContracts
import mihon.domain.sync.session.SourceSessionScope
import mihon.domain.sync.session.SourceSessionSourceIdentity
import mihon.domain.sync.session.SourceSessionSourceTrust
import mihon.domain.sync.session.ZaimanhuaAccessTokenContract
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import java.util.UUID

/** Exchanges declared persistent keys and preserves the latest unrelated local state. */
class DesktopSourceSessionPlatformAdapter(
    private val cookieJar: DesktopCookieJar,
    private val sourceProvider: () -> List<HttpSource>,
    private val trustResolver: (HttpSource) -> SourceSessionSourceTrust,
    private val clock: () -> Long = System::currentTimeMillis,
    contracts: SourceSessionCookieContracts = SourceSessionCookieContracts(),
    private val registrationRevision: () -> String = { "" },
    processEpoch: String = UUID.randomUUID().toString(),
    private val logoutContracts: DesktopSourceLogoutContracts = DesktopSourceLogoutContracts(),
    tokenSecureStore: SyncSecureStore? = null,
    tokenClient: OkHttpClient? = null,
    tokenClientProvider: (() -> OkHttpClient)? = null,
    private val creativeComic: CreativeComicAccessSessionPort? = null,
    private val copyMangaWebsite: CopyMangaWebsiteSessionHttp? = null,
) : SourceSessionPlatformAdapter {
    private val catalog = DeclaredCookieSessionCatalog(contracts, processEpoch)
    private val observedKeys = contracts.observedKeysByScope()
    override val supportsHotApply: Boolean = true
    private val logout = DesktopSourceLogoutCoordinator(cookieJar, clock, copyMangaWebsite)
    private val tokens = tokenSecureStore?.let { store ->
        val proof = tokenClientProvider?.let(::ZaimanhuaAccountProof)
            ?: ZaimanhuaAccountProof(requireNotNull(tokenClient))
        ZaimanhuaTokenSessionPort(
            { sourceProvider().mapNotNull(DesktopZaimanhuaSessionAuthority::registration) },
            registrationRevision,
            store,
            proof::accepts,
            clock,
            processEpoch,
            DesktopZaimanhuaSessionAuthority.localChanges,
        )
    }

    private fun isToken(candidate: SourceSessionExchangeCandidate) =
        candidate.scope.adapter == ZaimanhuaAccessTokenContract.ADAPTER

    private fun isAccessToken(candidate: SourceSessionExchangeCandidate) =
        isToken(candidate) || candidate.scope.adapter == CreativeComicAccessContract.ADAPTER

    private fun accessPort(candidate: SourceSessionExchangeCandidate): SourceSessionPlatformAdapter? =
        if (isToken(candidate)) tokens else creativeComic

    suspend fun recoverLocalTokenJournal() = tokens?.recoverLocally() ?: Unit

    override fun localCookieChanges(authorizationVersion: () -> String) = combine(
        cookieJar.localChanges.revisions(observedKeys, authorizationVersion).onStart { emit(emptyMap()) },
        tokens?.localCookieChanges(authorizationVersion)?.onStart { emit(emptyMap()) } ?: flowOf(emptyMap()),
        creativeComic?.localCookieChanges(authorizationVersion)?.onStart { emit(emptyMap()) } ?: flowOf(emptyMap()),
    ) { cookies, token, browserAccess -> cookies + token + browserAccess }

    override fun localCookieCatalogVersion(): String = registrationRevision()

    fun logoutContract(candidate: SourceSessionExchangeCandidate): DesktopSourceLogoutContract? =
        authorized(candidate)?.let(logoutContracts::find)

    fun pendingLogout(candidate: SourceSessionExchangeCandidate): mihon.domain.sync.session.SourceSessionLogoutProof? =
        if (authorized(candidate) != null) logout.peek(candidate) else null

    override fun acknowledgeLogout(
        candidate: SourceSessionExchangeCandidate,
        proof: mihon.domain.sync.session.SourceSessionLogoutProof,
    ) {
        if (candidate.scope.source == proof.ticket.source) logout.acknowledge(proof)
    }

    suspend fun executeLogout(
        candidate: SourceSessionExchangeCandidate,
        ticket: mihon.domain.sync.session.SourceSessionLogoutTicket,
        permitted: suspend () -> Boolean,
    ): DesktopSourceLogoutResult {
        val contract = logoutContract(candidate) ?: return DesktopSourceLogoutResult.Stale
        val source = sourceProvider().singleOrNull { it.id == candidate.scope.source.sourceId }
            ?: return DesktopSourceLogoutResult.Stale
        return logout.execute(source, candidate, contract, ticket, { authorized(candidate) != null }, permitted)
    }

    override fun isCandidateCurrent(candidate: SourceSessionExchangeCandidate): Boolean =
        if (isAccessToken(candidate)) {
            accessPort(candidate)?.isCandidateCurrent(candidate) == true
        } else {
            authorized(candidate) !=
                null
        }

    override fun candidates(spaceId: String, generation: Long): List<SourceSessionExchangeCandidate> =
        catalog.candidates(
            sourceProvider().filter { it.id >= 0 }.mapNotNull { source ->
                val url = source.baseUrl.toHttpUrlOrNull() ?: return@mapNotNull null
                val trust = trustResolver(source)
                val websiteOrigin = copyMangaWebsite?.let { CopyMangaWebsiteSessionHttp.websiteOrigin(source, trust) }
                val origin = websiteOrigin
                    ?: SourceSessionScope.canonicalOrigin(url.newBuilder().encodedPath("/").build().toString())
                    ?: return@mapNotNull null
                InstalledCookieSessionSource(
                    trust.identity,
                    origin,
                    trust.trusted,
                    trust.registrationId,
                    trust.versionCode,
                )
            },
            registrationRevision(),
        ).let { cookies ->
            val tokenCandidates = tokens?.candidates(spaceId, generation).orEmpty() +
                creativeComic?.candidates(spaceId, generation).orEmpty()
            cookies.filterNot { cookie -> tokenCandidates.any { it.scope.source == cookie.scope.source } } +
                tokenCandidates
        }

    override fun canonicalScopeKey(candidate: SourceSessionExchangeCandidate): String =
        if (candidate.scope.adapter == CreativeComicAccessContract.ADAPTER) {
            CreativeComicAccessContract.SCOPE_KEY
        } else if (isToken(candidate)) {
            ZaimanhuaAccessTokenContract.canonicalScopeKey()
        } else {
            candidate.cookieContract?.canonicalScopeKey() ?: "unavailable-cookie-v2:${candidate.scope.source.sourceId}"
        }

    override suspend fun capture(candidate: SourceSessionExchangeCandidate): PlatformSessionCapture? {
        if (isAccessToken(candidate)) return accessPort(candidate)?.capture(candidate)
        val contract = authorized(candidate) ?: return null
        val snapshot = cookieJar.snapshot(contract.desktopScope())
        if (contract === CopyMangaWebsiteSession.cookieContract && snapshot.hasCopyMangaCookieCollision()) return null
        val managed = contract.project(snapshot.cookies)
        val portable = contract.portableGroup(managed, clock()) ?: return null
        val copyManga = contract === CopyMangaWebsiteSession.cookieContract
        val websiteAccount = if (copyManga && portable.isNotEmpty()) {
            copyMangaWebsite?.account(portable.single(), clock())
        } else {
            null
        }
        if (copyManga && !isLocalGenerationCurrent(candidate, snapshot.revision)) return null
        return PlatformSessionCapture(
            canonicalScopeKey = contract.canonicalScopeKey(),
            host = contract.host,
            account = if (copyManga) websiteAccount ?: SourceSessionAccountIdentity.Unknown else candidate.scope.account,
            localOperationGeneration = snapshot.revision,
            explicitDelete = false,
            cookies = portable,
            rawPreimageCookies = managed,
            logoutProof = logout.peek(candidate),
            canPublish = !copyManga || portable.isEmpty() || websiteAccount != null,
        )
    }

    override suspend fun isLocalGenerationCurrent(
        candidate: SourceSessionExchangeCandidate,
        expectedGen: Long,
    ): Boolean {
        if (isAccessToken(candidate)) {
            return accessPort(candidate)?.isLocalGenerationCurrent(candidate, expectedGen) ==
                true
        }
        val contract = authorized(candidate) ?: return false
        return cookieJar.snapshot(contract.desktopScope()).revision == expectedGen
    }

    override suspend fun apply(
        candidate: SourceSessionExchangeCandidate,
        cookies: List<SessionCookie>,
        expectedPreimage: List<SessionCookie>,
        clearScope: Boolean,
        extraMaterials: List<AuthMaterialItem>,
    ): PlatformSessionApplyOutcome = applyCookies(candidate, cookies, expectedPreimage, clearScope, extraMaterials)

    override suspend fun applyAuthorized(
        candidate: SourceSessionExchangeCandidate,
        cookies: List<SessionCookie>,
        expectedPreimage: List<SessionCookie>,
        clearScope: Boolean,
        extraMaterials: List<AuthMaterialItem>,
        permit: PlatformSessionApplyPermit,
    ): PlatformSessionApplyOutcome = applyCookies(candidate, cookies, expectedPreimage, clearScope, extraMaterials, permit)

    private suspend fun applyCookies(
        candidate: SourceSessionExchangeCandidate,
        cookies: List<SessionCookie>,
        expectedPreimage: List<SessionCookie>,
        clearScope: Boolean,
        extraMaterials: List<AuthMaterialItem>,
        permit: PlatformSessionApplyPermit? = null,
    ): PlatformSessionApplyOutcome {
        val contract = authorized(candidate) ?: return PlatformSessionApplyOutcome.NeedsAdapter
        if (extraMaterials.isNotEmpty() || expectedPreimage.any { it.key !in contract.cookieKeys }) {
            return PlatformSessionApplyOutcome.NeedsAdapter
        }
        val target = if (clearScope) emptyList() else cookies
        if (target.any { !contract.accepts(it, clock()) } ||
            (
                !clearScope &&
                    (target.map { it.key }.toSet() != contract.cookieKeys || target.size != contract.cookieKeys.size)
                )
        ) {
            return PlatformSessionApplyOutcome.NeedsAdapter
        }
        if (contract.hasDomainShapeConflict(expectedPreimage, target)) {
            return PlatformSessionApplyOutcome.LocalNewerOrConflict
        }
        val cookieScope = contract.desktopScope()
        val current = cookieJar.snapshot(cookieScope)
        if (contract === CopyMangaWebsiteSession.cookieContract && current.hasCopyMangaCookieCollision()) {
            return PlatformSessionApplyOutcome.LocalNewerOrConflict
        }
        if (contract.project(current.cookies).associateBy { it.key } != expectedPreimage.associateBy { it.key }) {
            return PlatformSessionApplyOutcome.LocalNewerOrConflict
        }
        val copyManga = contract === CopyMangaWebsiteSession.cookieContract
        if (copyManga && target.isNotEmpty()) {
            val account = copyMangaWebsite?.account(target.single(), clock())
                ?: return PlatformSessionApplyOutcome.Failed("website identity unavailable")
            if (permit != null && permit.incomingAccount != account) {
                return PlatformSessionApplyOutcome.LocalNewerOrConflict
            }
        }
        val next = current.cookies.filter { it.key !in contract.cookieKeys } + target
        val merged = CookieMergeResult.Merged(next, CookieDelta(emptyList()), current.revision, current.epoch)
        if (authorized(candidate) == null) return PlatformSessionApplyOutcome.NeedsAdapter
        fun commit() = cookieJar.compareAndSet(cookieScope, merged, CookieMutationOrigin.Remote)
        val result = if (copyManga && permit != null) {
            if (permit.expectedLocalGeneration != current.revision) return PlatformSessionApplyOutcome.LocalNewerOrConflict
            permit.commitIfCurrent(::commit) ?: return PlatformSessionApplyOutcome.LocalNewerOrConflict
        } else {
            commit()
        }
        return when (result) {
            is CookieCommitResult.Committed -> PlatformSessionApplyOutcome.Applied(
                "desktop-remote-${UUID.randomUUID()}",
                result.snapshot.revision,
            )
            CookieCommitResult.Stale, is CookieCommitResult.Conflict -> PlatformSessionApplyOutcome.LocalNewerOrConflict
            is CookieCommitResult.Rejected -> PlatformSessionApplyOutcome.NeedsAdapter
            CookieCommitResult.PersistenceFailure -> PlatformSessionApplyOutcome.Failed("cookie persistence failed")
        }
    }

    override suspend fun applyGroup(
        candidate: SourceSessionExchangeCandidate,
        cookies: List<SessionCookie>,
        extraMaterials: List<AuthMaterialItem>,
        expectedPreimage: PlatformSessionApplyPreimage,
        clearScope: Boolean,
        permit: PlatformSessionApplyPermit?,
    ): PlatformSessionApplyOutcome = if (isAccessToken(candidate)) {
        accessPort(candidate)?.applyGroup(candidate, cookies, extraMaterials, expectedPreimage, clearScope, permit)
            ?: PlatformSessionApplyOutcome.NeedsAdapter
    } else {
        super.applyGroup(candidate, cookies, extraMaterials, expectedPreimage, clearScope, permit)
    }

    override suspend fun clearLocallyRevokedGroup(
        candidate: SourceSessionExchangeCandidate,
        expectedPreimage: PlatformSessionApplyPreimage,
    ): PlatformSessionApplyOutcome = if (isAccessToken(candidate)) {
        accessPort(candidate)?.clearLocallyRevokedGroup(candidate, expectedPreimage) ?: PlatformSessionApplyOutcome.NeedsAdapter
    } else {
        super.clearLocallyRevokedGroup(candidate, expectedPreimage)
    }

    private fun authorized(candidate: SourceSessionExchangeCandidate): SourceSessionCookieContract? =
        catalog.authorize(candidate, candidates("", 0))

    companion object {
        val ADAPTER_IDENTITY = SourceSessionCookieContract.ADAPTER_IDENTITY
        const val BUILTIN_SIGNER_SHA256 = "0000000000000000000000000000000000000000000000000000000000000000"

        fun defaultTrustResolver(
            packageLookup: (Long) -> String?,
            signerLookup: (Long) -> String? = { null },
        ): (HttpSource) -> SourceSessionSourceTrust = { source ->
            val rawPkg = packageLookup(source.id)
            val pkg = rawPkg?.takeIf { it.matches(PACKAGE_REGEX) } ?: "builtin.source"
            val rawSigner = signerLookup(source.id)?.lowercase()
            val signer = rawSigner?.takeIf { it.matches(SHA256_REGEX) } ?: BUILTIN_SIGNER_SHA256
            SourceSessionSourceTrust(
                SourceSessionSourceIdentity(source.id, pkg, signer),
                rawPkg == pkg && rawSigner == signer && signer != BUILTIN_SIGNER_SHA256,
                "lookup:${System.identityHashCode(source)}",
            )
        }

        private val PACKAGE_REGEX = Regex("[A-Za-z][A-Za-z0-9_]*(?:\\.[A-Za-z0-9_]+)+")
        private val SHA256_REGEX = Regex("[0-9a-f]{64}")
    }
}


internal fun SourceSessionCookieContract.desktopScope(): CookieScope {
    val hosts = if (this === CopyMangaWebsiteSession.cookieContract) setOf(host, "www.$host") else setOf(host)
    return CookieScope("host:$host", hosts)
}

internal fun CookieSnapshot.hasCopyMangaCookieCollision() = cookies.any {
    it.name == CopyMangaWebsiteSession.key.name && (it.key != CopyMangaWebsiteSession.key || it.hostOnly) &&
        listOf("/", "/h5", "/web/person/home", "/api/v2/web/user/info").any { alreadyVisible ->
            alreadyVisible == it.path ||
                (alreadyVisible.startsWith(it.path) && (it.path.endsWith('/') || alreadyVisible[it.path.length] == '/'))
        }
}
