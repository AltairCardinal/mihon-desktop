package eu.kanade.tachiyomi.data.sync

import eu.kanade.tachiyomi.network.AndroidCookieChanges
import eu.kanade.tachiyomi.network.AndroidCookieExportResult
import eu.kanade.tachiyomi.network.AndroidCookieImportResult
import eu.kanade.tachiyomi.network.AndroidCookieJar
import eu.kanade.tachiyomi.network.AndroidCookieSessions
import eu.kanade.tachiyomi.network.CookiePartitionKnowledge
import eu.kanade.tachiyomi.network.CookieScope
import eu.kanade.tachiyomi.network.SessionCookie
import eu.kanade.tachiyomi.network.SessionCookieSameSite
import eu.kanade.tachiyomi.network.SourceSessionMerge
import eu.kanade.tachiyomi.source.online.HttpSource
import mihon.data.sync.runtime.SourceSessionExchangeCandidate
import mihon.data.sync.session.PlatformSessionApplyOutcome
import mihon.data.sync.session.PlatformSessionCapture
import mihon.data.sync.session.SourceSessionPlatformAdapter
import mihon.domain.sync.session.AuthMaterialItem
import mihon.domain.sync.session.SourceSessionAccountIdentity
import mihon.domain.sync.session.SourceSessionAdapterIdentity
import mihon.domain.sync.session.SourceSessionMaterialKind
import mihon.domain.sync.session.SourceSessionMaterialMetadata
import mihon.domain.sync.session.SourceSessionPortabilityDeclaration
import mihon.domain.sync.session.SourceSessionScope
import mihon.domain.sync.session.SourceSessionSourceIdentity
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.UUID

/**
 * Android platform adapter connecting [AndroidCookieJar], [AndroidCookieChanges], and
 * [AndroidCookieSessions.applyPatch] to [mihon.data.sync.session.AuthSourceSessionExchangePort].
 * Preserves the RS-03E cold-import eligibility boundary (NeedsRestart vs NeedsAdapter).
 */
class AndroidSourceSessionPlatformAdapter(
    private val cookieJar: AndroidCookieJar,
    private val sourceProvider: () -> List<HttpSource>,
    private val trustResolver: (HttpSource) -> Pair<SourceSessionSourceIdentity, Boolean>,
    private val clock: () -> Long = System::currentTimeMillis,
    private val processEpoch: String = UUID.randomUUID().toString(),
) : SourceSessionPlatformAdapter {

    override val supportsHotApply: Boolean = false

    override fun candidates(spaceId: String, generation: Long): List<SourceSessionExchangeCandidate> {
        val sources = sourceProvider().filter { it.id >= 0L }
        val resolved = sources.mapNotNull { source ->
            val url = source.baseUrl.toHttpUrlOrNull() ?: return@mapNotNull null
            val host = SourceSessionMerge.canonicalCookieDomain(url.host) ?: return@mapNotNull null
            val origin = SourceSessionScope.canonicalOrigin("${url.scheme}://${url.host}:${url.port}")
                ?: return@mapNotNull null
            val (identity, trusted) = trustResolver(source)
            ResolvedSource(source, host, origin, url, identity, trusted)
        }
        val byHost = resolved.groupBy { it.host }
        return resolved.map { item ->
            val group = byHost.getValue(item.host)
            val sharingSources = group.map { it.identity }.toSet()
            val trustedSources = group.filter { it.trusted }.map { it.identity }.toSet()
            val hostGen = AndroidCookieChanges.hostOperationGeneration(item.host) ?: -1L
            val scope = SourceSessionScope(
                source = item.identity,
                adapter = ADAPTER_IDENTITY,
                origins = setOf(item.origin),
                sharingSources = sharingSources,
                sharingComplete = true,
                account = SourceSessionAccountIdentity.Unknown,
                localEpoch = processEpoch,
            )
            val metadata = listOf(
                SourceSessionMaterialMetadata(
                    id = "declared-persistent-cookie:${item.host}",
                    kind = SourceSessionMaterialKind.PERSISTENT_COOKIE,
                    origin = item.origin,
                    key = "*",
                    attributesComplete = true,
                    firstParty = true,
                    sameSiteKnown = true,
                    partitionKnown = true,
                    partitioned = false,
                    declared = true,
                ),
            )
            SourceSessionExchangeCandidate(
                scope = scope,
                trustedSources = trustedSources,
                adapterSupported = true,
                catalogRevision = "$processEpoch:$hostGen:${trustedSources.size}",
                materials = metadata,
                declaration = SourceSessionPortabilityDeclaration(allowSeparatedGroup = false),
            )
        }
    }

    override suspend fun capture(candidate: SourceSessionExchangeCandidate): PlatformSessionCapture? {
        val (host, rootUrl) = singleHostAndUrl(candidate) ?: return null
        val genBefore = AndroidCookieChanges.hostOperationGeneration(host) ?: return null
        val cookieScope = CookieScope(id = "host:$host", allowedHosts = setOf(host))
        val exported = try {
            cookieJar.exportSession(cookieScope, setOf(rootUrl))
        } catch (_: Exception) {
            return null
        }
        val snapshot = (exported as? AndroidCookieExportResult.Exported)?.snapshot ?: return null
        val genAfter = AndroidCookieChanges.hostOperationGeneration(host) ?: return null
        if (genAfter != genBefore) return null

        val now = clock()
        val portable = snapshot.cookies.filter { cookie ->
            val expiresAt = cookie.expiresAt
            cookie.hostOnly &&
                cookie.canonicalDomain == host &&
                expiresAt != null &&
                expiresAt > now &&
                cookie.sameSite != SessionCookieSameSite.UNKNOWN &&
                cookie.partitionKnowledge == CookiePartitionKnowledge.UNPARTITIONED &&
                cookie.partitionKey == null &&
                cookie.name != "cf_clearance"
        }
        return PlatformSessionCapture(
            canonicalScopeKey = canonicalScopeKey(candidate),
            host = host,
            account = candidate.scope.account,
            localOperationGeneration = genAfter,
            explicitDelete = false,
            cookies = portable,
            rawPreimageCookies = snapshot.cookies,
        )
    }

    override suspend fun isLocalGenerationCurrent(
        candidate: SourceSessionExchangeCandidate,
        expectedGen: Long,
    ): Boolean {
        val (host, _) = singleHostAndUrl(candidate) ?: return false
        return AndroidCookieChanges.hostOperationGeneration(host) == expectedGen
    }

    override suspend fun apply(
        candidate: SourceSessionExchangeCandidate,
        cookies: List<SessionCookie>,
        expectedPreimage: List<SessionCookie>,
        clearScope: Boolean,
        extraMaterials: List<AuthMaterialItem>,
    ): PlatformSessionApplyOutcome {
        val (host, _) = singleHostAndUrl(candidate) ?: return PlatformSessionApplyOutcome.NeedsAdapter
        if (extraMaterials.isNotEmpty()) return PlatformSessionApplyOutcome.NeedsAdapter
        val cookieScope = CookieScope(id = "host:$host", allowedHosts = setOf(host))
        val targetCookies = if (clearScope) {
            emptyList()
        } else {
            val now = clock()
            val valid = cookies.mapNotNull { cookie ->
                val rawExpiry = cookie.expiresAt ?: return@mapNotNull null
                val wholeSecondExpiry = (rawExpiry / 1000L) * 1000L
                if (!cookie.hostOnly ||
                    SourceSessionMerge.canonicalCookieDomain(cookie.canonicalDomain) != host ||
                    wholeSecondExpiry <= now ||
                    cookie.partitionKnowledge != CookiePartitionKnowledge.UNPARTITIONED ||
                    cookie.partitionKey != null ||
                    cookie.name == "cf_clearance"
                ) {
                    return@mapNotNull null
                }
                cookie.copy(expiresAt = wholeSecondExpiry)
            }
            if (valid.size != cookies.size) return PlatformSessionApplyOutcome.NeedsAdapter
            valid
        }
        val targetKeys = targetCookies.map { it.key }.toSet()
        val deletes = if (clearScope) {
            expectedPreimage.map { it.key }.toSet()
        } else {
            expectedPreimage.map { it.key }.filter { it !in targetKeys }.toSet()
        }

        return when (
            val result = AndroidCookieSessions.applyPatch(
                scope = cookieScope,
                cookies = targetCookies,
                deletes = deletes,
                expected = expectedPreimage,
            )
        ) {
            AndroidCookieImportResult.Applied -> PlatformSessionApplyOutcome.Applied(
                operationId = "android-cold-${UUID.randomUUID()}",
                localOperationGeneration = AndroidCookieChanges.hostOperationGeneration(host) ?: 0L,
            )
            AndroidCookieImportResult.NeedsRestart -> PlatformSessionApplyOutcome.NeedsRestart
            AndroidCookieImportResult.NeedsAdapter,
            AndroidCookieImportResult.BudgetExceeded,
            -> PlatformSessionApplyOutcome.NeedsAdapter
            AndroidCookieImportResult.Busy -> PlatformSessionApplyOutcome.Busy
            AndroidCookieImportResult.Conflict -> PlatformSessionApplyOutcome.LocalNewerOrConflict
            AndroidCookieImportResult.RepairRequired -> PlatformSessionApplyOutcome.RepairRequired
            AndroidCookieImportResult.StorageFailure,
            AndroidCookieImportResult.NativeFailure,
            AndroidCookieImportResult.Restored,
            AndroidCookieImportResult.NothingPending,
            -> PlatformSessionApplyOutcome.Failed(result.name)
        }
    }

    private fun singleHostAndUrl(candidate: SourceSessionExchangeCandidate): Pair<String, HttpUrl>? {
        val origin = candidate.scope.origins.singleOrNull() ?: return null
        val url = origin.toHttpUrlOrNull() ?: return null
        val host = SourceSessionMerge.canonicalCookieDomain(url.host) ?: return null
        return host to url.newBuilder().encodedPath("/").query(null).fragment(null).build()
    }

    private data class ResolvedSource(
        val source: HttpSource,
        val host: String,
        val origin: String,
        val rootUrl: HttpUrl,
        val identity: SourceSessionSourceIdentity,
        val trusted: Boolean,
    )

    companion object {
        val ADAPTER_IDENTITY = SourceSessionAdapterIdentity("cookie.host.v1", 1)
        const val BUILTIN_SIGNER_SHA256 = "0000000000000000000000000000000000000000000000000000000000000000"

        fun defaultTrustResolver(
            packageLookup: (Long) -> String?,
            signerLookup: (Long) -> String? = { null },
        ): (HttpSource) -> Pair<SourceSessionSourceIdentity, Boolean> = { source ->
            val rawPkg = packageLookup(source.id)
            val pkg = rawPkg?.takeIf { it.matches(PACKAGE_REGEX) } ?: "builtin.source"
            val rawSigner = signerLookup(source.id)?.lowercase()
            val signer = rawSigner?.takeIf { it.matches(SHA256_REGEX) } ?: BUILTIN_SIGNER_SHA256
            SourceSessionSourceIdentity(source.id, pkg, signer) to true
        }

        private val PACKAGE_REGEX = Regex("[A-Za-z][A-Za-z0-9_]*(?:\\.[A-Za-z0-9_]+)+")
        private val SHA256_REGEX = Regex("[0-9a-f]{64}")
    }
}
