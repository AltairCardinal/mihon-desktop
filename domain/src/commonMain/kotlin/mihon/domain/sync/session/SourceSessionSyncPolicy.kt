package mihon.domain.sync.session

data class SourceSessionPolicyStamp(val value: String) {
    override fun toString() = "SourceSessionPolicyStamp(<redacted>)"
}

enum class SourceSessionDirection { PUBLISH, APPLY }
enum class SourceSessionEffectiveState {
    READY,
    PAUSED,
    NOT_CONNECTED,
    REQUIRES_PROTECTION,
    LOCKED,
    UNTRUSTED_SOURCE,
    UNSUPPORTED,
    CONFLICT,
    REPAIR_REQUIRED,
    INVALID_SCOPE,
}

data class SourceSessionPolicyInput(
    val scope: SourceSessionScope,
    val stamp: SourceSessionPolicyStamp,
    val requestedGlobal: Boolean,
    val requestedSources: Map<SourceSessionSourceIdentity, Boolean>,
    val connected: Boolean,
    val passwordProtected: Boolean,
    val unlocked: Boolean,
    val trustedSources: Set<SourceSessionSourceIdentity>,
    val adapterSupported: Boolean,
    val scopeConflict: Boolean = false,
    val repairPending: Boolean = false,
    val direction: SourceSessionDirection = SourceSessionDirection.PUBLISH,
    val existingAccount: SourceSessionAccountIdentity? = null,
)

data class SourceSessionPolicyDecision(val state: SourceSessionEffectiveState, val stamp: SourceSessionPolicyStamp) {
    val effective: Boolean get() = state == SourceSessionEffectiveState.READY
}

object SourceSessionSyncPolicy {
    fun evaluate(input: SourceSessionPolicyInput): SourceSessionPolicyDecision {
        val problem = input.scope.problem()
        val state = when {
            problem == SourceSessionScopeProblem.INCOMPLETE_SHARING -> SourceSessionEffectiveState.UNSUPPORTED
            problem != null || input.stamp.value.isBlank() -> SourceSessionEffectiveState.INVALID_SCOPE
            !input.requestedGlobal || input.scope.sharingSources.any { input.requestedSources[it] == false } ->
                SourceSessionEffectiveState.PAUSED
            !input.connected -> SourceSessionEffectiveState.NOT_CONNECTED
            !input.passwordProtected -> SourceSessionEffectiveState.REQUIRES_PROTECTION
            !input.unlocked -> SourceSessionEffectiveState.LOCKED
            !input.trustedSources.containsAll(
                input.scope.sharingSources,
            ) -> SourceSessionEffectiveState.UNTRUSTED_SOURCE
            !input.adapterSupported -> SourceSessionEffectiveState.UNSUPPORTED
            input.scopeConflict || accountConflict(input) -> SourceSessionEffectiveState.CONFLICT
            input.repairPending -> SourceSessionEffectiveState.REPAIR_REQUIRED
            else -> SourceSessionEffectiveState.READY
        }
        return SourceSessionPolicyDecision(state, input.stamp)
    }

    private fun accountConflict(input: SourceSessionPolicyInput): Boolean {
        if (input.direction != SourceSessionDirection.APPLY || input.existingAccount == null) return false
        val incoming = input.scope.account
        return incoming !is SourceSessionAccountIdentity.Known ||
            input.existingAccount !is SourceSessionAccountIdentity.Known || incoming != input.existingAccount
    }
}
