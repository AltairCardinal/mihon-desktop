package mihon.data.sync.session

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import mihon.data.sync.crypto.SyncAeadEngineFactory
import mihon.domain.sync.crypto.SyncAeadEngine
import mihon.domain.sync.crypto.SyncCryptoException
import mihon.domain.sync.crypto.SyncSpaceMaterial
import mihon.domain.sync.session.AUTH_MAX_PARENT_REFS
import mihon.domain.sync.session.AuthEncryptedRecord
import mihon.domain.sync.session.AuthExpiryPolicy
import mihon.domain.sync.session.AuthIngestOutcome
import mihon.domain.sync.session.AuthRecordKind
import mihon.domain.sync.session.AuthScopeCausalState
import mihon.domain.sync.session.AuthScopeCausalStatus
import mihon.domain.sync.session.AuthSessionCryptoCodec
import mihon.domain.sync.session.AuthSessionRecord
import tachiyomi.data.DatabaseHandler

enum class AuthOutboxStatus {
    QUEUED,
    PUBLISHED,
    DISCARDED,
}

enum class AuthInboxStatus {
    RECEIVED,
    PENDING_APPLY,
    NEEDS_RESTART,
    NEEDS_ADAPTER,
    CONFLICT,
    APPLIED,
    REJECTED,
    SUPERSEDED,
}

@Serializable
data class AuthApplyReceipt(
    val recordId: String,
    val operationId: String,
    val outcome: String,
    val localOperationGeneration: Long,
    val appliedAtMillis: Long,
) {
    override fun toString(): String = "AuthApplyReceipt(recordId=$recordId, outcome=$outcome)"
}

data class AuthScopeSnapshot(
    val spaceId: String,
    val generation: Long,
    val opaqueScopeId: String,
    val status: AuthScopeCausalStatus,
    val causalState: AuthScopeCausalState,
    val appliedHeadId: String?,
    val appliedReceipt: AuthApplyReceipt?,
    val updatedAtMillis: Long,
)

data class StoredAuthOutboxEntry(
    val spaceId: String,
    val generation: Long,
    val opaqueScopeId: String,
    val recordId: String,
    val kind: AuthRecordKind,
    val actorId: String,
    val seq: Long,
    val loginEpoch: String,
    val wireEnvelope: ByteArray,
    val plaintextSha256: String,
    val status: AuthOutboxStatus,
    val ephemeral: Boolean,
    val senderProcessSessionId: String?,
    val receiveByMillis: Long?,
    val createdAtMillis: Long,
) {
    override fun toString(): String =
        "StoredAuthOutboxEntry(recordId=$recordId, kind=$kind, status=$status, bytes=${wireEnvelope.size})"
}

data class StoredAuthInboxEntry(
    val spaceId: String,
    val generation: Long,
    val opaqueScopeId: String,
    val recordId: String,
    val kind: AuthRecordKind,
    val actorId: String,
    val seq: Long,
    val loginEpoch: String,
    val wireEnvelope: ByteArray,
    val plaintextSha256: String,
    val status: AuthInboxStatus,
    val ephemeral: Boolean,
    val receiveByMillis: Long?,
    val receivedAtMillis: Long,
    val localGuardHmac: String?,
) {
    override fun toString(): String =
        "StoredAuthInboxEntry(recordId=$recordId, kind=$kind, status=$status, bytes=${wireEnvelope.size})"
}

data class AuthInboxIngestResult(
    val outcome: AuthIngestOutcome,
    val inboxStatus: AuthInboxStatus,
    val scope: AuthScopeSnapshot,
)

internal data class AuthLocalLogoutBinding(
    val record: AuthSessionRecord,
    val plaintextSha256: String,
    val appliedInbox: Boolean,
)

internal class AuthScopePausedException(val status: AuthScopeCausalStatus) : SyncCryptoException(status.name)

/**
 * Durable encrypted auth-v1 outbox/inbox, causal head/revocation watermark, and apply receipt store.
 * Keeps cross-device inbox/outbox state strictly separated from platform native compensation journals.
 */
class AuthSessionStore(
    private val handler: DatabaseHandler,
    private val aeadEngine: SyncAeadEngine = SyncAeadEngineFactory.create(),
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val json = Json {
        ignoreUnknownKeys = false
        encodeDefaults = true
    }

    suspend fun scope(spaceId: String, generation: Long, opaqueScopeId: String): AuthScopeSnapshot? =
        handler.awaitOneOrNull {
            sync_authQueries.getAuthScope(spaceId, generation, opaqueScopeId)
        }?.let(::toScopeSnapshot)

    /** Persists authenticated causal facts and invalidates pending ancestors in the same transaction. */
    internal suspend fun mergeRemoteEvidence(
        spaceId: String,
        generation: Long,
        opaqueScopeId: String,
        evidence: AuthScopeCausalState,
    ): AuthScopeSnapshot = handler.await(inTransaction = true) {
        val existing = sync_authQueries.getAuthScope(spaceId, generation, opaqueScopeId).executeAsOneOrNull()
            ?.let(::toScopeSnapshot)
        val prior = existing?.causalState ?: AuthScopeCausalState()
        val next = prior.mergeEvidence(evidence)
        val now = clock()
        sync_authQueries.upsertAuthScope(
            space_id = spaceId, generation = generation, opaque_scope_id = opaqueScopeId,
            status = next.status.name, scope_revocation_watermark = next.scopeRevocationWatermark,
            causal_state_json = json.encodeToString(next), applied_head_id = existing?.appliedHeadId,
            applied_receipt_json = existing?.appliedReceipt?.let { json.encodeToString(it) }, updated_at = now,
        )
        val inactive = prior.activeRecordIds - next.activeRecordIds
        if (inactive.isNotEmpty()) {
            sync_authQueries.supersedePendingAuthInboxRecords(spaceId, generation, opaqueScopeId, inactive)
        }
        AuthScopeSnapshot(
            spaceId,
            generation,
            opaqueScopeId,
            next.status,
            next,
            existing?.appliedHeadId,
            existing?.appliedReceipt,
            now,
        )
    }

    suspend fun scopesForSpace(spaceId: String, generation: Long): List<AuthScopeSnapshot> =
        handler.awaitList {
            sync_authQueries.listAuthScopesForSpace(spaceId, generation)
        }.map(::toScopeSnapshot)

    suspend fun enqueueOutbox(
        material: SyncSpaceMaterial,
        record: AuthSessionRecord,
        afterWriteHook: (() -> Unit)? = null,
    ): StoredAuthOutboxEntry {
        return enqueueOutboxChecked(material, record, afterWriteHook, null)
    }

    internal suspend fun enqueueBoundLogout(
        material: SyncSpaceMaterial,
        record: AuthSessionRecord,
        binding: AuthLocalLogoutBinding,
    ): StoredAuthOutboxEntry = enqueueOutboxChecked(material, record, null, binding)

    private suspend fun enqueueOutboxChecked(
        material: SyncSpaceMaterial,
        record: AuthSessionRecord,
        afterWriteHook: (() -> Unit)?,
        binding: AuthLocalLogoutBinding?,
    ): StoredAuthOutboxEntry {
        val encrypted = AuthSessionCryptoCodec.encrypt(aeadEngine, material, record)
        val wire = AuthSessionCryptoCodec.encodeWireEnvelope(encrypted)
        val now = clock()
        val ephemeralPolicy = record.expiryPolicy as? AuthExpiryPolicy.EphemeralSession
        val spaceId = material.descriptor.spaceId
        val generation = material.descriptor.generation

        val pauseStatus = handler.await(inTransaction = true) {
            val existing = sync_authQueries.getAuthScope(spaceId, generation, record.opaqueScopeId)
                .executeAsOneOrNull()
                ?.let(::toScopeSnapshot)
            val currentCausal = existing?.causalState ?: AuthScopeCausalState()
            if (binding != null) {
                val matches = if (binding.appliedInbox) {
                    val row = sync_authQueries.getAppliedAuthInboxRecord(
                        spaceId,
                        generation,
                        record.opaqueScopeId,
                        binding.record.recordId,
                    ).executeAsOneOrNull()
                    existing?.appliedHeadId == binding.record.recordId &&
                        row?.plaintext_sha256 == binding.plaintextSha256
                } else {
                    val row = sync_authQueries.latestPublishedLocalSession(
                        spaceId,
                        generation,
                        record.opaqueScopeId,
                        binding.record.actorId,
                    ).executeAsOneOrNull()
                    row != null && row.record_id == binding.record.recordId &&
                        row.plaintext_sha256 == binding.plaintextSha256
                }
                if (!matches || binding.record.loginEpoch in currentCausal.revokedEpochs) {
                    throw SyncCryptoException("local sign-out binding changed")
                }
            }
            val (nextCausal, outcome) = currentCausal.ingest(record, now)
            if (outcome == AuthIngestOutcome.REJECTED_REVOKED_EPOCH ||
                outcome == AuthIngestOutcome.REJECTED_EPHEMERAL_EXPIRED ||
                outcome == AuthIngestOutcome.REJECTED_CAUSAL_CYCLE ||
                outcome == AuthIngestOutcome.ACCEPTED_SUPERSEDED
            ) {
                throw SyncCryptoException("cannot enqueue rejected auth record: $outcome")
            }
            sync_authQueries.upsertAuthScope(
                space_id = spaceId,
                generation = generation,
                opaque_scope_id = record.opaqueScopeId,
                status = nextCausal.status.name,
                scope_revocation_watermark = nextCausal.scopeRevocationWatermark,
                causal_state_json = json.encodeToString(nextCausal),
                applied_head_id = existing?.appliedHeadId,
                applied_receipt_json = existing?.appliedReceipt?.let { json.encodeToString(it) },
                updated_at = now,
            )
            if (outcome == AuthIngestOutcome.REJECTED_BUDGET_PAUSED) return@await nextCausal.status
            val superseded = currentCausal.activeRecordIds - nextCausal.activeRecordIds
            if (superseded.isNotEmpty()) {
                sync_authQueries.supersedePendingAuthInboxRecords(
                    spaceId,
                    generation,
                    record.opaqueScopeId,
                    superseded,
                )
                if (record.kind == AuthRecordKind.SESSION && ephemeralPolicy == null &&
                    outcome == AuthIngestOutcome.ACCEPTED_ACTIVE
                ) {
                    sync_authQueries.discardSupersededQueuedAuthSessions(
                        spaceId,
                        generation,
                        record.opaqueScopeId,
                        record.actorId,
                        superseded,
                    )
                }
            }
            sync_authQueries.upsertAuthOutbox(
                space_id = spaceId,
                generation = generation,
                opaque_scope_id = record.opaqueScopeId,
                record_id = record.recordId,
                record_kind = record.kind.name,
                actor_id = record.actorId,
                seq = record.seq,
                login_epoch = record.loginEpoch,
                ciphertext_blob = wire,
                plaintext_sha256 = encrypted.plaintextSha256Hex,
                status = AuthOutboxStatus.QUEUED.name,
                ephemeral = ephemeralPolicy != null,
                sender_process_session_id = ephemeralPolicy?.senderProcessSessionId,
                receive_by_millis = ephemeralPolicy?.receiveByMillis,
                created_at = now,
            )
            afterWriteHook?.invoke()
            null
        }

        if (pauseStatus != null) throw AuthScopePausedException(pauseStatus)
        return StoredAuthOutboxEntry(
            spaceId = spaceId,
            generation = generation,
            opaqueScopeId = record.opaqueScopeId,
            recordId = record.recordId,
            kind = record.kind,
            actorId = record.actorId,
            seq = record.seq,
            loginEpoch = record.loginEpoch,
            wireEnvelope = wire,
            plaintextSha256 = encrypted.plaintextSha256Hex,
            status = AuthOutboxStatus.QUEUED,
            ephemeral = ephemeralPolicy != null,
            senderProcessSessionId = ephemeralPolicy?.senderProcessSessionId,
            receiveByMillis = ephemeralPolicy?.receiveByMillis,
            createdAtMillis = now,
        )
    }

    internal suspend fun localLogoutBindings(
        material: SyncSpaceMaterial,
        opaqueScopeId: String,
        actorId: String,
    ): List<AuthLocalLogoutBinding> {
        val space = material.descriptor.spaceId
        val generation = material.descriptor.generation
        val records = handler.await(inTransaction = true) {
            val current = sync_authQueries.getAuthScope(space, generation, opaqueScopeId).executeAsOneOrNull()
            val published = sync_authQueries.latestPublishedLocalSession(space, generation, opaqueScopeId, actorId)
                .executeAsOneOrNull()
            val applied = current?.applied_head_id?.let { id ->
                sync_authQueries.getAppliedAuthInboxRecord(space, generation, opaqueScopeId, id).executeAsOneOrNull()
            }
            buildList {
                applied?.let { add(Triple(it.ciphertext_blob, it.plaintext_sha256, true)) }
                published?.let { add(Triple(it.ciphertext_blob, it.plaintext_sha256, false)) }
            }
        }
        return records.map { (wire, digest, inbox) ->
            val envelope = AuthSessionCryptoCodec.decodeWireEnvelope(wire)
            val record = AuthSessionCryptoCodec.decrypt(aeadEngine, material, envelope)
            if (envelope.plaintextSha256Hex != digest || record.opaqueScopeId != opaqueScopeId ||
                record.kind != AuthRecordKind.SESSION
            ) {
                throw SyncCryptoException("invalid local sign-out binding")
            }
            AuthLocalLogoutBinding(record, digest, inbox)
        }
    }

    internal suspend fun outboxRecord(
        space: String,
        generation: Long,
        scope: String,
        id: String,
    ): StoredAuthOutboxEntry? =
        handler.awaitOneOrNull {
            sync_authQueries.getAuthOutboxRecord(space, generation, scope, id)
        }?.let(::toOutboxEntry)

    internal suspend fun queuedOutboxForScope(
        space: String,
        generation: Long,
        scope: String,
    ): List<StoredAuthOutboxEntry> =
        handler.awaitList {
            sync_authQueries.listQueuedAuthOutboxForScope(space, generation, scope)
        }.map(::toOutboxEntry)

    internal suspend fun hasQueuedPublishForScope(
        space: String,
        generation: Long,
        scope: String,
        actorId: String,
        activeSessions: Set<String>,
    ): Boolean = handler.awaitOne {
        sync_authQueries.hasQueuedAuthPublishForScope(space, generation, scope, actorId, activeSessions)
    }

    suspend fun queuedOutbox(spaceId: String, generation: Long): List<StoredAuthOutboxEntry> =
        handler.awaitList {
            sync_authQueries.listQueuedAuthOutbox(spaceId, generation)
        }.map(::toOutboxEntry)

    internal suspend fun publishedOutboxForEpochs(
        spaceId: String,
        generation: Long,
        opaqueScopeId: String,
        epochs: Set<String>,
    ): List<StoredAuthOutboxEntry> {
        if (epochs.isEmpty()) return emptyList()
        return handler.awaitList {
            sync_authQueries.listPublishedAuthOutboxForEpochs(spaceId, generation, opaqueScopeId, epochs)
        }.map(::toOutboxEntry)
    }

    suspend fun markOutboxStatus(
        spaceId: String,
        generation: Long,
        opaqueScopeId: String,
        recordId: String,
        status: AuthOutboxStatus,
    ) {
        handler.await(inTransaction = true) {
            sync_authQueries.markAuthOutboxStatus(status.name, spaceId, generation, opaqueScopeId, recordId)
        }
    }

    /** Discards unsent ephemeral session records created by a previous process session. */
    suspend fun discardStaleEphemeralOutbox(
        spaceId: String,
        generation: Long,
        currentProcessSessionId: String,
    ) {
        handler.await(inTransaction = true) {
            sync_authQueries.discardStaleEphemeralOutbox(spaceId, generation, currentProcessSessionId)
        }
    }

    /**
     * Validates AAD, key, generation, size, and causal rules before durably storing an encrypted inbox entry.
     */
    suspend fun ingestInbox(
        material: SyncSpaceMaterial,
        wireEnvelope: ByteArray,
        afterWriteHook: (() -> Unit)? = null,
        localGuardHmac: String? = null,
    ): AuthInboxIngestResult {
        require(localGuardHmac == null || localGuardHmac.matches(Regex("[0-9a-f]{64}")))
        val encrypted: AuthEncryptedRecord = AuthSessionCryptoCodec.decodeWireEnvelope(wireEnvelope)
        val record = AuthSessionCryptoCodec.decrypt(aeadEngine, material, encrypted)
        val now = clock()
        val ephemeralPolicy = record.expiryPolicy as? AuthExpiryPolicy.EphemeralSession
        val spaceId = material.descriptor.spaceId
        val generation = material.descriptor.generation

        return handler.await(inTransaction = true) {
            val existing = sync_authQueries.getAuthScope(spaceId, generation, record.opaqueScopeId)
                .executeAsOneOrNull()
                ?.let(::toScopeSnapshot)
            val currentCausal = existing?.causalState ?: AuthScopeCausalState()
            val verifiedLegacyReplay = currentCausal.needsLegacyParentProof(record.recordId) &&
                sync_authQueries.knownAuthRecordDigests(spaceId, generation, record.opaqueScopeId, record.recordId)
                    .executeAsList().singleOrNull() == encrypted.plaintextSha256Hex
            val (nextCausal, outcome) = currentCausal.ingest(record, now, verifiedLegacyReplay)

            val inboxStatus = when (outcome) {
                AuthIngestOutcome.ACCEPTED_ACTIVE -> AuthInboxStatus.PENDING_APPLY
                AuthIngestOutcome.ACCEPTED_CONFLICT -> AuthInboxStatus.CONFLICT
                AuthIngestOutcome.ACCEPTED_REVOKED -> AuthInboxStatus.PENDING_APPLY
                AuthIngestOutcome.ACCEPTED_SUPERSEDED -> AuthInboxStatus.SUPERSEDED
                AuthIngestOutcome.DUPLICATE -> {
                    val prev = sync_authQueries.getAuthInboxRecord(
                        spaceId,
                        generation,
                        record.opaqueScopeId,
                        record.recordId,
                    ).executeAsOneOrNull()
                    prev?.let { AuthInboxStatus.valueOf(it.status) } ?: AuthInboxStatus.SUPERSEDED
                }
                AuthIngestOutcome.REJECTED_REVOKED_EPOCH,
                AuthIngestOutcome.REJECTED_EPHEMERAL_EXPIRED,
                AuthIngestOutcome.REJECTED_CAUSAL_CYCLE,
                AuthIngestOutcome.REJECTED_BUDGET_PAUSED,
                -> AuthInboxStatus.REJECTED
            }

            // Persist updated causal watermarks/status atomically with inbox entry.
            sync_authQueries.upsertAuthScope(
                space_id = spaceId,
                generation = generation,
                opaque_scope_id = record.opaqueScopeId,
                status = nextCausal.status.name,
                scope_revocation_watermark = nextCausal.scopeRevocationWatermark,
                causal_state_json = json.encodeToString(nextCausal),
                applied_head_id = existing?.appliedHeadId,
                applied_receipt_json = existing?.appliedReceipt?.let { json.encodeToString(it) },
                updated_at = now,
            )

            val superseded = (currentCausal.activeRecordIds - nextCausal.activeRecordIds).toMutableSet()
            if (outcome == AuthIngestOutcome.ACCEPTED_SUPERSEDED) superseded += record.recordId
            if (superseded.isNotEmpty()) {
                sync_authQueries.supersedePendingAuthInboxRecords(
                    spaceId,
                    generation,
                    record.opaqueScopeId,
                    superseded,
                )
            }
            if (outcome != AuthIngestOutcome.DUPLICATE &&
                inboxStatus != AuthInboxStatus.REJECTED &&
                inboxStatus != AuthInboxStatus.SUPERSEDED
            ) {
                sync_authQueries.upsertAuthInbox(
                    space_id = spaceId,
                    generation = generation,
                    opaque_scope_id = record.opaqueScopeId,
                    record_id = record.recordId,
                    record_kind = record.kind.name,
                    actor_id = record.actorId,
                    seq = record.seq,
                    login_epoch = record.loginEpoch,
                    ciphertext_blob = wireEnvelope.copyOf(),
                    plaintext_sha256 = encrypted.plaintextSha256Hex,
                    status = inboxStatus.name,
                    ephemeral = ephemeralPolicy != null,
                    receive_by_millis = ephemeralPolicy?.receiveByMillis,
                    received_at = now,
                    local_guard_hmac = localGuardHmac,
                )
            }
            afterWriteHook?.invoke()

            val snapshot = AuthScopeSnapshot(
                spaceId = spaceId,
                generation = generation,
                opaqueScopeId = record.opaqueScopeId,
                status = nextCausal.status,
                causalState = nextCausal,
                appliedHeadId = existing?.appliedHeadId,
                appliedReceipt = existing?.appliedReceipt,
                updatedAtMillis = now,
            )
            AuthInboxIngestResult(outcome = outcome, inboxStatus = inboxStatus, scope = snapshot)
        }
    }

    /** Returns only persistent (non-ephemeral) pending inbox entries for the persistent sync consumer. */
    suspend fun pendingPersistentInbox(spaceId: String, generation: Long): List<StoredAuthInboxEntry> =
        handler.awaitList {
            sync_authQueries.listPendingPersistentInbox(spaceId, generation)
        }.map(::toInboxEntry)

    suspend fun pendingPersistentInbox(
        spaceId: String,
        generation: Long,
        opaqueScopeId: String,
    ): List<StoredAuthInboxEntry> =
        handler.awaitList {
            sync_authQueries.listPendingPersistentInboxForScope(spaceId, generation, opaqueScopeId)
        }.map(::toInboxEntry)

    /** Exact authenticated ciphertext evidence; at most the inbox/outbox pair for one identity. */
    internal suspend fun knowsBlob(
        spaceId: String,
        generation: Long,
        opaqueScopeId: String,
        recordId: String,
        oid: String,
    ): Boolean = handler.awaitList {
        sync_authQueries.knownAuthRecordWires(spaceId, generation, opaqueScopeId, recordId)
    }.any { mihon.data.sync.transport.gitBlobOid(it, oid.length) == oid }

    suspend fun inboxForScope(spaceId: String, generation: Long, opaqueScopeId: String): List<StoredAuthInboxEntry> =
        handler.awaitList {
            sync_authQueries.listAuthInboxForScope(spaceId, generation, opaqueScopeId)
        }.map(::toInboxEntry)

    suspend fun decryptInboxEntry(material: SyncSpaceMaterial, entry: StoredAuthInboxEntry): AuthSessionRecord {
        val encrypted = AuthSessionCryptoCodec.decodeWireEnvelope(entry.wireEnvelope)
        return AuthSessionCryptoCodec.decrypt(aeadEngine, material, encrypted)
    }

    /** Atomically records inbox consumption status and scope apply receipt (separate from native Prepared journal). */
    suspend fun recordApplyOutcome(
        spaceId: String,
        generation: Long,
        opaqueScopeId: String,
        recordId: String,
        inboxStatus: AuthInboxStatus,
        receipt: AuthApplyReceipt? = null,
        resolvedKeepingHeadId: String? = null,
    ) {
        val now = clock()
        handler.await(inTransaction = true) {
            sync_authQueries.updateAuthInboxStatus(inboxStatus.name, spaceId, generation, opaqueScopeId, recordId)
            val existing = sync_authQueries.getAuthScope(spaceId, generation, opaqueScopeId)
                .executeAsOneOrNull()
                ?.let(::toScopeSnapshot)
                ?: return@await
            val nextCausal = if (resolvedKeepingHeadId != null) {
                existing.causalState.resolveConflictKeeping(resolvedKeepingHeadId)
            } else {
                existing.causalState
            }
            val nextAppliedHead = if (inboxStatus == AuthInboxStatus.APPLIED) recordId else existing.appliedHeadId
            val nextReceipt = receipt ?: existing.appliedReceipt
            sync_authQueries.upsertAuthScope(
                space_id = spaceId,
                generation = generation,
                opaque_scope_id = opaqueScopeId,
                status = nextCausal.status.name,
                scope_revocation_watermark = nextCausal.scopeRevocationWatermark,
                causal_state_json = json.encodeToString(nextCausal),
                applied_head_id = nextAppliedHead,
                applied_receipt_json = nextReceipt?.let { json.encodeToString(it) },
                updated_at = now,
            )
        }
    }

    /**
     * Compacts superseded terminal outbox/inbox blobs while preserving revocation epochs and causal watermarks.
     */
    suspend fun compactScope(spaceId: String, generation: Long, opaqueScopeId: String): AuthScopeSnapshot? {
        val now = clock()
        return handler.await(inTransaction = true) {
            val existing = sync_authQueries.getAuthScope(spaceId, generation, opaqueScopeId)
                .executeAsOneOrNull()
                ?.let(::toScopeSnapshot)
                ?: return@await null
            val compacted = existing.causalState.compact()
            val retain = compacted.activeRecordIds.toList()
            if (retain.isEmpty()) {
                sync_authQueries.deleteAllPublishedOrDiscardedOutboxForScope(spaceId, generation, opaqueScopeId)
                sync_authQueries.deleteAllTerminalInboxForScope(spaceId, generation, opaqueScopeId)
            } else {
                sync_authQueries.deleteSupersededOutboxForScope(spaceId, generation, opaqueScopeId, retain)
                sync_authQueries.deleteSupersededInboxForScope(spaceId, generation, opaqueScopeId, retain)
            }
            sync_authQueries.upsertAuthScope(
                space_id = spaceId,
                generation = generation,
                opaque_scope_id = opaqueScopeId,
                status = compacted.status.name,
                scope_revocation_watermark = compacted.scopeRevocationWatermark,
                causal_state_json = json.encodeToString(compacted),
                applied_head_id = existing.appliedHeadId,
                applied_receipt_json = existing.appliedReceipt?.let { json.encodeToString(it) },
                updated_at = now,
            )
            existing.copy(
                status = compacted.status,
                causalState = compacted,
                updatedAtMillis = now,
            )
        }
    }

    /** Purges all auth records for a space/generation when keys change, space switches, or recovery resets. */
    suspend fun purgeSpace(spaceId: String, generation: Long) {
        handler.await(inTransaction = true) {
            sync_authQueries.deleteAuthOutboxForSpace(spaceId, generation)
            sync_authQueries.deleteAuthInboxForSpace(spaceId, generation)
            sync_authQueries.deleteAuthScopesForSpace(spaceId, generation)
        }
    }

    private fun toScopeSnapshot(row: tachiyomi.data.Sync_auth_scopes): AuthScopeSnapshot {
        val decoded = json.decodeFromString<AuthScopeCausalState>(row.causal_state_json)
        val causal = if (!decoded.status.paused && decoded.activeRecordIds.size > AUTH_MAX_PARENT_REFS) {
            decoded.copy(status = AuthScopeCausalStatus.PAUSED_CONFLICT_BUDGET)
        } else {
            decoded
        }
        return AuthScopeSnapshot(
            spaceId = row.space_id,
            generation = row.generation,
            opaqueScopeId = row.opaque_scope_id,
            status = causal.status,
            causalState = causal,
            appliedHeadId = row.applied_head_id,
            appliedReceipt = row.applied_receipt_json?.let { json.decodeFromString(it) },
            updatedAtMillis = row.updated_at,
        )
    }

    private fun toOutboxEntry(row: tachiyomi.data.Sync_auth_outbox): StoredAuthOutboxEntry = StoredAuthOutboxEntry(
        spaceId = row.space_id,
        generation = row.generation,
        opaqueScopeId = row.opaque_scope_id,
        recordId = row.record_id,
        kind = AuthRecordKind.valueOf(row.record_kind),
        actorId = row.actor_id,
        seq = row.seq,
        loginEpoch = row.login_epoch,
        wireEnvelope = row.ciphertext_blob.copyOf(),
        plaintextSha256 = row.plaintext_sha256,
        status = AuthOutboxStatus.valueOf(row.status),
        ephemeral = row.ephemeral,
        senderProcessSessionId = row.sender_process_session_id,
        receiveByMillis = row.receive_by_millis,
        createdAtMillis = row.created_at,
    )

    private fun toInboxEntry(row: tachiyomi.data.Sync_auth_inbox): StoredAuthInboxEntry = StoredAuthInboxEntry(
        spaceId = row.space_id,
        generation = row.generation,
        opaqueScopeId = row.opaque_scope_id,
        recordId = row.record_id,
        kind = AuthRecordKind.valueOf(row.record_kind),
        actorId = row.actor_id,
        seq = row.seq,
        loginEpoch = row.login_epoch,
        wireEnvelope = row.ciphertext_blob.copyOf(),
        plaintextSha256 = row.plaintext_sha256,
        status = AuthInboxStatus.valueOf(row.status),
        ephemeral = row.ephemeral,
        receiveByMillis = row.receive_by_millis,
        receivedAtMillis = row.received_at,
        localGuardHmac = row.local_guard_hmac,
    )
}
