package mihon.data.sync.session

import mihon.data.sync.runtime.SourceSessionExchangeCandidate
import mihon.domain.sync.session.SourceSessionCookieContract
import mihon.domain.sync.session.SourceSessionCookieContracts
import mihon.domain.sync.session.SourceSessionMaterialKind
import mihon.domain.sync.session.SourceSessionMaterialMetadata
import mihon.domain.sync.session.SourceSessionScope
import mihon.domain.sync.session.SourceSessionSourceIdentity
import java.security.MessageDigest

data class InstalledCookieSessionSource(
    val identity: SourceSessionSourceIdentity,
    val origin: String,
    val trusted: Boolean,
    val registrationId: String,
    val versionCode: Long? = null,
)

/** Metadata-only catalog shared by both platforms. No Cookie authority is read during enumeration. */
class DeclaredCookieSessionCatalog(
    private val contracts: SourceSessionCookieContracts,
    private val processEpoch: String,
) {
    fun candidates(
        sources: List<InstalledCookieSessionSource>,
        registrationRevision: String,
    ): List<SourceSessionExchangeCandidate> {
        val catalogIdentity = sources.sortedBy { it.identity.sourceId }.flatMap {
            listOf(
                it.identity.sourceId.toString(),
                it.identity.ownerPackage,
                it.identity.signerSha256,
                it.origin,
                it.trusted.toString(),
                it.registrationId,
                it.versionCode?.toString().orEmpty(),
            )
        }
        val revision = digest(listOf(processEpoch, registrationRevision) + catalogIdentity)
        return sources.map { item ->
            val contract = contracts.find(item.identity, item.origin, item.versionCode)
            val group = if (contract == null) {
                listOf(item)
            } else {
                sources.filter { contract.owns(it.identity, it.origin, it.versionCode) }
            }
            val complete = contract != null && group.map { it.identity.sourceId }.toSet() == contract.sourceIds &&
                group.size == contract.sourceIds.size
            val sharing = group.mapTo(linkedSetOf()) { it.identity }
            SourceSessionExchangeCandidate(
                scope = SourceSessionScope(
                    source = item.identity,
                    adapter = SourceSessionCookieContract.ADAPTER_IDENTITY,
                    origins = setOf(item.origin),
                    sharingSources = sharing,
                    sharingComplete = complete,
                    localEpoch = processEpoch,
                ),
                trustedSources = group.filter { it.trusted }.mapTo(linkedSetOf()) { it.identity },
                adapterSupported = complete,
                catalogRevision = revision,
                materials = contract?.cookieKeys?.map { key ->
                    SourceSessionMaterialMetadata(
                        id = "cookie:${key.canonicalDomain}:${key.path}:${key.name}",
                        kind = SourceSessionMaterialKind.PERSISTENT_COOKIE,
                        origin = contract.origin,
                        key = key.name,
                        attributesComplete = true,
                        declared = true,
                    )
                }.orEmpty(),
                cookieContract = contract,
            )
        }
    }

    fun authorize(
        candidate: SourceSessionExchangeCandidate,
        current: List<SourceSessionExchangeCandidate>,
    ): SourceSessionCookieContract? {
        val live = current.singleOrNull { it.scope.source == candidate.scope.source } ?: return null
        if (!live.adapterSupported || live.scope.problem() != null ||
            !live.trustedSources.containsAll(live.scope.sharingSources) ||
            candidate.scope.adapter != live.scope.adapter || candidate.scope.origins != live.scope.origins ||
            candidate.scope.localEpoch != live.scope.localEpoch ||
            candidate.scope.sharingSources != live.scope.sharingSources ||
            candidate.catalogRevision != live.catalogRevision || candidate.cookieContract !== live.cookieContract
        ) {
            return null
        }
        return live.cookieContract
    }

    private fun digest(fields: List<String>): String = MessageDigest.getInstance("SHA-256")
        .digest(fields.joinToString("") { "${it.length}:$it" }.encodeToByteArray())
        .joinToString("") { "%02x".format(it) }
}
