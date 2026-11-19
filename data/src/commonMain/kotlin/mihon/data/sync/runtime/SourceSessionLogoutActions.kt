package mihon.data.sync.runtime

import kotlinx.coroutines.Job
import mihon.data.sync.session.SourceLogoutEnqueueResult
import mihon.domain.sync.session.SourceSessionLogoutProof
import mihon.domain.sync.session.SourceSessionLogoutTicket

private suspend fun SyncRuntime.sameLogoutConnection(context: SourceSessionExchangeContext): Boolean {
    val current = connection() ?: return false
    return current.enabled && current.spaceId == context.material.descriptor.spaceId &&
        current.generation == context.material.descriptor.generation && current.repository == context.repository &&
        current.protectionMode == "password"
}

suspend fun SyncRuntime.prepareSourceLogout(
    candidate: SourceSessionExchangeCandidate,
    owner: Job,
): SourceSessionLogoutTicket? {
    val authorizationEpoch = credentials.authorizationEpoch.value
    val context = activeAuthExchangeContext() ?: return null
    if (credentials.authorizationEpoch.value != authorizationEpoch || !sameLogoutConnection(context)) return null
    val lease = sourceSessions.confirmedActionLease(
        context.material.descriptor,
        candidate,
        { credentials.authorizationEpoch.value == authorizationEpoch && sameLogoutConnection(context) },
        owner,
    ) ?: return null
    return authSourceSessionPort?.prepareSourceLogout(context, candidate, lease)
}

suspend fun SyncRuntime.sourceLogoutStillAllowed(
    candidate: SourceSessionExchangeCandidate,
    ticket: SourceSessionLogoutTicket,
): Boolean {
    val connection = connection() ?: return false
    return connection.enabled && connection.spaceId == ticket.spaceId && connection.generation == ticket.generation &&
        authSourceSessionPort?.sourceLogoutStillAllowed(candidate, ticket) == true
}

suspend fun SyncRuntime.enqueueSourceLogout(
    candidate: SourceSessionExchangeCandidate,
    proof: SourceSessionLogoutProof,
): SourceLogoutEnqueueResult {
    val context = activeAuthExchangeContext() ?: return SourceLogoutEnqueueResult.Stale
    if (!sameLogoutConnection(context)) return SourceLogoutEnqueueResult.Stale
    return authSourceSessionPort?.enqueueSourceLogout(context, candidate, proof) ?: SourceLogoutEnqueueResult.Stale
}
