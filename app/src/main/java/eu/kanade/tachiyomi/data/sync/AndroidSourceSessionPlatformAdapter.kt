package eu.kanade.tachiyomi.data.sync

import eu.kanade.tachiyomi.network.AndroidCookieChanges
import eu.kanade.tachiyomi.network.AndroidCookieExportResult
import eu.kanade.tachiyomi.network.AndroidCookieImportResult
import eu.kanade.tachiyomi.network.AndroidCookieJar
import eu.kanade.tachiyomi.network.AndroidCookieSessions
import eu.kanade.tachiyomi.network.CookieKey
import eu.kanade.tachiyomi.network.CookieScope
import eu.kanade.tachiyomi.network.LocalCookieChange
import eu.kanade.tachiyomi.network.SessionCookie
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.onStart
import mihon.data.sync.runtime.SourceSessionExchangeCandidate
import mihon.data.sync.session.CopyMangaWebsiteSessionHttp
import mihon.data.sync.session.CreativeComicAccessContract
import mihon.data.sync.session.DeclaredCookieSessionCatalog
import mihon.data.sync.session.InstalledCookieSessionSource
import mihon.data.sync.session.PlatformSessionApplyOutcome
import mihon.data.sync.session.PlatformSessionApplyPermit
import mihon.data.sync.session.PlatformSessionApplyPreimage
import mihon.data.sync.session.PlatformSessionCapture
import mihon.data.sync.session.SourceSessionPlatformAdapter
import mihon.data.sync.session.ZaimanhuaAccountProof
import mihon.data.sync.session.ZaimanhuaTokenSessionPort
import mihon.domain.sync.security.SyncSecureStore
import mihon.domain.sync.session.AuthMaterialItem
import mihon.domain.sync.session.CopyMangaWebsiteSession
import mihon.domain.sync.session.SourceSessionAccountIdentity
import mihon.domain.sync.session.SourceSessionCookieContract
import mihon.domain.sync.session.SourceSessionCookieContracts
import mihon.domain.sync.session.SourceSessionCookieDomain
import mihon.domain.sync.session.SourceSessionLogoutContracts
import mihon.domain.sync.session.SourceSessionLogoutProof
import mihon.domain.sync.session.SourceSessionLogoutTicket
import mihon.domain.sync.session.SourceSessionScope
import mihon.domain.sync.session.SourceSessionSourceIdentity
import mihon.domain.sync.session.SourceSessionSourceTrust
import mihon.domain.sync.session.ZaimanhuaAccessTokenContract
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import java.util.UUID

/** Declared-key projection over the native authority. Hot imports require a host-owned local preservation policy. */
class AndroidSourceSessionPlatformAdapter(
    private val cookieJar: AndroidCookieJar,
    private val sourceProvider: () -> List<HttpSource>,
    private val trustResolver: (HttpSource) -> SourceSessionSourceTrust,
    private val clock: () -> Long = System::currentTimeMillis,
    private val processEpoch: String = UUID.randomUUID().toString(),
    contracts: SourceSessionCookieContracts = SourceSessionCookieContracts(),
    private val registrationRevision: () -> String = { "" },
    private val logoutContracts: SourceSessionLogoutContracts = SourceSessionLogoutContracts(),
    hotProfilePreserveKeys: Map<SourceSessionCookieContract, Set<CookieKey>> = emptyMap(),
    tokenSecureStore: SyncSecureStore? = null,
    tokenClient: OkHttpClient? = null,
    tokenClientProvider: (() -> OkHttpClient)? = null,
    private val creativeComic: SourceSessionPlatformAdapter? = null,
    private val copyMangaWebsite: CopyMangaWebsiteSessionHttp? = null,
) : SourceSessionPlatformAdapter {
    private val catalog = DeclaredCookieSessionCatalog(contracts, processEpoch)
    private val observedKeys = contracts.observedKeysByScope()
    private val logout = AndroidSourceLogoutCoordinator(this, clock, copyMangaWebsite)
    private val localPreserveKeys = hotProfilePreserveKeys.mapValues { it.value.toSet() }
    override val supportsHotApply get() = localPreserveKeys.isNotEmpty() || copyMangaWebsite != null
    override fun supportsHotApply(sourceId: Long): Boolean =
        (sourceId == ZaimanhuaAccessTokenContract.SOURCE_ID && tokens != null) ||
            (sourceId == CreativeComicAccessContract.SOURCE_ID && creativeComic != null) ||
            (sourceId == CopyMangaWebsiteSession.source.sourceId && copyMangaWebsite != null) ||
            localPreserveKeys.isNotEmpty()
    private val tokens = tokenSecureStore?.let { store ->
        val proof = tokenClientProvider?.let(::ZaimanhuaAccountProof)
            ?: ZaimanhuaAccountProof(requireNotNull(tokenClient))
        ZaimanhuaTokenSessionPort(
            { sourceProvider().mapNotNull(AndroidZaimanhuaSessionAuthority::registration) },
            registrationRevision,
            store,
            proof::accepts,
            clock,
            processEpoch,
            AndroidZaimanhuaSessionAuthority.localChanges,
        )
    }

    private fun isToken(candidate: SourceSessionExchangeCandidate) =
        candidate.scope.adapter == ZaimanhuaAccessTokenContract.ADAPTER

    private fun isCreativeComic(candidate: SourceSessionExchangeCandidate) =
        candidate.scope.adapter == CreativeComicAccessContract.ADAPTER

    override fun localCookieChanges(authorizationVersion: () -> String): Flow<Map<String, LocalCookieChange>> = combine(
        AndroidCookieChanges.localChanges.revisions(observedKeys, authorizationVersion).onStart { emit(emptyMap()) },
        tokens?.localCookieChanges(authorizationVersion)?.onStart { emit(emptyMap()) } ?: flowOf(emptyMap()),
        creativeComic?.localCookieChanges(authorizationVersion)?.onStart { emit(emptyMap()) } ?: flowOf(emptyMap()),
    ) { cookies, token, ccc -> cookies + token + ccc }

    override fun localCookieCatalogVersion(): String = registrationRevision()

    init {
        localPreserveKeys.forEach { (contract, keys) ->
            require(contract.domain == SourceSessionCookieDomain.HOST_ONLY)
            require((keys + contract.cookieKeys).size <= 16)
            require(keys.all { it.canonicalDomain == contract.host && it.partitionKey == null })
            require(keys.none { it in contract.cookieKeys })
        }
    }

    fun logoutContract(candidate: SourceSessionExchangeCandidate) = authorized(candidate)?.let(logoutContracts::find)

    fun pendingLogout(candidate: SourceSessionExchangeCandidate): SourceSessionLogoutProof? =
        if (authorized(candidate) != null) logout.peek(candidate) else null

    override fun acknowledgeLogout(candidate: SourceSessionExchangeCandidate, proof: SourceSessionLogoutProof) {
        if (candidate.scope.source == proof.ticket.source) logout.acknowledge(proof)
    }

    suspend fun executeLogout(
        candidate: SourceSessionExchangeCandidate,
        ticket: SourceSessionLogoutTicket,
        permitted: suspend () -> Boolean,
    ): AndroidSourceLogoutResult {
        val contract = logoutContract(candidate) ?: return AndroidSourceLogoutResult.Stale
        val source = sourceProvider().singleOrNull { it.id == candidate.scope.source.sourceId }
            ?: return AndroidSourceLogoutResult.Stale
        return logout.execute(source, candidate, contract, ticket, { authorized(candidate) != null }, permitted)
    }

    override fun isCandidateCurrent(candidate: SourceSessionExchangeCandidate): Boolean =
        if (isCreativeComic(candidate)) {
            creativeComic?.isCandidateCurrent(candidate) == true
        } else if (isToken(candidate)) {
            tokens?.isCandidateCurrent(candidate) == true
        } else {
            authorized(candidate) != null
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
        if (isCreativeComic(candidate)) {
            CreativeComicAccessContract.SCOPE_KEY
        } else if (isToken(candidate)) {
            ZaimanhuaAccessTokenContract.canonicalScopeKey()
        } else {
            candidate.cookieContract?.canonicalScopeKey() ?: "unavailable-cookie-v2:${candidate.scope.source.sourceId}"
        }

    override suspend fun capture(candidate: SourceSessionExchangeCandidate): PlatformSessionCapture? {
        if (isCreativeComic(candidate)) return creativeComic?.capture(candidate)
        if (isToken(candidate)) return tokens?.capture(candidate)
        val contract = authorized(candidate) ?: return null
        val before = AndroidCookieChanges.hostOperationGeneration(contract.host) ?: return null
        val copyManga = contract === CopyMangaWebsiteSession.cookieContract
        val managed = try {
            if (copyManga) {
                AndroidCookieSessions.captureCopyMangaWebsiteCookies() ?: return null
            } else {
                val cookieScope = CookieScope("host:${contract.host}", setOf(contract.host))
                val root = contract.origin.toHttpUrlOrNull() ?: return null
                val snapshot = cookieJar.exportDeclaredSession(cookieScope, root, contract.cookieKeys)
                contract.project((snapshot as? AndroidCookieExportResult.Exported)?.snapshot?.cookies ?: return null)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return null
        }
        val after = AndroidCookieChanges.hostOperationGeneration(contract.host) ?: return null
        if (before != after || authorized(candidate) == null) return null
        val portable = contract.portableGroup(managed, clock()) ?: return null
        val websiteAccount = if (copyManga && portable.isNotEmpty()) {
            copyMangaWebsite?.account(portable.single(), clock())
        } else {
            null
        }
        if (copyManga && (
                AndroidCookieChanges.hostOperationGeneration(contract.host) != after ||
                    authorized(candidate) == null
                )
        ) {
            return null
        }
        return PlatformSessionCapture(
            contract.canonicalScopeKey(),
            contract.host,
            if (copyManga) websiteAccount ?: SourceSessionAccountIdentity.Unknown else candidate.scope.account,
            after,
            false,
            portable,
            rawPreimageCookies = managed,
            logoutProof = logout.peek(candidate),
            canPublish = !copyManga || portable.isEmpty() || websiteAccount != null,
        )
    }

    override suspend fun isLocalGenerationCurrent(
        candidate: SourceSessionExchangeCandidate,
        expectedGen: Long,
    ): Boolean {
        if (isCreativeComic(candidate)) return creativeComic?.isLocalGenerationCurrent(candidate, expectedGen) == true
        if (isToken(candidate)) return tokens?.isLocalGenerationCurrent(candidate, expectedGen) == true
        val contract = authorized(candidate) ?: return false
        return AndroidCookieChanges.hostOperationGeneration(contract.host) == expectedGen
    }

    override suspend fun apply(
        candidate: SourceSessionExchangeCandidate,
        cookies: List<SessionCookie>,
        expectedPreimage: List<SessionCookie>,
        clearScope: Boolean,
        extraMaterials: List<AuthMaterialItem>,
    ): PlatformSessionApplyOutcome = applyCookies(
        candidate,
        cookies,
        expectedPreimage,
        clearScope,
        extraMaterials,
        null,
    )

    override suspend fun applyAuthorized(
        candidate: SourceSessionExchangeCandidate,
        cookies: List<SessionCookie>,
        expectedPreimage: List<SessionCookie>,
        clearScope: Boolean,
        extraMaterials: List<AuthMaterialItem>,
        permit: PlatformSessionApplyPermit,
    ): PlatformSessionApplyOutcome = applyCookies(
        candidate,
        cookies,
        expectedPreimage,
        clearScope,
        extraMaterials,
        permit,
    )

    override suspend fun applyGroup(
        candidate: SourceSessionExchangeCandidate,
        cookies: List<SessionCookie>,
        extraMaterials: List<AuthMaterialItem>,
        expectedPreimage: PlatformSessionApplyPreimage,
        clearScope: Boolean,
        permit: PlatformSessionApplyPermit?,
    ): PlatformSessionApplyOutcome = if (isCreativeComic(candidate)) {
        creativeComic?.applyGroup(candidate, cookies, extraMaterials, expectedPreimage, clearScope, permit)
            ?: PlatformSessionApplyOutcome.NeedsAdapter
    } else if (isToken(candidate)) {
        tokens?.applyGroup(candidate, cookies, extraMaterials, expectedPreimage, clearScope, permit)
            ?: PlatformSessionApplyOutcome.NeedsAdapter
    } else {
        super.applyGroup(candidate, cookies, extraMaterials, expectedPreimage, clearScope, permit)
    }

    override suspend fun clearLocallyRevokedGroup(
        candidate: SourceSessionExchangeCandidate,
        expectedPreimage: PlatformSessionApplyPreimage,
    ): PlatformSessionApplyOutcome = if (isCreativeComic(candidate)) {
        creativeComic?.clearLocallyRevokedGroup(candidate, expectedPreimage) ?: PlatformSessionApplyOutcome.NeedsAdapter
    } else if (isToken(candidate)) {
        tokens?.clearLocallyRevokedGroup(candidate, expectedPreimage) ?: PlatformSessionApplyOutcome.NeedsAdapter
    } else {
        super.clearLocallyRevokedGroup(candidate, expectedPreimage)
    }

    private suspend fun applyCookies(
        candidate: SourceSessionExchangeCandidate,
        cookies: List<SessionCookie>,
        expectedPreimage: List<SessionCookie>,
        clearScope: Boolean,
        extraMaterials: List<AuthMaterialItem>,
        permit: PlatformSessionApplyPermit?,
    ): PlatformSessionApplyOutcome {
        val contract = authorized(candidate) ?: return PlatformSessionApplyOutcome.NeedsAdapter
        if (extraMaterials.isNotEmpty() || expectedPreimage.any { it.key !in contract.cookieKeys }) {
            return PlatformSessionApplyOutcome.NeedsAdapter
        }
        val target = if (clearScope) {
            emptyList()
        } else {
            cookies.map { cookie ->
                cookie.copy(expiresAt = cookie.expiresAt?.let { (it / 1000L) * 1000L })
            }
        }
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
        val exactSiteDomain = when (contract.domain) {
            SourceSessionCookieDomain.HOST_ONLY -> false
            SourceSessionCookieDomain.EXACT_SITE_DOMAIN,
            SourceSessionCookieDomain.COPY_MANGA_WEBSITE,
            -> true
            SourceSessionCookieDomain.SECURE_HOST_OR_EXACT_SITE_DOMAIN ->
                (target.firstOrNull() ?: expectedPreimage.firstOrNull())?.hostOnly == false
        }
        val deletes = contract.cookieKeys - target.map { it.key }.toSet()
        val copyManga = contract === CopyMangaWebsiteSession.cookieContract
        val copyGeneration = if (copyManga) {
            AndroidCookieChanges.hostOperationGeneration(contract.host) ?: return PlatformSessionApplyOutcome.Busy
        } else {
            null
        }
        if (copyManga && target.isNotEmpty()) {
            val account = copyMangaWebsite?.account(target.single(), clock())
                ?: return PlatformSessionApplyOutcome.Failed("website identity unavailable")
            if (permit != null && permit.incomingAccount != account) {
                return PlatformSessionApplyOutcome.LocalNewerOrConflict
            }
        }
        if (authorized(candidate) == null) return PlatformSessionApplyOutcome.NeedsAdapter
        val scope = CookieScope("host:${contract.host}", setOf(contract.host))
        val cold = if (copyGeneration != null) {
            if (permit != null && (permit.expectedLocalGeneration != copyGeneration || !permit.stillAllowed())) {
                return PlatformSessionApplyOutcome.LocalNewerOrConflict
            }
            AndroidCookieSessions.applyCopyMangaWebsitePatch(
                target,
                deletes,
                expectedPreimage,
                copyGeneration,
                authorizeNativeWrite = permit?.let { p -> { submit -> p.authorizeNativeWrite(submit) } },
                authorizeCommit = permit?.let { p -> { commit -> p.commitIfCurrent(commit) == true } },
            )
        } else {
            AndroidCookieSessions.applyPatch(
                scope,
                target,
                deletes,
                expectedPreimage,
                exactSiteDomain = exactSiteDomain,
            )
        }
        val preserve = localPreserveKeys[contract]
        val hot = if (permit != null && preserve != null && cold in HOT_FALLBACK_RESULTS) {
            applyHot(candidate, contract, scope, target, expectedPreimage, preserve, deletes, permit)
        } else {
            null
        }
        return when (val result = hot ?: cold) {
            AndroidCookieImportResult.Applied -> PlatformSessionApplyOutcome.Applied(
                "android-${if (hot != null) "hot" else "cold"}-${UUID.randomUUID()}",
                AndroidCookieChanges.hostOperationGeneration(contract.host) ?: 0L,
            )
            AndroidCookieImportResult.NeedsRestart -> PlatformSessionApplyOutcome.NeedsRestart
            AndroidCookieImportResult.NeedsAdapter,
            AndroidCookieImportResult.BudgetExceeded,
            -> PlatformSessionApplyOutcome.NeedsAdapter
            AndroidCookieImportResult.Busy -> PlatformSessionApplyOutcome.Busy
            AndroidCookieImportResult.Conflict -> PlatformSessionApplyOutcome.LocalNewerOrConflict
            AndroidCookieImportResult.RepairRequired -> PlatformSessionApplyOutcome.RepairRequired
            AndroidCookieImportResult.StorageFailure, AndroidCookieImportResult.NativeFailure,
            AndroidCookieImportResult.Restored, AndroidCookieImportResult.NothingPending,
            -> PlatformSessionApplyOutcome.Failed(result.name)
        }
    }

    private suspend fun applyHot(
        candidate: SourceSessionExchangeCandidate,
        contract: SourceSessionCookieContract,
        scope: CookieScope,
        target: List<SessionCookie>,
        expected: List<SessionCookie>,
        preserve: Set<CookieKey>,
        deletes: Set<CookieKey>,
        permit: PlatformSessionApplyPermit,
    ): AndroidCookieImportResult {
        if (!permit.stillAllowed()) return AndroidCookieImportResult.Conflict
        fun localStillCurrent(): Boolean = authorized(candidate) === contract &&
            AndroidCookieChanges.hostOperationGeneration(contract.host) == permit.expectedLocalGeneration

        val result = AndroidCookieSessions.activatePreparedProfile(
            scope,
            target,
            expected,
            preserve,
            deletes = deletes,
            authorizeNativeWrite = permit::authorizeNativeWrite,
            authorizeCommit = { commit -> permit.commitIfCurrent(commit) ?: AndroidCookieImportResult.Conflict },
            canCommit = ::localStillCurrent,
        )
        if (result != AndroidCookieImportResult.NeedsRestart) return result
        if (!permit.stillAllowed() || !localStillCurrent()) return AndroidCookieImportResult.Conflict
        return when (val prepared = AndroidCookieSessions.prepareHotProfile(scope)) {
            AndroidCookieImportResult.BudgetExceeded -> AndroidCookieImportResult.NeedsRestart
            else -> prepared
        }
    }

    private fun authorized(candidate: SourceSessionExchangeCandidate): SourceSessionCookieContract? =
        catalog.authorize(candidate, candidates("", 0))

    companion object {
        val ADAPTER_IDENTITY = SourceSessionCookieContract.ADAPTER_IDENTITY
        const val BUILTIN_SIGNER_SHA256 = "0000000000000000000000000000000000000000000000000000000000000000"

        private val HOT_FALLBACK_RESULTS = setOf(
            AndroidCookieImportResult.NeedsRestart,
            AndroidCookieImportResult.Busy,
            AndroidCookieImportResult.NeedsAdapter,
        )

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
