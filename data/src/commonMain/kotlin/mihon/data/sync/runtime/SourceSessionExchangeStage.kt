package mihon.data.sync.runtime

import eu.kanade.tachiyomi.network.LocalCookieChange
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import mihon.data.sync.http.SyncAuthWriteAdmission
import mihon.data.sync.transport.GitHubSyncTransport
import mihon.domain.sync.crypto.SyncSpaceDescriptor
import mihon.domain.sync.crypto.SyncSpaceDescriptorCodec
import mihon.domain.sync.crypto.SyncSpaceMaterial
import mihon.domain.sync.crypto.SyncSpaceProtection
import mihon.domain.sync.runtime.SourceSessionPreferences
import mihon.domain.sync.session.SourceSessionAccountIdentity
import mihon.domain.sync.session.SourceSessionCookieContract
import mihon.domain.sync.session.SourceSessionDirection
import mihon.domain.sync.session.SourceSessionEffectiveState
import mihon.domain.sync.session.SourceSessionMaterialMetadata
import mihon.domain.sync.session.SourceSessionPolicyDecision
import mihon.domain.sync.session.SourceSessionPolicyInput
import mihon.domain.sync.session.SourceSessionPolicyStamp
import mihon.domain.sync.session.SourceSessionPortability
import mihon.domain.sync.session.SourceSessionPortabilityDeclaration
import mihon.domain.sync.session.SourceSessionPortabilityResult
import mihon.domain.sync.session.SourceSessionScope
import mihon.domain.sync.session.SourceSessionSourceIdentity
import mihon.domain.sync.session.SourceSessionSyncPolicy
import mihon.domain.sync.transport.SyncRepository
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean

/** Catalog metadata only: implementations must not capture credentials while enumerating candidates. */
data class SourceSessionExchangeCandidate(
    val scope: SourceSessionScope,
    val trustedSources: Set<SourceSessionSourceIdentity>,
    val adapterSupported: Boolean,
    /** Host-owned revision; rotate on every trust/identity/capability change, including ABA transitions. */
    val catalogRevision: String,
    val materials: List<SourceSessionMaterialMetadata>,
    val declaration: SourceSessionPortabilityDeclaration = SourceSessionPortabilityDeclaration(),
    val scopeConflict: Boolean = false,
    val repairPending: Boolean = false,
    val cookieContract: SourceSessionCookieContract? = null,
)

data class SourceSessionExchangeContext(
    val repository: SyncRepository,
    val actorId: String,
    val material: SyncSpaceMaterial,
    val transport: GitHubSyncTransport,
    val reportTransientFailure: (scope: String) -> Unit = {},
) {
    override fun toString(): String = "SourceSessionExchangeContext(actorId=$actorId)"
}

interface SourceSessionExchangePort {
    fun candidates(spaceId: String, generation: Long): List<SourceSessionExchangeCandidate>

    fun canonicalScopeKey(candidate: SourceSessionExchangeCandidate): String? =
        candidate.cookieContract?.canonicalScopeKey()

    fun localCookieChanges(authorizationVersion: () -> String): Flow<Map<String, LocalCookieChange>> = emptyFlow()

    fun localCookieCatalogVersion(): String = ""

    suspend fun withExecutionContext(
        context: SourceSessionExchangeContext?,
        block: suspend () -> Unit,
    ) = block()

    /** Read remote version/revocation metadata, without capturing or applying local secrets. */
    suspend fun reconcile(candidate: SourceSessionExchangeCandidate, stamp: SourceSessionPolicyStamp): Boolean

    suspend fun reconcile(
        candidate: SourceSessionExchangeCandidate,
        stamp: SourceSessionPolicyStamp,
        ingressLease: SourceSessionExchangeLease,
    ): Boolean = reconcile(candidate, stamp)

    /** Every capture, publish and apply boundary must check the lease, including after suspension. */
    suspend fun exchange(candidate: SourceSessionExchangeCandidate, lease: SourceSessionExchangeLease)

    /** Checks durable publish metadata without opening the remote channel. */
    suspend fun hasQueuedPublish(
        material: SyncSpaceMaterial,
        candidate: SourceSessionExchangeCandidate,
        actorId: String,
    ): Boolean = false

    /** Consume already persisted inbox records without contacting the remote repository. */
    suspend fun recoverLocal(
        material: SyncSpaceMaterial,
        candidate: SourceSessionExchangeCandidate,
        lease: SourceSessionExchangeLease,
    ) = Unit

    data object Unsupported : SourceSessionExchangePort {
        override fun candidates(spaceId: String, generation: Long) = emptyList<SourceSessionExchangeCandidate>()
        override suspend fun reconcile(
            candidate: SourceSessionExchangeCandidate,
            stamp: SourceSessionPolicyStamp,
        ) = false
        override suspend fun exchange(
            candidate: SourceSessionExchangeCandidate,
            lease: SourceSessionExchangeLease,
        ) = Unit
    }
}

class SourceSessionExchangeLease internal constructor(
    val stamp: SourceSessionPolicyStamp,
    private val nativeCommit: ((SourceSessionAccountIdentity?, () -> Unit) -> Boolean)? = null,
    private val publishCommit: ((() -> Unit) -> Boolean)? = null,
    private val check: suspend (SourceSessionDirection, SourceSessionAccountIdentity?) -> Boolean,
) {
    val allowsNativeCommit get() = nativeCommit != null

    suspend fun canTransfer(
        direction: SourceSessionDirection,
        existingAccount: SourceSessionAccountIdentity? = null,
    ): Boolean = check(direction, existingAccount)

    internal suspend fun commitApply(existingAccount: SourceSessionAccountIdentity?, action: () -> Unit): Boolean {
        if (!canTransfer(SourceSessionDirection.APPLY, existingAccount)) return false
        return authorizeNativeWrite(existingAccount, action)
    }

    internal fun authorizeNativeWrite(existingAccount: SourceSessionAccountIdentity?, action: () -> Unit): Boolean =
        nativeCommit?.invoke(existingAccount, action) == true

    internal suspend fun <T> withPublishAdmission(
        materialStillCurrent: suspend () -> Boolean = { true },
        publish: suspend () -> T,
    ): T = withContext(
        SyncAuthWriteAdmission(
            stillPermitted = { canTransfer(SourceSessionDirection.PUBLISH) && materialStillCurrent() },
            submit = publishCommit ?: { action ->
                action()
                true
            },
        ),
    ) {
        publish()
    }

    override fun toString(): String = "SourceSessionExchangeLease(<redacted>)"
}

class SourceSessionExchangeStage(
    private val preferences: SourceSessionPreferences,
    private val port: SourceSessionExchangePort,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val mutableDecisions = MutableStateFlow<List<SourceSessionPolicyDecision>>(emptyList())

    /** Last evaluated metadata only. This is not a claim that any credentials were transferred. */
    val decisions: StateFlow<List<SourceSessionPolicyDecision>> = mutableDecisions

    internal fun localCookieChanges(authorizationVersion: () -> String): Flow<Map<String, LocalCookieChange>> =
        port.localCookieChanges(authorizationVersion)

    internal fun localCookieCatalogVersion(): String = port.localCookieCatalogVersion()

    internal suspend fun authorizedLocalChanges(
        descriptor: SyncSpaceDescriptor,
        scopes: Set<String>,
    ): Map<String, SourceSessionPolicyStamp> {
        if (scopes.isEmpty() || descriptor.protection !is SyncSpaceProtection.Password) return emptyMap()
        val current = catalog(descriptor)?.takeIf { it.size <= MAX_CANDIDATES } ?: return emptyMap()
        return current.mapNotNull { candidate ->
            val scope = port.canonicalScopeKey(candidate)?.takeIf { it in scopes }
                ?: return@mapNotNull null
            val decision = evaluate(candidate, descriptor, { true })
            (scope to decision.stamp).takeIf { decision.effective }
        }.toMap()
    }

    internal suspend fun hasAuthorizedQueuedPublish(material: SyncSpaceMaterial, actorId: String): Boolean {
        val descriptor = material.descriptor
        if (descriptor.protection !is SyncSpaceProtection.Password) return false
        val current = catalog(descriptor) ?: return false
        if (current.size > MAX_CANDIDATES) return false
        return current.any { candidate ->
            val initial = evaluate(candidate, descriptor, { true })
            initial.effective && port.hasQueuedPublish(material, candidate, actorId) &&
                evaluate(candidate, descriptor, { true }) == initial
        }
    }

    internal suspend fun run(
        material: SyncSpaceMaterial,
        exchangeContext: SourceSessionExchangeContext? = null,
        localOnly: Boolean = false,
        nativeCommitUnderConnectionLock: Boolean = false,
        stillConnected: suspend () -> Boolean,
    ) {
        val owner = currentCoroutineContext().job
        val descriptor = material.descriptor
        // None spaces never enter the auth channel, even for metadata enumeration.
        if (descriptor.protection !is SyncSpaceProtection.Password) {
            mutableDecisions.value = listOf(blocked(SourceSessionEffectiveState.REQUIRES_PROTECTION))
            return
        }
        val catalog = catalog(descriptor) ?: run {
            mutableDecisions.value = listOf(blocked(SourceSessionEffectiveState.REPAIR_REQUIRED))
            return
        }
        if (catalog.size > MAX_CANDIDATES) {
            mutableDecisions.value = listOf(blocked(SourceSessionEffectiveState.UNSUPPORTED))
            return
        }
        val decisions = catalog.map { evaluate(it, descriptor, stillConnected) }.toMutableList()
        mutableDecisions.value = decisions.toList()
        if (decisions.none { it.effective }) return
        port.withExecutionContext(exchangeContext) {
            for ((index, candidate) in catalog.withIndex()) {
                val initial = decisions[index]
                if (!initial.effective) continue
                runCandidate(
                    descriptor,
                    candidate,
                    initial,
                    stillConnected,
                    owner,
                    nativeCommitUnderConnectionLock,
                    localOnly,
                    material,
                )
                val learned = candidateWithLearnedAccount(candidate, initial, descriptor, stillConnected)
                if (learned != null) {
                    runCandidate(
                        descriptor,
                        learned.first,
                        learned.second,
                        stillConnected,
                        owner,
                        nativeCommitUnderConnectionLock,
                        localOnly,
                        material,
                    )
                }
                decisions[index] = evaluate(learned?.first ?: candidate, descriptor, stillConnected)
                mutableDecisions.value = decisions.toList()
            }
        }
    }

    private suspend fun runCandidate(
        descriptor: SyncSpaceDescriptor,
        candidate: SourceSessionExchangeCandidate,
        decision: SourceSessionPolicyDecision,
        stillConnected: suspend () -> Boolean,
        owner: kotlinx.coroutines.Job,
        nativeCommitUnderConnectionLock: Boolean,
        localOnly: Boolean,
        material: SyncSpaceMaterial,
    ) {
        if (!decision.effective) return
        // A newly admitted consumer must reconcile under its own lease.
        val portable = portable(candidate) ?: return
        val admitted = candidate.copy(materials = candidate.materials.filter { it.id in portable.ids })
        val active = AtomicBoolean(true)
        val lease = createLease(
            descriptor,
            candidate,
            decision.stamp,
            stillConnected,
            owner,
            active,
            nativeCommitUnderConnectionLock,
        )
        try {
            if (localOnly) {
                if (lease.canTransfer(SourceSessionDirection.APPLY)) port.recoverLocal(material, admitted, lease)
            } else if (port.reconcile(admitted, decision.stamp, lease) &&
                lease.canTransfer(SourceSessionDirection.PUBLISH)
            ) {
                port.exchange(admitted, lease)
            }
        } finally {
            active.set(false)
        }
    }

    /** A capture may resolve the current local account once. Any other change needs a later run. */
    private suspend fun candidateWithLearnedAccount(
        candidate: SourceSessionExchangeCandidate,
        initial: SourceSessionPolicyDecision,
        descriptor: SyncSpaceDescriptor,
        stillConnected: suspend () -> Boolean,
    ): Pair<SourceSessionExchangeCandidate, SourceSessionPolicyDecision>? {
        if (candidate.scope.account != SourceSessionAccountIdentity.Unknown) return null
        val current = catalog(descriptor)?.takeIf { it.size <= MAX_CANDIDATES } ?: return null
        val learned = current.singleOrNull {
            it.scope.source == candidate.scope.source && it.catalogRevision == candidate.catalogRevision &&
                it.scope.account is SourceSessionAccountIdentity.Known
        } ?: return null
        val scope = learned.scope
        val originalProjection = SourceSessionScope(
            source = scope.source,
            adapter = scope.adapter,
            origins = scope.origins,
            sharingSources = scope.sharingSources,
            sharingComplete = scope.sharingComplete,
            account = SourceSessionAccountIdentity.Unknown,
            localEpoch = scope.localEpoch,
        )
        val connected = stillConnected()
        // Compare and bind the learned projection under one policy snapshot. A grant changed before
        // this lock cannot be renewed from the old run, and the new lease rechecks later changes.
        return preferences.withCommittedPolicy {
            val old = evaluateSnapshot(
                learned.copy(scope = originalProjection),
                descriptor,
                connected,
                SourceSessionDirection.PUBLISH,
                null,
            )
            if (old != initial) return@withCommittedPolicy null
            val fresh = evaluateSnapshot(learned, descriptor, connected, SourceSessionDirection.PUBLISH, null)
            (learned to fresh).takeIf { fresh.effective }
        }
    }

    /** Uses the same admission/stamp as exchange; the UI owner survives the preparation coroutine. */
    suspend fun confirmedActionLease(
        descriptor: SyncSpaceDescriptor,
        candidate: SourceSessionExchangeCandidate,
        stillConnected: suspend () -> Boolean,
        owner: kotlinx.coroutines.Job,
        nativeCommitUnderConnectionLock: Boolean = false,
    ): SourceSessionExchangeLease? {
        val snapshot = catalog(descriptor) ?: return null
        if (snapshot.size > MAX_CANDIDATES) return null
        val initial = evaluate(candidate, descriptor, stillConnected)
        if (!initial.effective) return null
        return createLease(
            descriptor,
            candidate,
            initial.stamp,
            stillConnected,
            owner,
            AtomicBoolean(true),
            nativeCommitUnderConnectionLock,
        )
    }

    private fun createLease(
        descriptor: SyncSpaceDescriptor,
        candidate: SourceSessionExchangeCandidate,
        stamp: SourceSessionPolicyStamp,
        stillConnected: suspend () -> Boolean,
        owner: kotlinx.coroutines.Job,
        active: AtomicBoolean,
        nativeCommitUnderConnectionLock: Boolean,
    ): SourceSessionExchangeLease {
        val identity = scopeIdentity(candidate.scope)

        fun current(
            connected: Boolean,
            direction: SourceSessionDirection,
            existingAccount: SourceSessionAccountIdentity?,
        ): Boolean {
            val candidateNow = catalog(descriptor)?.takeIf { it.size <= MAX_CANDIDATES }
                ?.filter { scopeIdentity(it.scope) == identity }?.singleOrNull()
            val decision = candidateNow?.let { evaluateSnapshot(it, descriptor, connected, direction, existingAccount) }
            val valid = active.get() && owner.isActive && decision?.effective == true && decision.stamp == stamp
            if (!valid) active.set(false)
            return valid
        }

        val nativeCommit: ((SourceSessionAccountIdentity?, () -> Unit) -> Boolean)? =
            if (nativeCommitUnderConnectionLock) {
                { account, action ->
                    preferences.withCommittedPolicy {
                        if (!current(true, SourceSessionDirection.APPLY, account)) return@withCommittedPolicy false
                        action()
                        true
                    }
                }
            } else {
                null
            }

        val publishCommit: ((() -> Unit) -> Boolean) = { action ->
            preferences.withCommittedPolicy {
                if (!current(true, SourceSessionDirection.PUBLISH, null)) return@withCommittedPolicy false
                action()
                true
            }
        }
        return SourceSessionExchangeLease(stamp, nativeCommit, publishCommit) { direction, existingAccount ->
            active.get() && owner.isActive && current(stillConnected(), direction, existingAccount)
        }
    }

    private fun catalog(descriptor: SyncSpaceDescriptor): List<SourceSessionExchangeCandidate>? = try {
        port.candidates(descriptor.spaceId, descriptor.generation).take(MAX_CANDIDATES + 1).map { candidate ->
            // Freeze host-owned collections so a mutation during suspension cannot alter admission.
            candidate.copy(
                trustedSources = candidate.trustedSources.toSet(),
                materials = candidate.materials.toList(),
                declaration = candidate.declaration.copy(
                    declaredStorage = candidate.declaration.declaredStorage.mapValues { it.value.toSet() },
                ),
            )
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }

    private suspend fun evaluate(
        candidate: SourceSessionExchangeCandidate,
        descriptor: SyncSpaceDescriptor,
        stillConnected: suspend () -> Boolean,
        direction: SourceSessionDirection = SourceSessionDirection.PUBLISH,
        existingAccount: SourceSessionAccountIdentity? = null,
    ): SourceSessionPolicyDecision = try {
        evaluateSnapshot(candidate, descriptor, stillConnected(), direction, existingAccount)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        blocked(SourceSessionEffectiveState.REPAIR_REQUIRED)
    }

    private fun evaluateSnapshot(
        candidate: SourceSessionExchangeCandidate,
        descriptor: SyncSpaceDescriptor,
        connected: Boolean,
        direction: SourceSessionDirection,
        existingAccount: SourceSessionAccountIdentity?,
    ): SourceSessionPolicyDecision {
        val scope = candidate.scope
        val base = SourceSessionPolicyInput(
            scope = scope,
            stamp = SourceSessionPolicyStamp("unavailable"),
            requestedGlobal = true,
            requestedSources = emptyMap(),
            connected = true,
            passwordProtected = descriptor.protection is SyncSpaceProtection.Password,
            // This method is reached only with successfully decoded, verified space material.
            unlocked = true,
            trustedSources = candidate.trustedSources,
            adapterSupported = candidate.adapterSupported,
            scopeConflict = candidate.scopeConflict,
            repairPending = candidate.repairPending,
            direction = direction,
            existingAccount = existingAccount,
        )
        if (scope.problem() != null) return SourceSessionSyncPolicy.evaluate(base)
        if (candidate.catalogRevision.isBlank() || candidate.catalogRevision.length > 512 ||
            candidate.catalogRevision.any { it.isISOControl() } || candidate.trustedSources.size > 256
        ) {
            return blocked(SourceSessionEffectiveState.INVALID_SCOPE)
        }
        return try {
            val global = preferences.global()
            val flags = scope.sharingSources.associateWith { source ->
                preferences.source(
                    SourceSessionPreferences.SourceKey(
                        descriptor.spaceId,
                        descriptor.generation,
                        source.sourceId,
                        source.ownerPackage,
                        source.signerSha256,
                    ),
                )
            }
            val portable = portable(candidate)
            val stamp = digest(
                listOf(
                    descriptor.spaceId, descriptor.generation.toString(),
                    digest(listOf(SyncSpaceDescriptorCodec.encode(descriptor).decodeToString())),
                    scopeIdentity(scope), candidate.catalogRevision, metadataIdentity(candidate),
                    digest(portable?.ids?.sorted().orEmpty()), global.revision,
                    candidate.adapterSupported.toString(), candidate.scopeConflict.toString(),
                    candidate.repairPending.toString(),
                ) + flags.entries.sortedBy { sourceIdentity(it.key) }.flatMap {
                    listOf(sourceIdentity(it.key), it.value.revision, (it.key in candidate.trustedSources).toString())
                },
            )
            SourceSessionSyncPolicy.evaluate(
                base.copy(
                    stamp = SourceSessionPolicyStamp(stamp),
                    requestedGlobal = global.requested,
                    requestedSources = flags.mapValues { it.value.requested },
                    connected = connected,
                    adapterSupported = candidate.adapterSupported && portable != null,
                ),
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            blocked(SourceSessionEffectiveState.REPAIR_REQUIRED)
        }
    }

    private fun portable(candidate: SourceSessionExchangeCandidate): SourceSessionPortabilityResult.Portable? {
        val declaration = candidate.declaration
        val currentDeclaration = declaration.copy(
            sessionTransfer = declaration.sessionTransfer?.copy(nowMillis = clock()),
        )
        return SourceSessionPortability.evaluate(candidate.scope, candidate.materials, currentDeclaration)
            as? SourceSessionPortabilityResult.Portable
    }

    private fun metadataIdentity(candidate: SourceSessionExchangeCandidate): String {
        val declaration = candidate.declaration
        val session = declaration.sessionTransfer
        return digest(
            candidate.materials.sortedBy { it.id }.flatMap {
                listOf(
                    it.id, it.kind.name, it.origin, it.key, it.attributesComplete.toString(),
                    it.firstParty.toString(), it.sameSiteKnown.toString(), it.partitionKnown.toString(),
                    it.partitioned.toString(), it.knownDeviceBound.toString(), it.declared.toString(),
                    it.accountValidated.toString(), it.expiryValidated.toString(), it.refreshSemantics.name,
                )
            } + listOf(
                declaration.allowSeparatedGroup.toString(), declaration.supportsPartitioned.toString(),
                declaration.multiDeviceRefreshEvidence.toString(), declaration.concurrencyEvidence.toString(),
                session?.senderProcessSessionId.orEmpty(), session?.capturedAtMillis.toString(),
                session?.receiveByMillis.toString(), session?.nonPersistentReceiver.toString(),
                session?.reliableClock.toString(),
            ) + declaration.declaredStorage.toSortedMap().flatMap { (origin, keys) ->
                listOf(origin, digest(keys.sorted()))
            },
        )
    }

    private fun scopeIdentity(scope: SourceSessionScope): String = digest(
        listOf(
            sourceIdentity(scope.source),
            scope.adapter.id,
            scope.adapter.version.toString(),
            scope.localEpoch,
            when (val account = scope.account) {
                SourceSessionAccountIdentity.Unknown -> "unknown"
                is SourceSessionAccountIdentity.Known -> "known:${account.id}"
            },
            scope.sharingComplete.toString(),
        ) + scope.origins.sorted() + scope.sharingSources.map(::sourceIdentity).sorted(),
    )

    private fun sourceIdentity(source: SourceSessionSourceIdentity): String = digest(
        listOf(source.sourceId.toString(), source.ownerPackage, source.signerSha256),
    )

    private fun digest(fields: List<String>): String = Base64.getUrlEncoder().withoutPadding().encodeToString(
        MessageDigest.getInstance("SHA-256").digest(fields.joinToString("") { "${it.length}:$it" }.encodeToByteArray()),
    )

    private fun blocked(state: SourceSessionEffectiveState) =
        SourceSessionPolicyDecision(state, SourceSessionPolicyStamp("unavailable"))

    private companion object {
        const val MAX_CANDIDATES = 128
    }
}
