package mihon.domain.sync.session

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

data class SourceSessionSourceIdentity(val sourceId: Long, val ownerPackage: String, val signerSha256: String) {
    override fun toString() = "SourceSessionSourceIdentity(<redacted>)"
}

/** Proof belongs to the loaded source instance. A replacement gets a different registration identity. */
data class SourceSessionSourceTrust(
    val identity: SourceSessionSourceIdentity,
    val trusted: Boolean,
    val registrationId: String,
    val versionCode: Long? = null,
) {
    override fun toString() = "SourceSessionSourceTrust(<redacted>)"
}

data class SourceSessionAdapterIdentity(val id: String, val version: Int)

sealed interface SourceSessionAccountIdentity {
    data object Unknown : SourceSessionAccountIdentity
    data class Known(val id: String) : SourceSessionAccountIdentity {
        override fun toString() = "Known(<redacted>)"
    }
}

enum class SourceSessionScopeProblem { IDENTITY, ADAPTER, ORIGIN, EPOCH, ACCOUNT, INCOMPLETE_SHARING }

class SourceSessionScope(
    val source: SourceSessionSourceIdentity,
    val adapter: SourceSessionAdapterIdentity,
    origins: Set<String>,
    sharingSources: Set<SourceSessionSourceIdentity> = setOf(source),
    val sharingComplete: Boolean = false,
    val account: SourceSessionAccountIdentity = SourceSessionAccountIdentity.Unknown,
    val localEpoch: String,
) {
    val origins = origins.asSequence().take(129).toSet()
    val sharingSources = sharingSources.asSequence().take(257).toSet()

    fun problem(): SourceSessionScopeProblem? = when {
        !validIdentity(source) || sharingSources.any { !validIdentity(it) } -> SourceSessionScopeProblem.IDENTITY
        adapter.version <= 0 || !adapter.id.matches(Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}")) ->
            SourceSessionScopeProblem.ADAPTER
        origins.isEmpty() || origins.size > 128 || origins.any { canonicalOrigin(it) != it } ->
            SourceSessionScopeProblem.ORIGIN
        !opaque(localEpoch) -> SourceSessionScopeProblem.EPOCH
        account is SourceSessionAccountIdentity.Known && !opaque(account.id) -> SourceSessionScopeProblem.ACCOUNT
        !sharingComplete || sharingSources.size > 256 || source !in sharingSources ->
            SourceSessionScopeProblem.INCOMPLETE_SHARING
        else -> null
    }
    override fun toString() = "SourceSessionScope(<redacted>)"

    companion object {
        fun canonicalOrigin(raw: String): String? {
            if (raw.length > 2048 || raw != raw.trim()) return null
            val url = raw.toHttpUrlOrNull() ?: return null
            if (url.username.isNotEmpty() || url.password.isNotEmpty() || url.encodedPath != "/" ||
                url.query != null || url.fragment != null
            ) {
                return null
            }
            val host = if (':' in url.host) "[${url.host}]" else url.host
            return "${url.scheme}://$host:${url.port}"
        }

        private fun validIdentity(identity: SourceSessionSourceIdentity) = identity.sourceId >= 0 &&
            identity.ownerPackage.length <= 256 &&
            identity.ownerPackage.matches(Regex("[A-Za-z][A-Za-z0-9_]*(?:\\.[A-Za-z0-9_]+)+")) &&
            identity.signerSha256.matches(Regex("[0-9a-f]{64}"))

        private fun opaque(value: String) = value.isNotBlank() && value.length <= 512 &&
            value.none { it.isISOControl() }
    }
}
