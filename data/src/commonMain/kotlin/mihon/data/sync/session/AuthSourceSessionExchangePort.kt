package mihon.data.sync.session

import eu.kanade.tachiyomi.network.CookiePartitionKnowledge
import eu.kanade.tachiyomi.network.LocalCookieChange
import eu.kanade.tachiyomi.network.SessionCookie
import eu.kanade.tachiyomi.network.SessionCookieSameSite
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import mihon.data.sync.crypto.SyncAeadEngineFactory
import mihon.data.sync.runtime.SourceSessionExchangeCandidate
import mihon.data.sync.runtime.SourceSessionExchangeContext
import mihon.data.sync.runtime.SourceSessionExchangeLease
import mihon.data.sync.runtime.SourceSessionExchangePort
import mihon.data.sync.runtime.syncProblem
import mihon.data.sync.transport.AuthGitChannel
import mihon.data.sync.transport.AuthGitPublishRecord
import mihon.data.sync.transport.AuthGitPublishResult
import mihon.data.sync.transport.AuthGitPublishStatus
import mihon.data.sync.transport.AuthGitReadCursor
import mihon.data.sync.transport.AuthGitReadRound
import mihon.data.sync.transport.AuthGitReceiveResult
import mihon.data.sync.transport.AuthRemoteScopeIndex
import mihon.data.sync.transport.GitHubSyncTransport
import mihon.domain.sync.crypto.SyncAeadEngine
import mihon.domain.sync.crypto.SyncCryptoException
import mihon.domain.sync.crypto.SyncSpaceMaterial
import mihon.domain.sync.runtime.SyncRunProblem
import mihon.domain.sync.session.AuthExpiryPolicy
import mihon.domain.sync.session.AuthHeadSummary
import mihon.domain.sync.session.AuthMaterialItem
import mihon.domain.sync.session.AuthMaterialKind
import mihon.domain.sync.session.AuthRecordKind
import mihon.domain.sync.session.AuthScopeCausalState
import mihon.domain.sync.session.AuthScopeCausalStatus
import mihon.domain.sync.session.AuthSessionCryptoCodec
import mihon.domain.sync.session.AuthSessionRecord
import mihon.domain.sync.session.SourceSessionAccountIdentity
import mihon.domain.sync.session.SourceSessionDirection
import mihon.domain.sync.session.SourceSessionLogoutProof
import mihon.domain.sync.session.SourceSessionLogoutTicket
import mihon.domain.sync.session.SourceSessionPolicyStamp
import mihon.domain.sync.transport.SyncRepository
import okio.ByteString.Companion.toByteString
import java.util.UUID

private suspend fun AuthGitChannel.publishAuthorized(
    lease: SourceSessionExchangeLease?,
    repository: SyncRepository,
    material: SyncSpaceMaterial,
    records: List<AuthGitPublishRecord>,
    materialStillCurrent: suspend () -> Boolean,
): AuthGitPublishResult {
    if (lease == null) return publish(repository, material, records)
    return lease.withPublishAdmission(materialStillCurrent) { publish(repository, material, records) }
}

data class PlatformSessionCapture(
    val canonicalScopeKey: String,
    val host: String,
    val account: SourceSessionAccountIdentity,
    val localOperationGeneration: Long,
    val explicitDelete: Boolean,
    val cookies: List<SessionCookie>,
    val extraMaterials: List<AuthMaterialItem> = emptyList(),
    val rawPreimageCookies: List<SessionCookie> = cookies,
    val logoutProof: SourceSessionLogoutProof? = null,
    val rawPreimageExtraMaterials: List<AuthMaterialItem> = extraMaterials,
    /** A retained local preimage may be invalid for publication, for example after server-side expiry. */
    val canPublish: Boolean = true,
) {
    override fun toString(): String =
        "PlatformSessionCapture(opGen=$localOperationGeneration, explicitDelete=$explicitDelete, cookies=${cookies.size})"
}

/** Exact, in-memory state to compare before replacing a group, including locally unexportable material. */
class PlatformSessionApplyPreimage internal constructor(capture: PlatformSessionCapture) {
    val cookies = capture.rawPreimageCookies.toList()
    val extraMaterials = capture.rawPreimageExtraMaterials.toList()
    val localOperationGeneration = capture.localOperationGeneration

    override fun toString(): String = "PlatformSessionApplyPreimage(<redacted>)"
}

sealed interface PlatformSessionApplyOutcome {
    data class Applied(val operationId: String, val localOperationGeneration: Long) : PlatformSessionApplyOutcome
    data object NeedsRestart : PlatformSessionApplyOutcome
    data object NeedsAdapter : PlatformSessionApplyOutcome
    data object Busy : PlatformSessionApplyOutcome
    data object LocalNewerOrConflict : PlatformSessionApplyOutcome
    data object RepairRequired : PlatformSessionApplyOutcome
    data class Failed(val reason: String) : PlatformSessionApplyOutcome
}

class PlatformSessionApplyPermit internal constructor(
    val expectedLocalGeneration: Long,
    private val lease: SourceSessionExchangeLease,
    private val existingAccount: SourceSessionAccountIdentity?,
    val incomingAccount: SourceSessionAccountIdentity? = null,
) {
    suspend fun stillAllowed() = lease.canTransfer(SourceSessionDirection.APPLY, existingAccount)

    fun authorizeNativeWrite(action: () -> Unit): Boolean = lease.authorizeNativeWrite(existingAccount, action)

    suspend fun <T : Any> commitIfCurrent(action: () -> T): T? {
        var result: T? = null
        return if (lease.commitApply(existingAccount) { result = action() }) result else null
    }
}

interface SourceSessionPlatformAdapter {
    val supportsHotApply: Boolean

    fun supportsHotApply(sourceId: Long): Boolean = supportsHotApply

    fun localCookieChanges(authorizationVersion: () -> String): Flow<Map<String, LocalCookieChange>> = emptyFlow()

    fun localCookieCatalogVersion(): String = ""

    fun candidates(spaceId: String, generation: Long): List<SourceSessionExchangeCandidate>

    fun isCandidateCurrent(candidate: SourceSessionExchangeCandidate): Boolean

    fun canonicalScopeKey(candidate: SourceSessionExchangeCandidate): String =
        "source:${candidate.scope.source.sourceId}:${candidate.scope.origins.sorted().joinToString(",")}"

    suspend fun capture(candidate: SourceSessionExchangeCandidate): PlatformSessionCapture?

    fun acknowledgeLogout(candidate: SourceSessionExchangeCandidate, proof: SourceSessionLogoutProof) = Unit

    suspend fun isLocalGenerationCurrent(candidate: SourceSessionExchangeCandidate, expectedGen: Long): Boolean

    suspend fun apply(
        candidate: SourceSessionExchangeCandidate,
        cookies: List<SessionCookie>,
        expectedPreimage: List<SessionCookie>,
        clearScope: Boolean,
        extraMaterials: List<AuthMaterialItem> = emptyList(),
    ): PlatformSessionApplyOutcome

    suspend fun applyAuthorized(
        candidate: SourceSessionExchangeCandidate,
        cookies: List<SessionCookie>,
        expectedPreimage: List<SessionCookie>,
        clearScope: Boolean,
        extraMaterials: List<AuthMaterialItem>,
        permit: PlatformSessionApplyPermit,
    ): PlatformSessionApplyOutcome = apply(candidate, cookies, expectedPreimage, clearScope, extraMaterials)

    /** Mixed adapters compare the full preimage under the same authority as the replacement or clear. */
    suspend fun applyGroup(
        candidate: SourceSessionExchangeCandidate,
        cookies: List<SessionCookie>,
        extraMaterials: List<AuthMaterialItem>,
        expectedPreimage: PlatformSessionApplyPreimage,
        clearScope: Boolean,
        permit: PlatformSessionApplyPermit?,
    ): PlatformSessionApplyOutcome {
        if (extraMaterials.isNotEmpty() || expectedPreimage.extraMaterials.isNotEmpty()) {
            return PlatformSessionApplyOutcome.NeedsAdapter
        }
        return if (permit == null) {
            apply(candidate, cookies, expectedPreimage.cookies, clearScope)
        } else {
            applyAuthorized(candidate, cookies, expectedPreimage.cookies, clearScope, emptyList(), permit)
        }
    }

    /** Local revoke was durably queued by the host; separate from remote transfer admission. */
    suspend fun clearLocallyRevokedGroup(
        candidate: SourceSessionExchangeCandidate,
        expectedPreimage: PlatformSessionApplyPreimage,
    ): PlatformSessionApplyOutcome = applyGroup(
        candidate,
        emptyList(),
        emptyList(),
        expectedPreimage,
        clearScope = true,
        permit = null,
    )
}

enum class AuthScopeDeliveryState {
    READY,
    RECEIVED_PENDING,
    NEEDS_RESTART,
    NEEDS_ADAPTER,
    CONFLICT,
    APPLIED,
    REVOKED,
    PAUSED_BUDGET,
    REPAIR_REQUIRED,
    FAILED,
}

/** Non-secret projection for UI and verification; never exposes cookie/token values or raw account strings. */
data class AuthScopeConflictOption(
    val recordId: String,
    val actorId: String,
    val kind: AuthRecordKind,
    val recordedAtMillis: Long,
    val accountKnown: Boolean,
)

data class AuthScopeRuntimeProjection(
    val sourceId: Long,
    val opaqueScopeId: String,
    val deliveryState: AuthScopeDeliveryState,
    val supportsHotApply: Boolean,
    val appliedHeadId: String? = null,
    val conflictOptions: List<AuthScopeConflictOption> = emptyList(),
    val lastError: String? = null,
)

sealed interface AuthConflictChoice {
    data object KeepLocal : AuthConflictChoice
    data class UseRemote(val recordId: String) : AuthConflictChoice
}

sealed interface SourceLogoutEnqueueResult {
    data class Queued(val recordId: String) : SourceLogoutEnqueueResult
    data object Stale : SourceLogoutEnqueueResult
    data object StorageFailure : SourceLogoutEnqueueResult
}

class AuthSourceSessionExchangePort(
    private val store: AuthSessionStore,
    private val platformAdapter: SourceSessionPlatformAdapter,
    private val aeadEngine: SyncAeadEngine = SyncAeadEngineFactory.create(),
    private val clock: () -> Long = System::currentTimeMillis,
    private val processSessionId: String = UUID.randomUUID().toString(),
) : SourceSessionExchangePort {

    private val runMutex = Mutex()
    private var activeContext: SourceSessionExchangeContext? = null
    private val cachedReceive = mutableMapOf<String, AuthGitReceiveResult>()
    private var readRound = AuthGitReadRound()
    private val readCursors = mutableMapOf<String, AuthGitReadCursor>()
    private val mutableScopeStates = MutableStateFlow<Map<Long, AuthScopeRuntimeProjection>>(emptyMap())
    val scopeStates: StateFlow<Map<Long, AuthScopeRuntimeProjection>> = mutableScopeStates.asStateFlow()

    // Non-secret digests per opaqueScopeId to suppress duplicate writes and remote-apply reverse uploads.
    private val syncedMaterialDigests = mutableMapOf<String, String>()
    private val activeEpochs = mutableMapOf<String, String>()

    private class LogoutConfirmation(
        val ticket: SourceSessionLogoutTicket,
        val context: SourceSessionExchangeContext,
        val binding: AuthLocalLogoutBinding,
        val lease: SourceSessionExchangeLease,
    )
    private val logoutConfirmations = java.util.concurrent.ConcurrentHashMap<String, LogoutConfirmation>()

    suspend fun prepareSourceLogout(
        context: SourceSessionExchangeContext,
        candidate: SourceSessionExchangeCandidate,
        lease: SourceSessionExchangeLease,
    ): SourceSessionLogoutTicket? = runMutex.withLock {
        logoutConfirmations.entries.removeAll { it.value.ticket.expiresAtMillis <= clock() }
        if (context.material.descriptor.protection !is mihon.domain.sync.crypto.SyncSpaceProtection.Password ||
            candidate.cookieContract == null || logoutConfirmations.size >= 32 || !canUseCandidate(candidate) ||
            !lease.canTransfer(SourceSessionDirection.PUBLISH)
        ) {
            return@withLock null
        }
        val capture = platformAdapter.capture(candidate) ?: return@withLock null
        if (capture.cookies.isEmpty() || capture.extraMaterials.isNotEmpty() ||
            capture.explicitDelete
        ) {
            return@withLock null
        }
        val descriptor = context.material.descriptor
        val key = platformAdapter.canonicalScopeKey(candidate)
        val opaque = AuthSessionCryptoCodec.opaqueScopeId(
            AuthSessionCryptoCodec.deriveSubkeys(context.material).namingKey,
            key,
        )
        val scope = store.scope(descriptor.spaceId, descriptor.generation, opaque)
        if (scope?.status?.paused == true) return@withLock null
        val digest = captureDigestHex(capture)
        val matches = store.localLogoutBindings(context.material, opaque, context.actorId)
            .filter {
                it.record.loginEpoch !in scope?.causalState?.revokedEpochs.orEmpty() &&
                    materialsDigestHex(it.record.materials) == digest
            }
        if (matches.map { it.record.loginEpoch }.distinct().size != 1) return@withLock null
        val binding = matches.firstOrNull() ?: return@withLock null
        if (!lease.canTransfer(SourceSessionDirection.PUBLISH) || !canUseCandidate(candidate) ||
            !platformAdapter.isLocalGenerationCurrent(candidate, capture.localOperationGeneration)
        ) {
            return@withLock null
        }
        val now = clock()
        val ticket = SourceSessionLogoutTicket(
            UUID.randomUUID().toString(), descriptor.spaceId, descriptor.generation,
            key, candidate.scope.source, candidate.catalogRevision, binding.record.recordId, binding.record.loginEpoch,
            digest, capture.localOperationGeneration, now, now + 120_000L,
        )
        logoutConfirmations[ticket.id] = LogoutConfirmation(ticket, context, binding, lease)
        ticket
    }

    suspend fun cancelSourceLogout(ticket: SourceSessionLogoutTicket) = runMutex.withLock {
        if (logoutConfirmations[ticket.id]?.ticket === ticket) logoutConfirmations.remove(ticket.id)
    }

    suspend fun sourceLogoutStillAllowed(
        candidate: SourceSessionExchangeCandidate,
        ticket: SourceSessionLogoutTicket,
    ): Boolean {
        val confirmation = logoutConfirmations[ticket.id] ?: return false
        return confirmation.ticket === ticket && ticket.expiresAtMillis > clock() &&
            confirmation.lease.canTransfer(SourceSessionDirection.PUBLISH) && canUseCandidate(candidate) &&
            ticket.registrationId == candidate.catalogRevision && ticket.source == candidate.scope.source
    }

    suspend fun enqueueSourceLogout(
        context: SourceSessionExchangeContext,
        candidate: SourceSessionExchangeCandidate,
        proof: SourceSessionLogoutProof,
    ): SourceLogoutEnqueueResult = runMutex.withLock {
        val ticket = proof.ticket
        val descriptor = context.material.descriptor
        if (!canUseCandidate(candidate) || descriptor.spaceId != ticket.spaceId ||
            descriptor.generation != ticket.generation ||
            ticket.canonicalScopeKey != platformAdapter.canonicalScopeKey(candidate) ||
            ticket.source != candidate.scope.source ||
            ticket.registrationId != candidate.catalogRevision
        ) {
            return@withLock SourceLogoutEnqueueResult.Stale
        }
        val opaque = AuthSessionCryptoCodec.opaqueScopeId(
            AuthSessionCryptoCodec.deriveSubkeys(context.material).namingKey,
            ticket.canonicalScopeKey,
        )
        val recordId = "logout-${ticket.id}"
        val existing = store.outboxRecord(descriptor.spaceId, descriptor.generation, opaque, recordId)
        if (existing != null && existing.kind == AuthRecordKind.REVOKE) {
            val stored = AuthSessionCryptoCodec.decrypt(
                aeadEngine,
                context.material,
                AuthSessionCryptoCodec.decodeWireEnvelope(existing.wireEnvelope),
            )
            if (stored.parentRefs != listOf(ticket.recordId) || stored.revokedEpochs != setOf(ticket.loginEpoch) ||
                stored.actorId != context.actorId
            ) {
                return@withLock SourceLogoutEnqueueResult.Stale
            }
            platformAdapter.acknowledgeLogout(candidate, proof)
            logoutConfirmations.remove(ticket.id)
            return@withLock SourceLogoutEnqueueResult.Queued(recordId)
        }
        val confirmation = logoutConfirmations[ticket.id] ?: return@withLock SourceLogoutEnqueueResult.Stale
        if (confirmation.ticket !== ticket || confirmation.context.actorId != context.actorId ||
            confirmation.context.repository != context.repository ||
            confirmation.context.material.descriptor != descriptor ||
            ticket.expiresAtMillis <= clock() || proof.completedAtMillis !in ticket.issuedAtMillis..clock() ||
            proof.verifiedCookieKeys != candidate.cookieContract?.cookieKeys ||
            !confirmation.lease.canTransfer(SourceSessionDirection.PUBLISH) || !canUseCandidate(candidate) ||
            !platformAdapter.isLocalGenerationCurrent(candidate, proof.localOperationGeneration)
        ) {
            return@withLock SourceLogoutEnqueueResult.Stale
        }
        val capture = platformAdapter.capture(candidate) ?: return@withLock SourceLogoutEnqueueResult.Stale
        if (capture.logoutProof !== proof || capture.cookies.isNotEmpty() || capture.extraMaterials.isNotEmpty() ||
            capture.localOperationGeneration != proof.localOperationGeneration
        ) {
            return@withLock SourceLogoutEnqueueResult.Stale
        }
        val scope = store.scope(descriptor.spaceId, descriptor.generation, opaque)
        if (scope?.status?.paused == true || !confirmation.lease.canTransfer(SourceSessionDirection.PUBLISH) ||
            !canUseCandidate(candidate) ||
            !platformAdapter.isLocalGenerationCurrent(candidate, proof.localOperationGeneration)
        ) {
            return@withLock SourceLogoutEnqueueResult.Stale
        }
        val causal = scope?.causalState ?: AuthScopeCausalState()
        val record = AuthSessionRecord(
            recordId = recordId, opaqueScopeId = opaque, scopeId = ticket.canonicalScopeKey,
            adapterId = candidate.scope.adapter.id, adapterVersion = candidate.scope.adapter.version,
            accountIdentity = SourceSessionAccountIdentity.Unknown, loginEpoch = "", actorId = context.actorId,
            seq = (causal.actorWatermarks[context.actorId] ?: 0L) + 1L,
            // A source-local sign-out is narrower than the separate whole-scope user command.
            parentRefs = listOf(
                ticket.recordId,
            ),
            kind = AuthRecordKind.REVOKE, revokedEpochs = setOf(ticket.loginEpoch),
            revocationWatermark = causal.scopeRevocationWatermark + 1L,
            recordedAtMillis = clock(),
            materials = emptyList(),
        )
        try {
            store.enqueueBoundLogout(context.material, record, confirmation.binding)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            updateProjection(
                candidate.scope.source.sourceId,
                opaque,
                AuthScopeDeliveryState.FAILED,
                lastError = "site signed out; sign-out record is not yet stored",
            )
            return@withLock SourceLogoutEnqueueResult.StorageFailure
        }
        platformAdapter.acknowledgeLogout(candidate, proof)
        logoutConfirmations.remove(ticket.id)
        updateProjection(
            candidate.scope.source.sourceId,
            opaque,
            AuthScopeDeliveryState.RECEIVED_PENDING,
            lastError = "site signed out; sign-out is queued for synchronization",
        )
        SourceLogoutEnqueueResult.Queued(recordId)
    }

    override fun canonicalScopeKey(candidate: SourceSessionExchangeCandidate): String =
        platformAdapter.canonicalScopeKey(candidate)

    override fun candidates(spaceId: String, generation: Long): List<SourceSessionExchangeCandidate> =
        platformAdapter.candidates(spaceId, generation)

    override fun localCookieChanges(
        authorizationVersion: () -> String,
    ): Flow<Map<String, LocalCookieChange>> = platformAdapter.localCookieChanges(authorizationVersion)

    override fun localCookieCatalogVersion(): String = platformAdapter.localCookieCatalogVersion()

    override suspend fun hasQueuedPublish(
        material: SyncSpaceMaterial,
        candidate: SourceSessionExchangeCandidate,
        actorId: String,
    ): Boolean {
        if (!canUseCandidate(candidate)) return false
        val space = material.descriptor.spaceId
        val generation = material.descriptor.generation
        val namingKey = AuthSessionCryptoCodec.deriveSubkeys(material).namingKey
        val opaque = AuthSessionCryptoCodec.opaqueScopeId(namingKey, platformAdapter.canonicalScopeKey(candidate))
        val scope = store.scope(space, generation, opaque) ?: return false
        if (scope.status.paused) return false
        val sessions = if (scope.status == AuthScopeCausalStatus.CONFLICT_PENDING_USER) {
            emptySet()
        } else {
            scope.causalState.heads.values.filter {
                it.kind == AuthRecordKind.SESSION && it.loginEpoch !in scope.causalState.revokedEpochs
            }.mapTo(mutableSetOf()) { it.recordId }
        }
        return store.hasQueuedPublishForScope(space, generation, opaque, actorId, sessions)
    }

    override suspend fun withExecutionContext(
        context: SourceSessionExchangeContext?,
        block: suspend () -> Unit,
    ) {
        runMutex.withLock {
            activeContext = context
            readRound = AuthGitReadRound()
            cachedReceive.clear()
            try {
                if (context != null) {
                    store.discardStaleEphemeralOutbox(
                        context.material.descriptor.spaceId,
                        context.material.descriptor.generation,
                        processSessionId,
                    )
                }
                block()
            } finally {
                cachedReceive.clear()
                activeContext = null
            }
        }
    }

    override suspend fun reconcile(
        candidate: SourceSessionExchangeCandidate,
        stamp: SourceSessionPolicyStamp,
    ): Boolean = reconcileWithLease(candidate, null)

    override suspend fun reconcile(
        candidate: SourceSessionExchangeCandidate,
        stamp: SourceSessionPolicyStamp,
        ingressLease: SourceSessionExchangeLease,
    ): Boolean = reconcileWithLease(candidate, ingressLease)

    private suspend fun reconcileWithLease(
        candidate: SourceSessionExchangeCandidate,
        ingressLease: SourceSessionExchangeLease?,
    ): Boolean {
        if (!canUseCandidate(candidate)) return false
        if (ingressLease != null && !ingressLease.canTransfer(SourceSessionDirection.APPLY)) return false
        val ctx = activeContext ?: return false
        val spaceId = ctx.material.descriptor.spaceId
        val generation = ctx.material.descriptor.generation
        val subkeys = AuthSessionCryptoCodec.deriveSubkeys(ctx.material)
        val scopeKey = platformAdapter.canonicalScopeKey(candidate)
        val opaqueScopeId = AuthSessionCryptoCodec.opaqueScopeId(subkeys.namingKey, scopeKey)
        val sourceId = candidate.scope.source.sourceId
        val localCapture = if (ingressLease != null) platformAdapter.capture(candidate) else null
        if (ingressLease != null && !ingressLease.canTransfer(SourceSessionDirection.APPLY)) return false

        val persisted = store.scope(spaceId, generation, opaqueScopeId)
        if (reportPausedScope(sourceId, opaqueScopeId, persisted?.status)) return false
        ensureHydratedFromStore(ctx.material, persisted)

        val received = cachedReceive[opaqueScopeId] ?: run {
            val snapshot = ctx.transport.readSnapshot(ctx.repository, spaceId, generation).getOrElse { failure ->
                if ((failure as? Exception)?.syncProblem() == SyncRunProblem.NETWORK) {
                    ctx.reportTransientFailure(scopeKey)
                }
                updateProjection(
                    sourceId,
                    opaqueScopeId,
                    AuthScopeDeliveryState.FAILED,
                    lastError = "remote snapshot unavailable",
                )
                return false
            }
            val channel = AuthGitChannel(ctx.transport, aeadEngine)
            channel.receive(
                ctx.repository,
                ctx.material,
                snapshot,
                setOf(opaqueScopeId),
                round = readRound,
                cursor = readCursors.getOrPut("${ctx.repository.fullName}:$spaceId:$generation") {
                    AuthGitReadCursor()
                },
                isKnownBlob = { opaque, id, oid -> store.knowsBlob(spaceId, generation, opaque, id, oid) },
            )
                .also { cachedReceive[opaqueScopeId] = it }
        }
        if (!canUseCandidate(candidate) ||
            (ingressLease != null && !ingressLease.canTransfer(SourceSessionDirection.APPLY)) ||
            (
                localCapture != null &&
                    !platformAdapter.isLocalGenerationCurrent(candidate, localCapture.localOperationGeneration)
                )
        ) {
            return false
        }
        if (opaqueScopeId in received.pausedScopeIds) {
            updateProjection(
                sourceId,
                opaqueScopeId,
                AuthScopeDeliveryState.PAUSED_BUDGET,
                lastError = "remote auth scope exceeds causal budget",
            )
            return false
        }
        try {
            val remote = received.index?.scopes?.get(opaqueScopeId)
            if (remote != null) {
                val merged = store.mergeRemoteEvidence(
                    spaceId,
                    generation,
                    opaqueScopeId,
                    AuthScopeCausalState(
                        parentRefsByRecord = remote.parentRefsByRecord,
                        seenRecordEpochs = remote.recordEpochs,
                        revokedEpochs = remote.revokedEpochs.toSet(),
                        revokedParentIds = remote.revokedParentIds,
                        actorWatermarks = remote.actorWatermarks,
                        scopeRevocationWatermark = remote.scopeRevocationWatermark,
                    ),
                )
                if (reportPausedScope(sourceId, opaqueScopeId, merged.status)) return false
            }
            for (item in received.records.filter { it.opaqueScopeId == opaqueScopeId }) {
                if (!canUseCandidate(candidate)) return false
                if (ingressLease != null && !ingressLease.canTransfer(SourceSessionDirection.APPLY)) return false
                val ingested = store.ingestInbox(
                    ctx.material,
                    item.wireEnvelope,
                    localGuardHmac = localCapture?.let { localGuardHmac(ctx.material, opaqueScopeId, it) },
                )
                if (reportPausedScope(sourceId, opaqueScopeId, ingested.scope.status)) return false
                readCursors["${ctx.repository.fullName}:$spaceId:$generation"]?.acknowledge(
                    received.indexOid,
                    listOf(item),
                )
            }
        } catch (error: SyncCryptoException) {
            updateProjection(
                sourceId,
                opaqueScopeId,
                AuthScopeDeliveryState.FAILED,
                lastError = "remote auth causal proof invalid",
            )
            return false
        }
        if (received.budgetExhausted) {
            updateProjection(
                sourceId,
                opaqueScopeId,
                AuthScopeDeliveryState.PAUSED_BUDGET,
                lastError = "auth round budget reached; next run continues",
            )
            return false
        }
        if (received.index == null) {
            if (received.isolatedErrors.isNotEmpty()) {
                updateProjection(
                    sourceId,
                    opaqueScopeId,
                    AuthScopeDeliveryState.FAILED,
                    lastError = "remote auth index unavailable",
                )
                return false
            }
        }
        return true
    }

    override suspend fun exchange(
        candidate: SourceSessionExchangeCandidate,
        lease: SourceSessionExchangeLease,
    ) {
        if (!canUseCandidate(candidate)) return
        val ctx = activeContext ?: return
        val material = ctx.material
        val spaceId = material.descriptor.spaceId
        val generation = material.descriptor.generation
        val subkeys = AuthSessionCryptoCodec.deriveSubkeys(material)
        val scopeKey = platformAdapter.canonicalScopeKey(candidate)
        val opaqueScopeId = AuthSessionCryptoCodec.opaqueScopeId(subkeys.namingKey, scopeKey)
        val sourceId = candidate.scope.source.sourceId

        val queuedForScope = if (lease.canTransfer(SourceSessionDirection.PUBLISH)) {
            store.queuedOutboxForScope(spaceId, generation, opaqueScopeId)
        } else {
            emptyList()
        }
        if (queuedForScope.isNotEmpty()) {
            val pending = queuedForScope.filter { it.kind == AuthRecordKind.REVOKE }
            if (pending.isNotEmpty()) {
                val currentScope = store.scope(spaceId, generation, opaqueScopeId) ?: return
                if (reportPausedScope(sourceId, opaqueScopeId, currentScope.status)) return
                if (!lease.canTransfer(SourceSessionDirection.PUBLISH) || !canUseCandidate(candidate)) return
                val records = pending.map { entry ->
                    val record = AuthSessionCryptoCodec.decrypt(
                        aeadEngine,
                        material,
                        AuthSessionCryptoCodec.decodeWireEnvelope(entry.wireEnvelope),
                    )
                    AuthGitPublishRecord(
                        record,
                        entry.wireEnvelope,
                        // Only the durable Revoke is authorized for this retry. The channel
                        // merges its own authenticated body into the existing remote index.
                        AuthRemoteScopeIndex(adapterVersion = candidate.scope.adapter.version),
                    )
                }
                val published = lease.withPublishAdmission {
                    AuthGitChannel(ctx.transport, aeadEngine).publish(ctx.repository, material, records)
                }
                if (published.status == AuthGitPublishStatus.PUBLISHED) {
                    pending.forEach {
                        store.markOutboxStatus(
                            spaceId,
                            generation,
                            opaqueScopeId,
                            it.recordId,
                            AuthOutboxStatus.PUBLISHED,
                        )
                    }
                    activeEpochs.remove(opaqueScopeId)
                    syncedMaterialDigests[opaqueScopeId] = EMPTY_DIGEST
                    updateProjection(sourceId, opaqueScopeId, AuthScopeDeliveryState.REVOKED)
                } else {
                    updateProjection(
                        sourceId,
                        opaqueScopeId,
                        AuthScopeDeliveryState.FAILED,
                        lastError = published.error ?: "sign-out remains queued",
                    )
                }
                return
            }
        }

        // Step 1: Apply pending persistent inbox entries (receive direction) before publishing local state.
        val appliedOrBlockedByInbox = processPendingInbox(
            material = material,
            candidate = candidate,
            lease = lease,
            opaqueScopeId = opaqueScopeId,
        )
        if (appliedOrBlockedByInbox) return

        // Step 2: Capture & publish local changes (publish direction) when lease still holds.
        if (!lease.canTransfer(SourceSessionDirection.PUBLISH)) return
        val capture = platformAdapter.capture(candidate) ?: run {
            if (canUseCandidate(candidate)) {
                updateProjection(sourceId, opaqueScopeId, AuthScopeDeliveryState.NEEDS_ADAPTER)
            }
            return
        }
        if (!capture.canPublish) return
        val scope = store.scope(spaceId, generation, opaqueScopeId)
        val causal = scope?.causalState ?: AuthScopeCausalState()
        if (reportPausedScope(sourceId, opaqueScopeId, causal.status)) return
        if (causal.status == AuthScopeCausalStatus.CONFLICT_PENDING_USER) {
            publishConflictProjection(sourceId, opaqueScopeId, causal)
            return
        }

        val currentDigest = captureDigestHex(capture)
        val hasLocalSession = capture.cookies.isNotEmpty() || capture.extraMaterials.isNotEmpty()
        val lastKnownDigest = syncedMaterialDigests[opaqueScopeId]

        // Suppress reverse-upload / redundant publish when local material matches last applied or published state.
        if (!capture.explicitDelete && currentDigest == lastKnownDigest) {
            return
        }
        if (!capture.explicitDelete && !hasLocalSession) {
            return
        }

        val nextSeq = (causal.actorWatermarks[ctx.actorId] ?: 0L) + 1L
        val parentRefs = (causal.heads.keys + causal.unacknowledgedRevokeIds).sorted()
        // Native absence/expiry/host clearing carries no cross-device sign-out authority.
        if (capture.explicitDelete) return
        val retry = queuedForScope.firstNotNullOfOrNull { entry ->
            if (entry.kind != AuthRecordKind.SESSION || entry.ephemeral || entry.actorId != ctx.actorId ||
                entry.recordId !in causal.activeRecordIds || entry.loginEpoch in causal.revokedEpochs
            ) {
                return@firstNotNullOfOrNull null
            }
            val previous = decryptStoredOutbox(material, entry) ?: return@firstNotNullOfOrNull null
            if (previous.scopeId == scopeKey &&
                previous.adapterId == candidate.scope.adapter.id &&
                previous.adapterVersion == candidate.scope.adapter.version &&
                previous.accountIdentity == capture.account &&
                materialsDigestHex(previous.materials) == currentDigest
            ) {
                previous to entry
            } else {
                null
            }
        }
        val record = retry?.first ?: run {
            val epoch = activeEpochs[opaqueScopeId]?.takeUnless { it in causal.revokedEpochs }
                ?: UUID.randomUUID().toString()
            val materials = capture.cookies.map { it.toAuthMaterialItem() } + capture.extraMaterials
            if (materials.isEmpty()) return
            AuthSessionRecord(
                recordId = "ses-${ctx.actorId}-$nextSeq-${UUID.randomUUID().toString().take(8)}",
                opaqueScopeId = opaqueScopeId,
                scopeId = scopeKey,
                adapterId = candidate.scope.adapter.id,
                adapterVersion = candidate.scope.adapter.version,
                accountIdentity = capture.account,
                loginEpoch = epoch,
                actorId = ctx.actorId,
                seq = nextSeq,
                parentRefs = parentRefs,
                kind = AuthRecordKind.SESSION,
                expiryPolicy = AuthExpiryPolicy.Persistent,
                recordedAtMillis = clock(),
                materials = materials,
            )
        }

        // Re-check lease and local operation generation immediately before side effects.
        if (!lease.canTransfer(SourceSessionDirection.PUBLISH)) return
        if (!platformAdapter.isLocalGenerationCurrent(candidate, capture.localOperationGeneration)) return

        val queued = retry?.second ?: try {
            store.enqueueOutbox(material, record)
        } catch (paused: AuthScopePausedException) {
            reportPausedScope(sourceId, opaqueScopeId, paused.status)
            return
        }
        val updatedScope = store.scope(spaceId, generation, opaqueScopeId)!!
        val channel = AuthGitChannel(ctx.transport, aeadEngine)
        val pubResult = channel.publishAuthorized(
            lease = lease,
            repository = ctx.repository,
            material = material,
            records = listOf(
                AuthGitPublishRecord(
                    record = record,
                    wireEnvelope = queued.wireEnvelope,
                    scopeIndex = updatedScope.causalState.toRemoteIndex(candidate.scope.adapter.version),
                ),
            ),
        ) {
            platformAdapter.isLocalGenerationCurrent(candidate, capture.localOperationGeneration)
        }
        if (pubResult.status == AuthGitPublishStatus.PUBLISHED) {
            store.markOutboxStatus(spaceId, generation, opaqueScopeId, record.recordId, AuthOutboxStatus.PUBLISHED)
            if (record.kind == AuthRecordKind.REVOKE) {
                activeEpochs.remove(opaqueScopeId)
                syncedMaterialDigests[opaqueScopeId] = EMPTY_DIGEST
                updateProjection(sourceId, opaqueScopeId, AuthScopeDeliveryState.REVOKED, record.recordId)
            } else {
                activeEpochs[opaqueScopeId] = record.loginEpoch
                syncedMaterialDigests[opaqueScopeId] = currentDigest
                updateProjection(sourceId, opaqueScopeId, AuthScopeDeliveryState.READY, record.recordId)
            }
        } else {
            updateProjection(
                sourceId,
                opaqueScopeId,
                AuthScopeDeliveryState.FAILED,
                lastError = pubResult.error ?: pubResult.status.name,
            )
        }
    }

    override suspend fun recoverLocal(
        material: SyncSpaceMaterial,
        candidate: SourceSessionExchangeCandidate,
        lease: SourceSessionExchangeLease,
    ) {
        if (!canUseCandidate(candidate)) return
        val scopeKey = platformAdapter.canonicalScopeKey(candidate)
        val opaqueScopeId = AuthSessionCryptoCodec.opaqueScopeId(
            AuthSessionCryptoCodec.deriveSubkeys(material).namingKey,
            scopeKey,
        )
        ensureHydratedFromStore(
            material,
            store.scope(material.descriptor.spaceId, material.descriptor.generation, opaqueScopeId),
        )
        processPendingInbox(material, candidate, lease, opaqueScopeId)
    }

    /**
     * Retries applying pending persistent inbox entries (e.g., on fresh Android cold-start after NeedsRestart).
     */
    suspend fun retryPendingApplies(
        material: SyncSpaceMaterial,
        candidate: SourceSessionExchangeCandidate,
    ): PlatformSessionApplyOutcome? {
        if (!canUseCandidate(candidate)) return PlatformSessionApplyOutcome.NeedsAdapter
        val spaceId = material.descriptor.spaceId
        val generation = material.descriptor.generation
        val subkeys = AuthSessionCryptoCodec.deriveSubkeys(material)
        val scopeKey = platformAdapter.canonicalScopeKey(candidate)
        val opaqueScopeId = AuthSessionCryptoCodec.opaqueScopeId(subkeys.namingKey, scopeKey)
        val sourceId = candidate.scope.source.sourceId

        val scope = store.scope(spaceId, generation, opaqueScopeId) ?: return null
        if (reportPausedScope(sourceId, opaqueScopeId, scope.status)) {
            return PlatformSessionApplyOutcome.Failed(scope.status.name)
        }
        if (scope.status == AuthScopeCausalStatus.CONFLICT_PENDING_USER) {
            publishConflictProjection(sourceId, opaqueScopeId, scope.causalState)
            return PlatformSessionApplyOutcome.LocalNewerOrConflict
        }
        val pending = store.pendingPersistentInbox(spaceId, generation, opaqueScopeId)
            .lastOrNull { it.recordId in scope.causalState.activeRecordIds }
            ?: return null

        val decrypted = store.decryptInboxEntry(material, pending)
        if (decrypted.kind == AuthRecordKind.SESSION && decrypted.loginEpoch in scope.causalState.revokedEpochs) {
            store.recordApplyOutcome(spaceId, generation, opaqueScopeId, pending.recordId, AuthInboxStatus.REJECTED)
            return PlatformSessionApplyOutcome.Failed("revoked epoch")
        }
        val preimage = platformAdapter.capture(candidate)?.let(::PlatformSessionApplyPreimage)
            ?: return PlatformSessionApplyOutcome.NeedsAdapter
        return applyDecryptedRecord(
            material = material,
            candidate = candidate,
            opaqueScopeId = opaqueScopeId,
            record = decrypted,
            expectedPreimage = preimage,
            resolvedKeepingHeadId = null,
        )
    }

    /**
     * Resolves a pending conflict explicitly by user choice (whole session group; never splices accounts).
     */
    suspend fun resolveConflict(
        material: SyncSpaceMaterial,
        repository: SyncRepository,
        transport: GitHubSyncTransport,
        actorId: String,
        candidate: SourceSessionExchangeCandidate,
        choice: AuthConflictChoice,
        lease: SourceSessionExchangeLease? = null,
    ): PlatformSessionApplyOutcome {
        if (!canUseCandidate(candidate)) return PlatformSessionApplyOutcome.NeedsAdapter
        val spaceId = material.descriptor.spaceId
        val generation = material.descriptor.generation
        val subkeys = AuthSessionCryptoCodec.deriveSubkeys(material)
        val scopeKey = platformAdapter.canonicalScopeKey(candidate)
        val opaqueScopeId = AuthSessionCryptoCodec.opaqueScopeId(subkeys.namingKey, scopeKey)
        val sourceId = candidate.scope.source.sourceId

        val scope = store.scope(spaceId, generation, opaqueScopeId)
            ?: return PlatformSessionApplyOutcome.Failed("scope not found")
        if (reportPausedScope(sourceId, opaqueScopeId, scope.status)) {
            return PlatformSessionApplyOutcome.Failed(scope.status.name)
        }

        return when (choice) {
            is AuthConflictChoice.UseRemote -> {
                if (choice.recordId !in scope.causalState.activeRecordIds) {
                    return PlatformSessionApplyOutcome.LocalNewerOrConflict
                }
                val entry = store.inboxForScope(spaceId, generation, opaqueScopeId)
                    .firstOrNull { it.recordId == choice.recordId }
                    ?: return PlatformSessionApplyOutcome.Failed("selected remote record missing")
                val record = store.decryptInboxEntry(material, entry)
                if (lease?.canTransfer(SourceSessionDirection.APPLY) == false) {
                    return PlatformSessionApplyOutcome.LocalNewerOrConflict
                }
                val capture = platformAdapter.capture(candidate)
                    ?: return PlatformSessionApplyOutcome.LocalNewerOrConflict
                val preimage = PlatformSessionApplyPreimage(capture)
                if (!platformAdapter.isLocalGenerationCurrent(candidate, preimage.localOperationGeneration)) {
                    return PlatformSessionApplyOutcome.LocalNewerOrConflict
                }
                val outcome = applyDecryptedRecord(
                    material = material,
                    candidate = candidate,
                    opaqueScopeId = opaqueScopeId,
                    record = record,
                    expectedPreimage = preimage,
                    resolvedKeepingHeadId = choice.recordId,
                    lease = lease,
                )
                if (outcome is PlatformSessionApplyOutcome.Applied) {
                    // Mark competing inbox heads superseded so conflict is cleanly settled.
                    store.inboxForScope(spaceId, generation, opaqueScopeId)
                        .filter { it.recordId != choice.recordId && it.status == AuthInboxStatus.CONFLICT }
                        .forEach { other ->
                            store.recordApplyOutcome(
                                spaceId,
                                generation,
                                opaqueScopeId,
                                other.recordId,
                                AuthInboxStatus.SUPERSEDED,
                            )
                        }
                }
                outcome
            }
            AuthConflictChoice.KeepLocal -> {
                if (lease?.canTransfer(SourceSessionDirection.PUBLISH) == false) {
                    return PlatformSessionApplyOutcome.LocalNewerOrConflict
                }
                val capture = platformAdapter.capture(candidate)
                    ?: return PlatformSessionApplyOutcome.Failed("local session unavailable")
                if (!capture.canPublish) return PlatformSessionApplyOutcome.Failed("local session unavailable")
                val causal = scope.causalState
                val nextSeq = (causal.actorWatermarks[actorId] ?: 0L) + 1L
                val parentRefs = (causal.heads.keys + causal.unacknowledgedRevokeIds).sorted()
                val epoch = activeEpochs[opaqueScopeId]?.takeUnless { it in causal.revokedEpochs }
                    ?: UUID.randomUUID().toString()
                val materials = capture.cookies.map { it.toAuthMaterialItem() } + capture.extraMaterials
                val record = AuthSessionRecord(
                    recordId = "res-$actorId-$nextSeq-${UUID.randomUUID().toString().take(8)}",
                    opaqueScopeId = opaqueScopeId,
                    scopeId = scopeKey,
                    adapterId = candidate.scope.adapter.id,
                    adapterVersion = candidate.scope.adapter.version,
                    accountIdentity = capture.account,
                    loginEpoch = epoch,
                    actorId = actorId,
                    seq = nextSeq,
                    parentRefs = parentRefs,
                    kind = AuthRecordKind.SESSION,
                    expiryPolicy = AuthExpiryPolicy.Persistent,
                    recordedAtMillis = clock(),
                    materials = materials,
                )
                if (lease?.canTransfer(SourceSessionDirection.PUBLISH) == false ||
                    !platformAdapter.isLocalGenerationCurrent(candidate, capture.localOperationGeneration)
                ) {
                    return PlatformSessionApplyOutcome.LocalNewerOrConflict
                }
                val queued = try {
                    store.enqueueOutbox(material, record)
                } catch (paused: AuthScopePausedException) {
                    reportPausedScope(sourceId, opaqueScopeId, paused.status)
                    return PlatformSessionApplyOutcome.Failed(paused.status.name)
                }
                val updatedScope = store.scope(spaceId, generation, opaqueScopeId)!!
                if (lease?.canTransfer(SourceSessionDirection.PUBLISH) == false) {
                    return PlatformSessionApplyOutcome.LocalNewerOrConflict
                }
                val channel = AuthGitChannel(transport, aeadEngine)
                val pub = channel.publishAuthorized(
                    lease = lease,
                    repository = repository,
                    material = material,
                    records = listOf(
                        AuthGitPublishRecord(
                            record = record,
                            wireEnvelope = queued.wireEnvelope,
                            scopeIndex = updatedScope.causalState.toRemoteIndex(candidate.scope.adapter.version),
                        ),
                    ),
                ) {
                    platformAdapter.isLocalGenerationCurrent(candidate, capture.localOperationGeneration)
                }
                if (pub.status == AuthGitPublishStatus.PUBLISHED) {
                    store.markOutboxStatus(
                        spaceId,
                        generation,
                        opaqueScopeId,
                        record.recordId,
                        AuthOutboxStatus.PUBLISHED,
                    )
                    store.inboxForScope(spaceId, generation, opaqueScopeId)
                        .filter { it.status == AuthInboxStatus.CONFLICT }
                        .forEach { other ->
                            store.recordApplyOutcome(
                                spaceId,
                                generation,
                                opaqueScopeId,
                                other.recordId,
                                AuthInboxStatus.SUPERSEDED,
                            )
                        }
                    activeEpochs[opaqueScopeId] = epoch
                    syncedMaterialDigests[opaqueScopeId] = captureDigestHex(capture)
                    updateProjection(sourceId, opaqueScopeId, AuthScopeDeliveryState.APPLIED, record.recordId)
                    PlatformSessionApplyOutcome.Applied(record.recordId, capture.localOperationGeneration)
                } else {
                    PlatformSessionApplyOutcome.Failed(pub.error ?: pub.status.name)
                }
            }
        }
    }

    /**
     * Explicit "sign out this source on synced devices": clears local platform session, advances revocation watermark,
     * and publishes an authenticated REVOKE record so peers clear and offline old sessions cannot resurrect.
     */
    suspend fun revokeScopeAcrossDevices(
        material: SyncSpaceMaterial,
        repository: SyncRepository,
        transport: GitHubSyncTransport,
        actorId: String,
        candidate: SourceSessionExchangeCandidate,
    ): AuthGitPublishResult {
        if (!canUseCandidate(candidate)) {
            return AuthGitPublishResult(AuthGitPublishStatus.FAILED, error = "source session capability unavailable")
        }
        val spaceId = material.descriptor.spaceId
        val generation = material.descriptor.generation
        val subkeys = AuthSessionCryptoCodec.deriveSubkeys(material)
        val scopeKey = platformAdapter.canonicalScopeKey(candidate)
        val opaqueScopeId = AuthSessionCryptoCodec.opaqueScopeId(subkeys.namingKey, scopeKey)
        val sourceId = candidate.scope.source.sourceId

        val existing = store.scope(spaceId, generation, opaqueScopeId)
        val causal = existing?.causalState ?: AuthScopeCausalState()
        if (reportPausedScope(sourceId, opaqueScopeId, causal.status)) {
            return AuthGitPublishResult(AuthGitPublishStatus.BUDGET_EXCEEDED, error = causal.status.name)
        }
        val epochsToRevoke = buildSet {
            activeEpochs[opaqueScopeId]?.let { if (it.isNotBlank()) add(it) }
            causal.heads.values.forEach { if (it.loginEpoch.isNotBlank()) add(it.loginEpoch) }
            causal.seenRecordEpochs.values.forEach { if (it.isNotBlank()) add(it) }
            if (isEmpty()) add("scope-revoke-${UUID.randomUUID()}")
        }
        val nextSeq = (causal.actorWatermarks[actorId] ?: 0L) + 1L
        val parentRefs = (causal.heads.keys + causal.unacknowledgedRevokeIds).sorted()
        val revokeRecord = AuthSessionRecord(
            recordId = "rev-$actorId-$nextSeq-${UUID.randomUUID().toString().take(8)}",
            opaqueScopeId = opaqueScopeId,
            scopeId = scopeKey,
            adapterId = candidate.scope.adapter.id,
            adapterVersion = candidate.scope.adapter.version,
            accountIdentity = SourceSessionAccountIdentity.Unknown,
            loginEpoch = "",
            actorId = actorId,
            seq = nextSeq,
            parentRefs = parentRefs,
            kind = AuthRecordKind.REVOKE,
            revokedEpochs = epochsToRevoke,
            revocationWatermark = causal.scopeRevocationWatermark + 1L,
            expiryPolicy = AuthExpiryPolicy.Persistent,
            recordedAtMillis = clock(),
            materials = emptyList(),
        )
        val queued = try {
            store.enqueueOutbox(material, revokeRecord)
        } catch (paused: AuthScopePausedException) {
            reportPausedScope(sourceId, opaqueScopeId, paused.status)
            return AuthGitPublishResult(AuthGitPublishStatus.BUDGET_EXCEEDED, error = paused.status.name)
        }
        val preimage = platformAdapter.capture(candidate)?.let(::PlatformSessionApplyPreimage)
        if (preimage != null) {
            platformAdapter.clearLocallyRevokedGroup(candidate, preimage)
        }
        val updatedScope = store.scope(spaceId, generation, opaqueScopeId)!!
        val channel = AuthGitChannel(transport, aeadEngine)
        val pub = channel.publish(
            repository = repository,
            material = material,
            records = listOf(
                AuthGitPublishRecord(
                    record = revokeRecord,
                    wireEnvelope = queued.wireEnvelope,
                    scopeIndex = updatedScope.causalState.toRemoteIndex(candidate.scope.adapter.version),
                ),
            ),
        )
        if (pub.status == AuthGitPublishStatus.PUBLISHED) {
            store.markOutboxStatus(
                spaceId,
                generation,
                opaqueScopeId,
                revokeRecord.recordId,
                AuthOutboxStatus.PUBLISHED,
            )
            activeEpochs.remove(opaqueScopeId)
            syncedMaterialDigests[opaqueScopeId] = EMPTY_DIGEST
            updateProjection(sourceId, opaqueScopeId, AuthScopeDeliveryState.REVOKED, revokeRecord.recordId)
        }
        return pub
    }

    private suspend fun processPendingInbox(
        material: SyncSpaceMaterial,
        candidate: SourceSessionExchangeCandidate,
        lease: SourceSessionExchangeLease,
        opaqueScopeId: String,
    ): Boolean {
        val spaceId = material.descriptor.spaceId
        val generation = material.descriptor.generation
        val sourceId = candidate.scope.source.sourceId

        val scope = store.scope(spaceId, generation, opaqueScopeId) ?: return false
        val causal = scope.causalState
        if (reportPausedScope(sourceId, opaqueScopeId, causal.status)) return true
        if (causal.status == AuthScopeCausalStatus.CONFLICT_PENDING_USER) {
            publishConflictProjection(sourceId, opaqueScopeId, causal)
            return true
        }
        val active = causal.activeRecordIds
        val latestEntry = store.pendingPersistentInbox(spaceId, generation, opaqueScopeId)
            .lastOrNull { it.recordId in active && it.recordId != scope.appliedHeadId }
            ?: return false
        val record = store.decryptInboxEntry(material, latestEntry)

        // Check existing local session identity before applying a SESSION record (never silently overwrite).
        if (!lease.canTransfer(SourceSessionDirection.APPLY)) return true
        val localCapture = platformAdapter.capture(candidate) ?: run {
            updateProjection(sourceId, opaqueScopeId, AuthScopeDeliveryState.NEEDS_ADAPTER)
            return true
        }
        val preimage = PlatformSessionApplyPreimage(localCapture)
        if (!lease.canTransfer(SourceSessionDirection.APPLY)) return true
        val localHasSession = localCapture.cookies.isNotEmpty() || localCapture.extraMaterials.isNotEmpty()
        val localDigest = captureDigestHex(localCapture)
        val guard = latestEntry.localGuardHmac
        val previousDigest = syncedMaterialDigests[opaqueScopeId]
        val publishedEpoch = if (record.kind == AuthRecordKind.REVOKE && localHasSession) {
            val published = store.publishedOutboxForEpochs(spaceId, generation, opaqueScopeId, record.revokedEpochs)
            if (published.size > 256) {
                null
            } else {
                published.firstNotNullOfOrNull { entry ->
                    val sent = runCatching {
                        AuthSessionCryptoCodec.decrypt(
                            aeadEngine,
                            material,
                            AuthSessionCryptoCodec.decodeWireEnvelope(entry.wireEnvelope),
                        )
                    }.getOrNull()
                    sent?.loginEpoch?.takeIf {
                        sent.kind == AuthRecordKind.SESSION && materialsDigestHex(sent.materials) == localDigest
                    }
                }
            }
        } else {
            null
        }
        val guardMatches = guard != null && guard == localGuardHmac(material, opaqueScopeId, localCapture)
        val legacyKnown = guard == null &&
            ((previousDigest != null && previousDigest == localDigest) || publishedEpoch != null)
        if (!lease.canTransfer(SourceSessionDirection.APPLY)) return true
        if ((guard != null && !guardMatches) || (guard == null && localHasSession && !legacyKnown)) {
            store.recordApplyOutcome(spaceId, generation, opaqueScopeId, record.recordId, AuthInboxStatus.CONFLICT)
            updateProjection(
                sourceId,
                opaqueScopeId,
                AuthScopeDeliveryState.CONFLICT,
                conflictOptions = listOf(
                    AuthScopeConflictOption(
                        recordId = record.recordId,
                        actorId = record.actorId,
                        kind = record.kind,
                        recordedAtMillis = record.recordedAtMillis,
                        accountKnown = record.accountIdentity is SourceSessionAccountIdentity.Known,
                    ),
                ),
            )
            return true
        }

        if (record.kind == AuthRecordKind.REVOKE && localHasSession) {
            val lastKnownDigest = syncedMaterialDigests[opaqueScopeId]
            // If the user logged into a brand-new local session concurrently with a remote REVOKE,
            // surface CONFLICT instead of silently wiping the newer local login.
            val knownEpoch = activeEpochs[opaqueScopeId]
            val appliedMatches = lastKnownDigest != null && localDigest == lastKnownDigest &&
                knownEpoch != null && knownEpoch in record.revokedEpochs
            if (!appliedMatches && publishedEpoch == null) {
                store.recordApplyOutcome(
                    spaceId,
                    generation,
                    opaqueScopeId,
                    record.recordId,
                    AuthInboxStatus.CONFLICT,
                )
                updateProjection(
                    sourceId = sourceId,
                    opaqueScopeId = opaqueScopeId,
                    state = AuthScopeDeliveryState.CONFLICT,
                    conflictOptions = listOf(
                        AuthScopeConflictOption(
                            recordId = record.recordId,
                            actorId = record.actorId,
                            kind = record.kind,
                            recordedAtMillis = record.recordedAtMillis,
                            accountKnown = false,
                        ),
                    ),
                )
                return true
            }
        }

        if (record.kind == AuthRecordKind.SESSION && localHasSession) {
            val sameAccount = localCapture.account is SourceSessionAccountIdentity.Known &&
                record.accountIdentity is SourceSessionAccountIdentity.Known &&
                localCapture.account == record.accountIdentity
            val incomingDigest = materialsDigestHex(record.materials)
            if (localDigest == incomingDigest) {
                // Already matches local session exactly -> idempotent mark APPLIED, no rewrite!
                store.recordApplyOutcome(
                    spaceId,
                    generation,
                    opaqueScopeId,
                    record.recordId,
                    AuthInboxStatus.APPLIED,
                    AuthApplyReceipt(
                        recordId = record.recordId,
                        operationId = "idempotent-${record.recordId}",
                        outcome = "APPLIED",
                        localOperationGeneration = localCapture.localOperationGeneration,
                        appliedAtMillis = clock(),
                    ),
                )
                activeEpochs[opaqueScopeId] = record.loginEpoch
                syncedMaterialDigests[opaqueScopeId] = incomingDigest
                updateProjection(sourceId, opaqueScopeId, AuthScopeDeliveryState.APPLIED, record.recordId)
                return true
            }
            if (!sameAccount) {
                // A peer can change an unknown account while retaining its last known epoch.
                store.recordApplyOutcome(
                    spaceId,
                    generation,
                    opaqueScopeId,
                    record.recordId,
                    AuthInboxStatus.CONFLICT,
                )
                updateProjection(
                    sourceId = sourceId,
                    opaqueScopeId = opaqueScopeId,
                    state = AuthScopeDeliveryState.CONFLICT,
                    conflictOptions = listOf(
                        AuthScopeConflictOption(
                            recordId = record.recordId,
                            actorId = record.actorId,
                            kind = record.kind,
                            recordedAtMillis = record.recordedAtMillis,
                            accountKnown = record.accountIdentity is SourceSessionAccountIdentity.Known,
                        ),
                    ),
                )
                return true
            }
        }

        val existingAccountForLease = if (localHasSession && record.kind == AuthRecordKind.SESSION) {
            localCapture.account
        } else {
            null
        }
        if (!lease.canTransfer(SourceSessionDirection.APPLY, existingAccountForLease)) {
            return true
        }
        if (!platformAdapter.isLocalGenerationCurrent(candidate, preimage.localOperationGeneration)) {
            return true
        }

        applyDecryptedRecord(
            material = material,
            candidate = candidate,
            opaqueScopeId = opaqueScopeId,
            record = record,
            expectedPreimage = preimage,
            resolvedKeepingHeadId = null,
            lease = lease,
            existingAccountForLease = existingAccountForLease,
        )
        return true
    }

    private suspend fun applyDecryptedRecord(
        material: SyncSpaceMaterial,
        candidate: SourceSessionExchangeCandidate,
        opaqueScopeId: String,
        record: AuthSessionRecord,
        expectedPreimage: PlatformSessionApplyPreimage,
        resolvedKeepingHeadId: String?,
        lease: SourceSessionExchangeLease? = null,
        existingAccountForLease: SourceSessionAccountIdentity? = null,
    ): PlatformSessionApplyOutcome {
        if (!canUseCandidate(candidate) || record.scopeId != platformAdapter.canonicalScopeKey(candidate) ||
            record.adapterId != candidate.scope.adapter.id || record.adapterVersion != candidate.scope.adapter.version
        ) {
            return PlatformSessionApplyOutcome.NeedsAdapter
        }
        val spaceId = material.descriptor.spaceId
        val generation = material.descriptor.generation
        val sourceId = candidate.scope.source.sourceId
        val causal = store.scope(spaceId, generation, opaqueScopeId)?.causalState
            ?: return PlatformSessionApplyOutcome.LocalNewerOrConflict
        if (reportPausedScope(sourceId, opaqueScopeId, causal.status)) {
            return PlatformSessionApplyOutcome.Failed(causal.status.name)
        }
        if (record.recordId !in causal.activeRecordIds ||
            (causal.status == AuthScopeCausalStatus.CONFLICT_PENDING_USER && resolvedKeepingHeadId == null)
        ) {
            return PlatformSessionApplyOutcome.LocalNewerOrConflict
        }

        val cookies = record.materials
            .filter { it.kind == AuthMaterialKind.PERSISTENT_COOKIE }
            .map { it.toSessionCookie() }
        val extraMaterials = record.materials.filter { it.kind != AuthMaterialKind.PERSISTENT_COOKIE }

        if (lease != null && !lease.canTransfer(SourceSessionDirection.APPLY, existingAccountForLease)) {
            return PlatformSessionApplyOutcome.LocalNewerOrConflict
        }
        val clearScope = record.kind == AuthRecordKind.REVOKE
        val permit = if (lease?.allowsNativeCommit == true) {
            PlatformSessionApplyPermit(
                expectedPreimage.localOperationGeneration,
                lease,
                existingAccountForLease,
                record.accountIdentity,
            )
        } else {
            null
        }
        val outcome = platformAdapter.applyGroup(
            candidate,
            cookies,
            extraMaterials,
            expectedPreimage,
            clearScope,
            permit,
        )
        if (outcome !is PlatformSessionApplyOutcome.Applied &&
            lease?.canTransfer(SourceSessionDirection.APPLY, existingAccountForLease) == false
        ) {
            return outcome
        }

        when (outcome) {
            is PlatformSessionApplyOutcome.Applied -> {
                val receipt = AuthApplyReceipt(
                    recordId = record.recordId,
                    operationId = outcome.operationId,
                    outcome = "APPLIED",
                    localOperationGeneration = outcome.localOperationGeneration,
                    appliedAtMillis = clock(),
                )
                store.recordApplyOutcome(
                    spaceId = spaceId,
                    generation = generation,
                    opaqueScopeId = opaqueScopeId,
                    recordId = record.recordId,
                    inboxStatus = AuthInboxStatus.APPLIED,
                    receipt = receipt,
                    resolvedKeepingHeadId = resolvedKeepingHeadId,
                )
                if (record.kind == AuthRecordKind.REVOKE) {
                    activeEpochs.remove(opaqueScopeId)
                    syncedMaterialDigests[opaqueScopeId] = EMPTY_DIGEST
                    updateProjection(sourceId, opaqueScopeId, AuthScopeDeliveryState.REVOKED, record.recordId)
                } else {
                    activeEpochs[opaqueScopeId] = record.loginEpoch
                    syncedMaterialDigests[opaqueScopeId] = materialsDigestHex(record.materials)
                    updateProjection(sourceId, opaqueScopeId, AuthScopeDeliveryState.APPLIED, record.recordId)
                }
            }
            PlatformSessionApplyOutcome.NeedsRestart -> {
                store.recordApplyOutcome(
                    spaceId,
                    generation,
                    opaqueScopeId,
                    record.recordId,
                    AuthInboxStatus.NEEDS_RESTART,
                )
                updateProjection(sourceId, opaqueScopeId, AuthScopeDeliveryState.NEEDS_RESTART)
            }
            PlatformSessionApplyOutcome.NeedsAdapter -> {
                store.recordApplyOutcome(
                    spaceId,
                    generation,
                    opaqueScopeId,
                    record.recordId,
                    AuthInboxStatus.NEEDS_ADAPTER,
                )
                updateProjection(sourceId, opaqueScopeId, AuthScopeDeliveryState.NEEDS_ADAPTER)
            }
            PlatformSessionApplyOutcome.Busy -> {
                store.recordApplyOutcome(
                    spaceId,
                    generation,
                    opaqueScopeId,
                    record.recordId,
                    AuthInboxStatus.PENDING_APPLY,
                )
                updateProjection(sourceId, opaqueScopeId, AuthScopeDeliveryState.RECEIVED_PENDING)
            }
            PlatformSessionApplyOutcome.LocalNewerOrConflict -> {
                store.recordApplyOutcome(
                    spaceId,
                    generation,
                    opaqueScopeId,
                    record.recordId,
                    AuthInboxStatus.CONFLICT,
                )
                updateProjection(
                    sourceId = sourceId,
                    opaqueScopeId = opaqueScopeId,
                    state = AuthScopeDeliveryState.CONFLICT,
                    conflictOptions = listOf(
                        AuthScopeConflictOption(
                            recordId = record.recordId,
                            actorId = record.actorId,
                            kind = record.kind,
                            recordedAtMillis = record.recordedAtMillis,
                            accountKnown = record.accountIdentity is SourceSessionAccountIdentity.Known,
                        ),
                    ),
                )
            }
            PlatformSessionApplyOutcome.RepairRequired -> {
                store.recordApplyOutcome(
                    spaceId,
                    generation,
                    opaqueScopeId,
                    record.recordId,
                    AuthInboxStatus.PENDING_APPLY,
                )
                updateProjection(sourceId, opaqueScopeId, AuthScopeDeliveryState.REPAIR_REQUIRED)
            }
            is PlatformSessionApplyOutcome.Failed -> {
                store.recordApplyOutcome(
                    spaceId,
                    generation,
                    opaqueScopeId,
                    record.recordId,
                    AuthInboxStatus.PENDING_APPLY,
                )
                updateProjection(
                    sourceId,
                    opaqueScopeId,
                    AuthScopeDeliveryState.FAILED,
                    lastError = outcome.reason,
                )
            }
        }
        return outcome
    }

    private fun publishConflictProjection(
        sourceId: Long,
        opaqueScopeId: String,
        causal: AuthScopeCausalState,
    ) {
        val options = causal.heads.values.sortedBy { it.recordId }.map { head: AuthHeadSummary ->
            AuthScopeConflictOption(
                recordId = head.recordId,
                actorId = head.actorId,
                kind = head.kind,
                recordedAtMillis = head.recordedAtMillis,
                accountKnown = head.accountKnown,
            )
        }
        updateProjection(
            sourceId = sourceId,
            opaqueScopeId = opaqueScopeId,
            state = AuthScopeDeliveryState.CONFLICT,
            conflictOptions = options,
        )
    }

    private suspend fun ensureHydratedFromStore(material: SyncSpaceMaterial, scope: AuthScopeSnapshot?) {
        if (scope == null) return
        val opaqueScopeId = scope.opaqueScopeId
        if (opaqueScopeId in syncedMaterialDigests) return
        val spaceId = material.descriptor.spaceId
        val generation = material.descriptor.generation
        val head = scope.causalState.heads.values.singleOrNull()
            ?.takeIf { it.kind == AuthRecordKind.SESSION && it.loginEpoch !in scope.causalState.revokedEpochs }
        val published = head?.let {
            store.outboxRecord(spaceId, generation, opaqueScopeId, it.recordId)
                ?.takeIf { entry -> entry.status == AuthOutboxStatus.PUBLISHED && !entry.ephemeral }
                ?.let { entry -> decryptStoredOutbox(material, entry) }
        }
        val record = published ?: scope.appliedHeadId?.let { appliedId ->
            val appliedEntry = store.inboxForScope(spaceId, generation, opaqueScopeId)
                .firstOrNull { it.recordId == appliedId }
            appliedEntry?.let { runCatching { store.decryptInboxEntry(material, it) }.getOrNull() }
        } ?: return
        if (record.kind == AuthRecordKind.REVOKE) {
            syncedMaterialDigests[opaqueScopeId] = EMPTY_DIGEST
        } else {
            syncedMaterialDigests[opaqueScopeId] = materialsDigestHex(record.materials)
            if (record.loginEpoch.isNotBlank()) {
                activeEpochs[opaqueScopeId] = record.loginEpoch
            }
        }
    }

    private fun decryptStoredOutbox(material: SyncSpaceMaterial, entry: StoredAuthOutboxEntry): AuthSessionRecord? =
        runCatching {
            AuthSessionCryptoCodec.decrypt(
                aeadEngine,
                material,
                AuthSessionCryptoCodec.decodeWireEnvelope(entry.wireEnvelope),
            )
        }.getOrNull()?.takeIf {
            it.recordId == entry.recordId && it.opaqueScopeId == entry.opaqueScopeId && it.kind == entry.kind &&
                it.actorId == entry.actorId && it.seq == entry.seq && it.loginEpoch == entry.loginEpoch
        }

    private fun updateProjection(
        sourceId: Long,
        opaqueScopeId: String,
        state: AuthScopeDeliveryState,
        appliedHeadId: String? = null,
        conflictOptions: List<AuthScopeConflictOption> = emptyList(),
        lastError: String? = null,
    ) {
        val next = mutableScopeStates.value.toMutableMap()
        next[sourceId] = AuthScopeRuntimeProjection(
            sourceId = sourceId,
            opaqueScopeId = opaqueScopeId,
            deliveryState = state,
            supportsHotApply = platformAdapter.supportsHotApply(sourceId),
            appliedHeadId = appliedHeadId ?: next[sourceId]?.appliedHeadId,
            conflictOptions = conflictOptions,
            lastError = lastError,
        )
        mutableScopeStates.value = next.toMap()
    }

    private fun captureDigestHex(capture: PlatformSessionCapture): String =
        materialsDigestHex(capture.cookies.map { it.toAuthMaterialItem() } + capture.extraMaterials)

    private fun localGuardHmac(
        material: SyncSpaceMaterial,
        opaqueScopeId: String,
        capture: PlatformSessionCapture,
    ): String {
        val key = AuthSessionCryptoCodec.deriveSubkeys(material).namingKey.bytes
        val account = when (val identity = capture.account) {
            SourceSessionAccountIdentity.Unknown -> "unknown"
            is SourceSessionAccountIdentity.Known -> "known:${identity.id}"
        }
        val items = (capture.cookies.map { it.toAuthMaterialItem() } + capture.extraMaterials)
            .sortedWith(compareBy({ it.kind.name }, { it.origin.orEmpty() }, { it.domain }, { it.path }, { it.name }))
        val fields = listOf("mihon-auth-local-guard-v1", opaqueScopeId, account) + items.flatMap { item ->
            listOf(
                item.kind.name, item.origin.orEmpty(), item.domain, item.hostOnly.toString(), item.path, item.name,
                item.value, item.expiresAtMillis?.toString().orEmpty(), item.secure.toString(),
                item.httpOnly.toString(), item.sameSite,
            )
        }
        return try {
            fields.joinToString("") { "${it.length}:$it" }
                .encodeToByteArray().toByteString().hmacSha256(key.toByteString()).hex()
        } finally {
            key.fill(0)
        }
    }

    private fun canUseCandidate(candidate: SourceSessionExchangeCandidate): Boolean =
        candidate.scope.problem() == null && candidate.adapterSupported &&
            candidate.trustedSources.containsAll(candidate.scope.sharingSources) &&
            platformAdapter.isCandidateCurrent(candidate)

    private fun reportPausedScope(sourceId: Long, opaqueScopeId: String, status: AuthScopeCausalStatus?): Boolean {
        if (status?.paused != true) return false
        updateProjection(sourceId, opaqueScopeId, AuthScopeDeliveryState.PAUSED_BUDGET, lastError = status.name)
        return true
    }

    private fun materialsDigestHex(items: List<AuthMaterialItem>): String {
        val canonical = items
            .sortedWith(compareBy({ it.kind.name }, { it.domain }, { it.path }, { it.name }))
            .joinToString("\n") { item ->
                // WebView persists Cookie expiry in whole seconds. Compare material at that precision.
                val expiry = item.expiresAtMillis?.let {
                    if (item.kind == AuthMaterialKind.PERSISTENT_COOKIE) it / 1_000L else it
                }
                listOf(
                    item.kind.name,
                    item.domain,
                    item.hostOnly.toString(),
                    item.path,
                    item.name,
                    item.value,
                    expiry?.toString().orEmpty(),
                    item.secure.toString(),
                    item.httpOnly.toString(),
                    item.sameSite,
                    item.origin.orEmpty(),
                ).joinToString("|")
            }
        return aeadEngine.sha256(canonical.encodeToByteArray()).toByteString().hex()
    }

    private fun AuthScopeCausalState.toRemoteIndex(adapterVersion: Int): AuthRemoteScopeIndex = AuthRemoteScopeIndex(
        headRecordIds = heads.keys.sorted(),
        parentRefsByRecord = parentRefsByRecord,
        recordEpochs = seenRecordEpochs,
        revokeRecordIds = unacknowledgedRevokeIds.sorted(),
        revokedParentIds = revokedParentIds,
        revokedEpochs = revokedEpochs.sorted(),
        scopeRevocationWatermark = scopeRevocationWatermark,
        actorWatermarks = actorWatermarks.toSortedMap(),
        adapterVersion = adapterVersion,
    )

    private fun SessionCookie.toAuthMaterialItem(): AuthMaterialItem = AuthMaterialItem(
        kind = AuthMaterialKind.PERSISTENT_COOKIE,
        name = name,
        value = value,
        domain = canonicalDomain,
        hostOnly = hostOnly,
        path = path,
        expiresAtMillis = expiresAt,
        secure = secure,
        httpOnly = httpOnly,
        sameSite = sameSite.name,
    )

    private fun AuthMaterialItem.toSessionCookie(): SessionCookie = SessionCookie(
        name = name,
        value = value,
        canonicalDomain = domain,
        hostOnly = hostOnly,
        path = path,
        expiresAt = expiresAtMillis,
        secure = secure,
        httpOnly = httpOnly,
        sameSite = runCatching { SessionCookieSameSite.valueOf(sameSite) }
            .getOrDefault(SessionCookieSameSite.UNSPECIFIED),
        partitionKey = null,
        partitionKnowledge = CookiePartitionKnowledge.UNPARTITIONED,
    )

    private companion object {
        const val EMPTY_DIGEST = "empty"
    }
}
