package mihon.domain.sync.session

enum class SourceSessionMaterialKind {
    PERSISTENT_COOKIE,
    SESSION_COOKIE,
    ACCESS_TOKEN,
    STORAGE,
    REFRESH_TOKEN,
    DEVICE_KEY,
    USERNAME_PASSWORD,
    SYNC_CREDENTIAL,
    PLATFORM_OAUTH,
    UNDECLARED_PREFERENCES,
}
enum class SourceSessionRefreshSemantics { UNKNOWN, ROTATING, NON_ROTATING_MULTI_DEVICE }

/** Describes material without accepting a value, secret payload, or a preferences store. */
data class SourceSessionMaterialMetadata(
    val id: String,
    val kind: SourceSessionMaterialKind,
    val origin: String,
    val key: String,
    val attributesComplete: Boolean = false,
    val firstParty: Boolean = true,
    val sameSiteKnown: Boolean = true,
    val partitionKnown: Boolean = true,
    val partitioned: Boolean = false,
    val knownDeviceBound: Boolean = false,
    val declared: Boolean = false,
    val accountValidated: Boolean = false,
    val expiryValidated: Boolean = false,
    val refreshSemantics: SourceSessionRefreshSemantics = SourceSessionRefreshSemantics.UNKNOWN,
) {
    override fun toString() = "SourceSessionMaterialMetadata(<redacted>)"
}

data class SourceSessionEphemeralWindow(
    val senderProcessSessionId: String,
    val capturedAtMillis: Long,
    val receiveByMillis: Long,
    val nowMillis: Long,
    val nonPersistentReceiver: Boolean,
    val reliableClock: Boolean,
) {
    override fun toString() = "SourceSessionEphemeralWindow(<redacted>)"
}

data class SourceSessionPortabilityDeclaration(
    val allowSeparatedGroup: Boolean = false,
    val declaredStorage: Map<String, Set<String>> = emptyMap(),
    val supportsPartitioned: Boolean = false,
    val multiDeviceRefreshEvidence: Boolean = false,
    val concurrencyEvidence: Boolean = false,
    val sessionTransfer: SourceSessionEphemeralWindow? = null,
) {
    override fun toString() = "SourceSessionPortabilityDeclaration(<redacted>)"
}

enum class SourceSessionPortabilityReason {
    EMPTY,
    INVALID_METADATA,
    INCOMPLETE_ATTRIBUTES,
    OUT_OF_SCOPE,
    THIRD_PARTY,
    DEVICE_BOUND,
    UNKNOWN_PARTITION,
    PARTITION_UNSUPPORTED,
    SESSION_UNSUPPORTED,
    SESSION_WINDOW_INVALID,
    UNDECLARED_STORAGE,
    UNVALIDATED_ACCOUNT_OR_EXPIRY,
    ROTATING_REFRESH,
    REFRESH_EVIDENCE_REQUIRED,
    FORBIDDEN_MATERIAL,
    INSEPARABLE_GROUP,
}

sealed interface SourceSessionPortabilityResult {
    class Portable(ids: Set<String>) : SourceSessionPortabilityResult {
        val ids = ids.toSet()
        override fun toString() = "Portable(count=${ids.size})"
    }
    data class LocalOnly(val reason: SourceSessionPortabilityReason) : SourceSessionPortabilityResult
    data class NeedsAdapter(val reason: SourceSessionPortabilityReason) : SourceSessionPortabilityResult
}

object SourceSessionPortability {
    fun evaluate(
        scope: SourceSessionScope,
        materials: List<SourceSessionMaterialMetadata>,
        declaration: SourceSessionPortabilityDeclaration = SourceSessionPortabilityDeclaration(),
    ): SourceSessionPortabilityResult {
        if (scope.problem() != null || materials.size > 256 ||
            materials.any { it.id.isBlank() || it.id.length > 256 || it.key.length > 1024 } ||
            materials.map { it.id }.toSet().size != materials.size
        ) {
            return SourceSessionPortabilityResult.NeedsAdapter(SourceSessionPortabilityReason.INVALID_METADATA)
        }
        if (materials.isEmpty()) return SourceSessionPortabilityResult.LocalOnly(SourceSessionPortabilityReason.EMPTY)
        val assessed = materials.map { it to assess(scope, it, declaration) }
        val blocked = assessed.mapNotNull { it.second }
        val portable = assessed.filter { it.second == null }.map { it.first.id }.toSet()
        val mixedSession = materials.any { it.kind == SourceSessionMaterialKind.SESSION_COOKIE } &&
            materials.any { it.kind != SourceSessionMaterialKind.SESSION_COOKIE }
        if (((blocked.isNotEmpty() && portable.isNotEmpty()) || mixedSession) && !declaration.allowSeparatedGroup) {
            return SourceSessionPortabilityResult.LocalOnly(SourceSessionPortabilityReason.INSEPARABLE_GROUP)
        }
        return if (portable.isNotEmpty()) SourceSessionPortabilityResult.Portable(portable) else blocked.first()
    }

    private fun assess(
        scope: SourceSessionScope,
        material: SourceSessionMaterialMetadata,
        declaration: SourceSessionPortabilityDeclaration,
    ): SourceSessionPortabilityResult? {
        fun local(reason: SourceSessionPortabilityReason) = SourceSessionPortabilityResult.LocalOnly(reason)
        fun needs(reason: SourceSessionPortabilityReason) = SourceSessionPortabilityResult.NeedsAdapter(reason)
        if (material.kind in
            setOf(
                SourceSessionMaterialKind.DEVICE_KEY,
                SourceSessionMaterialKind.USERNAME_PASSWORD,
                SourceSessionMaterialKind.SYNC_CREDENTIAL,
                SourceSessionMaterialKind.PLATFORM_OAUTH,
                SourceSessionMaterialKind.UNDECLARED_PREFERENCES,
            )
        ) {
            return local(SourceSessionPortabilityReason.FORBIDDEN_MATERIAL)
        }
        if (material.knownDeviceBound) return local(SourceSessionPortabilityReason.DEVICE_BOUND)
        if (material.refreshSemantics == SourceSessionRefreshSemantics.ROTATING) {
            return local(SourceSessionPortabilityReason.ROTATING_REFRESH)
        }
        if (material.origin !in scope.origins) return needs(SourceSessionPortabilityReason.OUT_OF_SCOPE)
        if (material.kind in
            setOf(SourceSessionMaterialKind.PERSISTENT_COOKIE, SourceSessionMaterialKind.SESSION_COOKIE)
        ) {
            if (material.key == "cf_clearance") return local(SourceSessionPortabilityReason.DEVICE_BOUND)
            if (!material.firstParty) return local(SourceSessionPortabilityReason.THIRD_PARTY)
            if (!material.partitionKnown) return local(SourceSessionPortabilityReason.UNKNOWN_PARTITION)
            if (material.partitioned && !declaration.supportsPartitioned) {
                return needs(SourceSessionPortabilityReason.PARTITION_UNSUPPORTED)
            }
            if (!material.attributesComplete || !material.sameSiteKnown) {
                return needs(SourceSessionPortabilityReason.INCOMPLETE_ATTRIBUTES)
            }
            if (material.kind == SourceSessionMaterialKind.SESSION_COOKIE) {
                val window =
                    declaration.sessionTransfer ?: return local(SourceSessionPortabilityReason.SESSION_UNSUPPORTED)
                if (!validSessionWindow(window)) return local(SourceSessionPortabilityReason.SESSION_WINDOW_INVALID)
            }
            return null
        }
        if (material.kind == SourceSessionMaterialKind.REFRESH_TOKEN) {
            if (material.refreshSemantics != SourceSessionRefreshSemantics.NON_ROTATING_MULTI_DEVICE ||
                !declaration.multiDeviceRefreshEvidence || !declaration.concurrencyEvidence
            ) {
                return needs(SourceSessionPortabilityReason.REFRESH_EVIDENCE_REQUIRED)
            }
        }
        if (!material.declared || !material.accountValidated || !material.expiryValidated) {
            return needs(SourceSessionPortabilityReason.UNVALIDATED_ACCOUNT_OR_EXPIRY)
        }
        if (material.kind in setOf(SourceSessionMaterialKind.STORAGE, SourceSessionMaterialKind.ACCESS_TOKEN) &&
            material.key !in declaration.declaredStorage[material.origin].orEmpty()
        ) {
            return needs(SourceSessionPortabilityReason.UNDECLARED_STORAGE)
        }
        return null
    }

    private fun validSessionWindow(window: SourceSessionEphemeralWindow): Boolean =
        window.senderProcessSessionId.isNotBlank() && window.senderProcessSessionId.length <= 128 &&
            window.nonPersistentReceiver && window.reliableClock && window.capturedAtMillis >= 0 &&
            window.receiveByMillis >= window.capturedAtMillis &&
            window.receiveByMillis - window.capturedAtMillis <= 300_000 &&
            window.nowMillis >= window.capturedAtMillis && window.nowMillis < window.receiveByMillis
}
