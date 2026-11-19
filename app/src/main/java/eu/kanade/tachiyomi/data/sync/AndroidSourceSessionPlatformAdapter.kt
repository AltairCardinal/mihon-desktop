package eu.kanade.tachiyomi.data.sync

import eu.kanade.tachiyomi.network.AndroidCookieChanges
import eu.kanade.tachiyomi.network.AndroidCookieExportResult
import eu.kanade.tachiyomi.network.AndroidCookieImportResult
import eu.kanade.tachiyomi.network.AndroidCookieJar
import eu.kanade.tachiyomi.network.AndroidCookieSessions
import eu.kanade.tachiyomi.network.CookieScope
import eu.kanade.tachiyomi.network.SessionCookie
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.coroutines.CancellationException
import mihon.data.sync.runtime.SourceSessionExchangeCandidate
import mihon.data.sync.session.DeclaredCookieSessionCatalog
import mihon.data.sync.session.InstalledCookieSessionSource
import mihon.data.sync.session.PlatformSessionApplyOutcome
import mihon.data.sync.session.PlatformSessionCapture
import mihon.data.sync.session.SourceSessionPlatformAdapter
import mihon.domain.sync.session.AuthMaterialItem
import mihon.domain.sync.session.SourceSessionCookieContract
import mihon.domain.sync.session.SourceSessionCookieContracts
import mihon.domain.sync.session.SourceSessionLogoutContracts
import mihon.domain.sync.session.SourceSessionLogoutProof
import mihon.domain.sync.session.SourceSessionLogoutTicket
import mihon.domain.sync.session.SourceSessionScope
import mihon.domain.sync.session.SourceSessionSourceIdentity
import mihon.domain.sync.session.SourceSessionSourceTrust
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.UUID

/** Declared-key projection over the native authority, retaining the existing cold-import boundary. */
class AndroidSourceSessionPlatformAdapter(
    private val cookieJar: AndroidCookieJar,
    private val sourceProvider: () -> List<HttpSource>,
    private val trustResolver: (HttpSource) -> SourceSessionSourceTrust,
    private val clock: () -> Long = System::currentTimeMillis,
    private val processEpoch: String = UUID.randomUUID().toString(),
    contracts: SourceSessionCookieContracts = SourceSessionCookieContracts(),
    private val registrationRevision: () -> String = { "" },
    private val logoutContracts: SourceSessionLogoutContracts = SourceSessionLogoutContracts(),
) : SourceSessionPlatformAdapter {
    private val catalog = DeclaredCookieSessionCatalog(contracts, processEpoch)
    private val logout = AndroidSourceLogoutCoordinator(this, clock)
    override val supportsHotApply = false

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

    override fun isCandidateCurrent(candidate: SourceSessionExchangeCandidate): Boolean = authorized(candidate) != null

    override fun candidates(spaceId: String, generation: Long): List<SourceSessionExchangeCandidate> =
        catalog.candidates(
            sourceProvider().filter { it.id >= 0 }.mapNotNull { source ->
                val url = source.baseUrl.toHttpUrlOrNull() ?: return@mapNotNull null
                val origin = SourceSessionScope.canonicalOrigin(url.newBuilder().encodedPath("/").build().toString())
                    ?: return@mapNotNull null
                val trust = trustResolver(source)
                InstalledCookieSessionSource(trust.identity, origin, trust.trusted, trust.registrationId)
            },
            registrationRevision(),
        )

    override fun canonicalScopeKey(candidate: SourceSessionExchangeCandidate): String =
        candidate.cookieContract?.canonicalScopeKey() ?: "unavailable-cookie-v2:${candidate.scope.source.sourceId}"

    override suspend fun capture(candidate: SourceSessionExchangeCandidate): PlatformSessionCapture? {
        val contract = authorized(candidate) ?: return null
        val before = AndroidCookieChanges.hostOperationGeneration(contract.host) ?: return null
        val cookieScope = CookieScope("host:${contract.host}", setOf(contract.host))
        val root = contract.origin.toHttpUrlOrNull() ?: return null
        val urls = contract.cookieKeys.mapTo(linkedSetOf()) { root.newBuilder().encodedPath(it.path).build() }
        val exported = try {
            cookieJar.exportSession(cookieScope, urls)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return null
        }
        val snapshot = (exported as? AndroidCookieExportResult.Exported)?.snapshot ?: return null
        val after = AndroidCookieChanges.hostOperationGeneration(contract.host) ?: return null
        if (before != after || authorized(candidate) == null) return null
        val managed = contract.project(snapshot.cookies)
        if (managed.any { !contract.accepts(it, clock()) }) return null
        if (managed.isNotEmpty() && managed.map { it.key }.toSet() != contract.cookieKeys) return null
        return PlatformSessionCapture(
            contract.canonicalScopeKey(),
            contract.host,
            candidate.scope.account,
            after,
            false,
            managed,
            rawPreimageCookies = managed,
            logoutProof = logout.peek(candidate),
        )
    }

    override suspend fun isLocalGenerationCurrent(
        candidate: SourceSessionExchangeCandidate,
        expectedGen: Long,
    ): Boolean {
        val contract = authorized(candidate) ?: return false
        return AndroidCookieChanges.hostOperationGeneration(contract.host) == expectedGen
    }

    override suspend fun apply(
        candidate: SourceSessionExchangeCandidate,
        cookies: List<SessionCookie>,
        expectedPreimage: List<SessionCookie>,
        clearScope: Boolean,
        extraMaterials: List<AuthMaterialItem>,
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
        val deletes = contract.cookieKeys - target.map { it.key }.toSet()
        if (authorized(candidate) == null) return PlatformSessionApplyOutcome.NeedsAdapter
        return when (
            val result = AndroidCookieSessions.applyPatch(
                scope = CookieScope("host:${contract.host}", setOf(contract.host)),
                cookies = target,
                deletes = deletes,
                expected = expectedPreimage,
            )
        ) {
            AndroidCookieImportResult.Applied -> PlatformSessionApplyOutcome.Applied(
                "android-cold-${UUID.randomUUID()}",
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
