package mihon.desktop.sync

import eu.kanade.tachiyomi.network.CookieCommitResult
import eu.kanade.tachiyomi.network.CookieDelta
import eu.kanade.tachiyomi.network.CookieMergeResult
import eu.kanade.tachiyomi.network.CookieMutationOrigin
import eu.kanade.tachiyomi.network.CookiePartitionKnowledge
import eu.kanade.tachiyomi.network.CookieScope
import eu.kanade.tachiyomi.network.DesktopCookieJar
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
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.UUID

/**
 * Desktop platform adapter connecting [DesktopCookieJar] to [mihon.data.sync.session.AuthSourceSessionExchangePort].
 * Supports single-host host-only non-partitioned persistent cookies with CAS revision & preimage checks.
 */
class DesktopSourceSessionPlatformAdapter(
    private val cookieJar: DesktopCookieJar,
    private val sourceProvider: () -> List<HttpSource>,
    private val trustResolver: (HttpSource) -> Pair<SourceSessionSourceIdentity, Boolean>,
    private val clock: () -> Long = System::currentTimeMillis,
) : SourceSessionPlatformAdapter {

    override val supportsHotApply: Boolean = true

    override fun candidates(spaceId: String, generation: Long): List<SourceSessionExchangeCandidate> {
        val sources = sourceProvider().filter { it.id >= 0L }
        val resolved = sources.mapNotNull { source ->
            val url = source.baseUrl.toHttpUrlOrNull() ?: return@mapNotNull null
            val host = SourceSessionMerge.canonicalCookieDomain(url.host) ?: return@mapNotNull null
            val origin = SourceSessionScope.canonicalOrigin("${url.scheme}://${url.host}:${url.port}")
                ?: return@mapNotNull null
            val (identity, trusted) = trustResolver(source)
            ResolvedSource(source, host, origin, identity, trusted)
        }
        val byHost = resolved.groupBy { it.host }
        val now = clock()
        return resolved.map { item ->
            val group = byHost.getValue(item.host)
            val sharingSources = group.map { it.identity }.toSet()
            val trustedSources = group.filter { it.trusted }.map { it.identity }.toSet()
            val cookieScope = CookieScope(id = "host:${item.host}", allowedHosts = setOf(item.host))
            val snapshot = cookieJar.snapshot(cookieScope)
            val liveCookies = snapshot.cookies.filter { cookie ->
                val expiresAt = cookie.expiresAt
                expiresAt == null || expiresAt > now
            }
            val metadata = if (liveCookies.isEmpty()) {
                listOf(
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
            } else {
                liveCookies.mapIndexed { idx, cookie ->
                    SourceSessionMaterialMetadata(
                        id = "cookie:${cookie.canonicalDomain}:${cookie.path}:${cookie.name}:$idx",
                        kind = if (cookie.expiresAt != null) {
                            SourceSessionMaterialKind.PERSISTENT_COOKIE
                        } else {
                            SourceSessionMaterialKind.SESSION_COOKIE
                        },
                        origin = item.origin,
                        key = cookie.name,
                        attributesComplete = cookie.hostOnly &&
                            cookie.expiresAt != null &&
                            cookie.sameSite != SessionCookieSameSite.UNKNOWN &&
                            cookie.partitionKnowledge == CookiePartitionKnowledge.UNPARTITIONED,
                        firstParty = cookie.canonicalDomain == item.host,
                        sameSiteKnown = cookie.sameSite != SessionCookieSameSite.UNKNOWN,
                        partitionKnown = cookie.partitionKnowledge != CookiePartitionKnowledge.UNKNOWN,
                        partitioned = cookie.partitionKey != null ||
                            cookie.partitionKnowledge == CookiePartitionKnowledge.PARTITIONED,
                        knownDeviceBound = cookie.name == "cf_clearance",
                        declared = true,
                    )
                }
            }
            val scope = SourceSessionScope(
                source = item.identity,
                adapter = ADAPTER_IDENTITY,
                origins = setOf(item.origin),
                sharingSources = sharingSources,
                sharingComplete = true,
                account = SourceSessionAccountIdentity.Unknown,
                localEpoch = snapshot.epoch,
            )
            SourceSessionExchangeCandidate(
                scope = scope,
                trustedSources = trustedSources,
                adapterSupported = true,
                catalogRevision = "${snapshot.epoch}:${snapshot.revision}:${trustedSources.size}",
                materials = metadata,
                declaration = SourceSessionPortabilityDeclaration(allowSeparatedGroup = false),
            )
        }
    }

    override suspend fun capture(candidate: SourceSessionExchangeCandidate): PlatformSessionCapture? {
        val host = singleHost(candidate) ?: return null
        val cookieScope = CookieScope(id = "host:$host", allowedHosts = setOf(host))
        val snapshot = cookieJar.snapshot(cookieScope)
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
            localOperationGeneration = snapshot.revision,
            explicitDelete = false,
            cookies = portable,
            rawPreimageCookies = snapshot.cookies,
        )
    }

    override suspend fun isLocalGenerationCurrent(
        candidate: SourceSessionExchangeCandidate,
        expectedGen: Long,
    ): Boolean {
        val host = singleHost(candidate) ?: return false
        return cookieJar.snapshot(CookieScope(id = "host:$host", allowedHosts = setOf(host))).revision == expectedGen
    }

    override suspend fun apply(
        candidate: SourceSessionExchangeCandidate,
        cookies: List<SessionCookie>,
        expectedPreimage: List<SessionCookie>,
        clearScope: Boolean,
        extraMaterials: List<AuthMaterialItem>,
    ): PlatformSessionApplyOutcome {
        val host = singleHost(candidate) ?: return PlatformSessionApplyOutcome.NeedsAdapter
        if (extraMaterials.isNotEmpty()) return PlatformSessionApplyOutcome.NeedsAdapter
        val cookieScope = CookieScope(id = "host:$host", allowedHosts = setOf(host))
        val current = cookieJar.snapshot(cookieScope)
        if (current.cookies != expectedPreimage) {
            return PlatformSessionApplyOutcome.LocalNewerOrConflict
        }
        val targetCookies = if (clearScope) {
            emptyList()
        } else {
            val now = clock()
            val valid = cookies.filter { cookie ->
                val expiresAt = cookie.expiresAt
                cookie.hostOnly &&
                    SourceSessionMerge.canonicalCookieDomain(cookie.canonicalDomain) == host &&
                    expiresAt != null &&
                    expiresAt > now &&
                    cookie.partitionKnowledge == CookiePartitionKnowledge.UNPARTITIONED &&
                    cookie.partitionKey == null &&
                    cookie.name != "cf_clearance"
            }
            if (valid.size != cookies.size) return PlatformSessionApplyOutcome.NeedsAdapter
            valid
        }
        val merged = CookieMergeResult.Merged(
            cookies = targetCookies,
            expectedRevision = current.revision,
            epoch = current.epoch,
            delta = CookieDelta(emptyList()),
        )
        return when (val result = cookieJar.compareAndSet(cookieScope, merged, CookieMutationOrigin.Remote)) {
            is CookieCommitResult.Committed -> PlatformSessionApplyOutcome.Applied(
                operationId = "desktop-remote-${UUID.randomUUID()}",
                localOperationGeneration = result.snapshot.revision,
            )
            CookieCommitResult.Stale,
            is CookieCommitResult.Conflict,
            -> PlatformSessionApplyOutcome.LocalNewerOrConflict
            is CookieCommitResult.Rejected -> PlatformSessionApplyOutcome.NeedsAdapter
            CookieCommitResult.PersistenceFailure -> PlatformSessionApplyOutcome.Failed("cookie persistence failed")
        }
    }

    private fun singleHost(candidate: SourceSessionExchangeCandidate): String? {
        val origin = candidate.scope.origins.singleOrNull() ?: return null
        val url = origin.toHttpUrlOrNull() ?: return null
        return SourceSessionMerge.canonicalCookieDomain(url.host)
    }

    private data class ResolvedSource(
        val source: HttpSource,
        val host: String,
        val origin: String,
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
