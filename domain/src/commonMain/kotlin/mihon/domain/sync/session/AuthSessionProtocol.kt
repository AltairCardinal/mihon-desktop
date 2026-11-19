package mihon.domain.sync.session

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import mihon.domain.sync.crypto.SyncAeadCiphertext
import mihon.domain.sync.crypto.SyncAeadEngine
import mihon.domain.sync.crypto.SyncCryptoException
import mihon.domain.sync.crypto.SyncSecret
import mihon.domain.sync.crypto.SyncSpaceMaterial
import mihon.domain.sync.crypto.SyncSpaceProtection
import mihon.domain.sync.crypto.authenticationData
import okio.ByteString
import okio.ByteString.Companion.decodeBase64
import okio.ByteString.Companion.toByteString

const val AUTH_PROTOCOL_VERSION = 1
const val AUTH_MAX_PLAINTEXT_BYTES = 64 * 1024
const val AUTH_MAX_COOKIES = 256
const val AUTH_MAX_RECORD_BYTES = 128 * 1024
const val AUTH_MAX_CONFLICT_HEADS = 8
const val AUTH_MAX_REVOKED_EPOCHS = 256
const val AUTH_MAX_ACTOR_WATERMARKS = 256
const val AUTH_MAX_PARENT_REFS = 32
const val AUTH_MAX_CAUSAL_RECORDS = 2_048
const val AUTH_MAX_CAUSAL_PARENT_REFERENCES = 8_192
const val AUTH_MAX_EPHEMERAL_WINDOW_MS = 5 * 60 * 1000L

@Serializable
enum class AuthRecordKind {
    SESSION,
    REVOKE,
}

@Serializable
enum class AuthMaterialKind {
    PERSISTENT_COOKIE,
    SESSION_COOKIE,
    ACCESS_TOKEN,
    STORAGE,
}

@Serializable
data class AuthMaterialItem(
    val kind: AuthMaterialKind,
    val name: String,
    val value: String,
    val domain: String,
    val hostOnly: Boolean,
    val path: String,
    val expiresAtMillis: Long? = null,
    val secure: Boolean = false,
    val httpOnly: Boolean = false,
    val sameSite: String = "UNSPECIFIED",
    val origin: String? = null,
) {
    override fun toString(): String = "AuthMaterialItem(<redacted>)"
}

@Serializable
sealed interface AuthExpiryPolicy {
    @Serializable
    data object Persistent : AuthExpiryPolicy

    @Serializable
    data class EphemeralSession(
        val senderProcessSessionId: String,
        val capturedAtMillis: Long,
        val receiveByMillis: Long,
    ) : AuthExpiryPolicy {
        override fun toString(): String = "EphemeralSession(<redacted>)"
    }
}

data class AuthSessionRecord(
    val authVersion: Int = AUTH_PROTOCOL_VERSION,
    val recordId: String,
    val opaqueScopeId: String,
    val scopeId: String,
    val adapterId: String,
    val adapterVersion: Int,
    val accountIdentity: SourceSessionAccountIdentity,
    val loginEpoch: String,
    val actorId: String,
    val seq: Long,
    val parentRefs: List<String>,
    val kind: AuthRecordKind,
    val revokedEpochs: Set<String> = emptySet(),
    val revocationWatermark: Long = 0L,
    val expiryPolicy: AuthExpiryPolicy = AuthExpiryPolicy.Persistent,
    val recordedAtMillis: Long = 0L,
    val materials: List<AuthMaterialItem> = emptyList(),
) {
    override fun toString(): String =
        "AuthSessionRecord(version=$authVersion, kind=$kind, actorId=$actorId, seq=$seq, materials=${materials.size})"
}

data class AuthSubkeys(
    val encryptionKey: SyncSecret,
    val namingKey: SyncSecret,
) {
    override fun toString(): String = "AuthSubkeys(<redacted>)"
}

class AuthEncryptedRecord(
    val authVersion: Int,
    val spaceId: String,
    val generation: Long,
    val opaqueScopeId: String,
    val recordId: String,
    val kind: AuthRecordKind,
    val plaintextSha256Hex: String,
    ciphertextBytes: ByteArray,
) {
    private val bytes = ciphertextBytes.copyOf()
    val ciphertext: ByteArray get() = bytes.copyOf()

    init {
        if (bytes.size > AUTH_MAX_RECORD_BYTES) {
            throw SyncCryptoException("encrypted auth record exceeds size limit")
        }
    }

    override fun equals(other: Any?): Boolean = other is AuthEncryptedRecord &&
        authVersion == other.authVersion &&
        spaceId == other.spaceId &&
        generation == other.generation &&
        opaqueScopeId == other.opaqueScopeId &&
        recordId == other.recordId &&
        kind == other.kind &&
        plaintextSha256Hex == other.plaintextSha256Hex &&
        bytes.contentEquals(other.bytes)

    override fun hashCode(): Int {
        var result = authVersion
        result = 31 * result + spaceId.hashCode()
        result = 31 * result + generation.hashCode()
        result = 31 * result + opaqueScopeId.hashCode()
        result = 31 * result + recordId.hashCode()
        result = 31 * result + kind.hashCode()
        result = 31 * result + plaintextSha256Hex.hashCode()
        result = 31 * result + bytes.contentHashCode()
        return result
    }

    override fun toString(): String =
        "AuthEncryptedRecord(v=$authVersion, kind=$kind, bytes=${bytes.size})"
}

enum class AuthScopeCausalStatus {
    READY,
    CONFLICT_PENDING_USER,
    PAUSED_CONFLICT_BUDGET,
    PAUSED_REVOCATION_BUDGET,
    PAUSED_WATERMARK_BUDGET,
    PAUSED_CAUSAL_BUDGET,
    ;

    val paused: Boolean get() = this != READY && this != CONFLICT_PENDING_USER
}

@Serializable
data class AuthHeadSummary(
    val recordId: String,
    val actorId: String,
    val seq: Long,
    val loginEpoch: String,
    val kind: AuthRecordKind,
    val accountKnown: Boolean,
    val accountDigestHex: String?,
    val parentRefs: List<String>,
    val recordedAtMillis: Long,
) {
    override fun toString(): String = "AuthHeadSummary(recordId=$recordId, kind=$kind, seq=$seq)"
}

enum class AuthIngestOutcome {
    ACCEPTED_ACTIVE,
    ACCEPTED_CONFLICT,
    ACCEPTED_REVOKED,
    ACCEPTED_SUPERSEDED,
    DUPLICATE,
    REJECTED_CAUSAL_CYCLE,
    REJECTED_REVOKED_EPOCH,
    REJECTED_EPHEMERAL_EXPIRED,
    REJECTED_BUDGET_PAUSED,
}

@Serializable
data class AuthScopeCausalState(
    val heads: Map<String, AuthHeadSummary> = emptyMap(),
    val revokedEpochs: Set<String> = emptySet(),
    val actorWatermarks: Map<String, Long> = emptyMap(),
    val scopeRevocationWatermark: Long = 0L,
    val seenRecordIds: Set<String> = emptySet(),
    val seenRecordEpochs: Map<String, String> = emptyMap(),
    val unacknowledgedRevokeIds: Set<String> = emptySet(),
    val status: AuthScopeCausalStatus = AuthScopeCausalStatus.READY,
    val parentRefsByRecord: Map<String, List<String>> = emptyMap(),
    val revokedParentIds: Set<String> = emptySet(),
) {
    val activeRecordIds: Set<String> get() = heads.keys + unacknowledgedRevokeIds

    fun needsLegacyParentProof(recordId: String): Boolean =
        recordId in seenRecordIds && recordId !in parentRefsByRecord && recordId !in heads

    fun ingest(
        record: AuthSessionRecord,
        nowMillis: Long = 0L,
        verifiedLegacyReplay: Boolean = false,
    ): Pair<AuthScopeCausalState, AuthIngestOutcome> {
        if (status.paused) return this to AuthIngestOutcome.REJECTED_BUDGET_PAUSED
        if (activeRecordIds.size > AUTH_MAX_PARENT_REFS) return pause(AuthScopeCausalStatus.PAUSED_CONFLICT_BUDGET)
        val knownRecord = record.recordId in seenRecordIds || record.recordId in heads
        if (!knownRecord && (
                parentRefsByRecord[record.recordId]?.let { it != record.parentRefs } == true ||
                    seenRecordEpochs[record.recordId]?.let { it != record.loginEpoch } == true
                )
        ) {
            throw SyncCryptoException("auth record contradicts authenticated causal evidence")
        }
        val legacyReplay = verifiedLegacyReplay && needsLegacyParentProof(record.recordId)
        if (knownRecord && !legacyReplay) {
            val outcome = if (record.kind == AuthRecordKind.SESSION && record.loginEpoch in revokedEpochs) {
                AuthIngestOutcome.REJECTED_REVOKED_EPOCH
            } else {
                AuthIngestOutcome.DUPLICATE
            }
            return this to outcome
        }
        if (!knownRecord && seenRecordIds.size >= AUTH_MAX_CAUSAL_RECORDS) {
            return pause(AuthScopeCausalStatus.PAUSED_CAUSAL_BUDGET)
        }
        if (record.actorId !in actorWatermarks && actorWatermarks.size >= AUTH_MAX_ACTOR_WATERMARKS) {
            return pause(AuthScopeCausalStatus.PAUSED_WATERMARK_BUDGET)
        }

        val revoke = record.kind == AuthRecordKind.REVOKE
        val nextRevokedEpochs = when {
            revoke -> revokedEpochs + record.revokedEpochs + record.parentRefs.mapNotNull(seenRecordEpochs::get)
            record.recordId in revokedParentIds -> revokedEpochs + record.loginEpoch
            else -> revokedEpochs
        }
        if (nextRevokedEpochs.size > AUTH_MAX_REVOKED_EPOCHS) {
            return pause(AuthScopeCausalStatus.PAUSED_REVOCATION_BUDGET)
        }

        val observed = copy(
            actorWatermarks =
            actorWatermarks + (record.actorId to maxOf(actorWatermarks[record.actorId] ?: 0L, record.seq)),
            seenRecordIds = seenRecordIds + record.recordId,
            seenRecordEpochs = if (record.loginEpoch.isNotBlank()) {
                seenRecordEpochs + (record.recordId to record.loginEpoch)
            } else {
                seenRecordEpochs
            },
        )
        val policy = record.expiryPolicy
        if (policy is AuthExpiryPolicy.EphemeralSession && nowMillis > 0L && nowMillis >= policy.receiveByMillis &&
            record.loginEpoch !in nextRevokedEpochs
        ) {
            return observed to AuthIngestOutcome.REJECTED_EPHEMERAL_EXPIRED
        }
        val revokedSession = !revoke && record.loginEpoch in nextRevokedEpochs
        val legacyInactive = legacyReplay && record.recordId !in activeRecordIds

        // Rows written by older versions still carry direct parents on their surviving heads.
        val priorParents = heads.values.associate { it.recordId to it.parentRefs } + parentRefsByRecord
        if (wouldCreateCycle(record.recordId, record.parentRefs, priorParents)) {
            return this to AuthIngestOutcome.REJECTED_CAUSAL_CYCLE
        }
        val nextParents = priorParents + (record.recordId to record.parentRefs.toList())
        if (nextParents.size > AUTH_MAX_CAUSAL_RECORDS ||
            nextParents.values.sumOf { it.size } > AUTH_MAX_CAUSAL_PARENT_REFERENCES
        ) {
            return pause(AuthScopeCausalStatus.PAUSED_CAUSAL_BUDGET)
        }

        // A reference supersedes its parent even if that parent has never been downloaded.
        // Keep the parents of dominated records too, so a late intermediate proves its older ancestors.
        val superseded = nextParents.values.flatMapTo(mutableSetOf()) { it }
        val proposedHeads = if (revoke || revokedSession || legacyInactive) {
            heads
        } else {
            heads + (record.recordId to record.headSummary())
        }
        val nextHeads = proposedHeads.filterValues { it.recordId !in superseded && it.loginEpoch !in nextRevokedEpochs }
        if (nextHeads.size > AUTH_MAX_CONFLICT_HEADS) return pause(AuthScopeCausalStatus.PAUSED_CONFLICT_BUDGET)

        val proposedRevokes = if (revoke && !legacyInactive) {
            unacknowledgedRevokeIds + record.recordId
        } else {
            unacknowledgedRevokeIds
        }
        val nextRevokes = proposedRevokes - superseded
        if (nextHeads.size + nextRevokes.size > AUTH_MAX_PARENT_REFS) {
            return pause(AuthScopeCausalStatus.PAUSED_CONFLICT_BUDGET)
        }
        val nextStatus = statusFor(nextHeads, nextRevokes)
        val next = observed.copy(
            heads = nextHeads,
            revokedEpochs = nextRevokedEpochs,
            scopeRevocationWatermark = if (revoke) {
                maxOf(scopeRevocationWatermark, record.revocationWatermark)
            } else {
                scopeRevocationWatermark
            },
            unacknowledgedRevokeIds = nextRevokes,
            status = nextStatus,
            parentRefsByRecord = nextParents,
            revokedParentIds = if (revoke) revokedParentIds + record.parentRefs else revokedParentIds,
        )
        val outcome = when {
            revokedSession -> AuthIngestOutcome.REJECTED_REVOKED_EPOCH
            legacyInactive || record.recordId in superseded -> AuthIngestOutcome.ACCEPTED_SUPERSEDED
            legacyReplay -> AuthIngestOutcome.DUPLICATE
            nextStatus == AuthScopeCausalStatus.CONFLICT_PENDING_USER -> AuthIngestOutcome.ACCEPTED_CONFLICT
            revoke -> AuthIngestOutcome.ACCEPTED_REVOKED
            else -> AuthIngestOutcome.ACCEPTED_ACTIVE
        }
        return next to outcome
    }

    /** Authenticated index proof carries causal facts, never material heads or body receipts. */
    fun mergeEvidence(evidence: AuthScopeCausalState): AuthScopeCausalState {
        if (status.paused) return this
        val parents = parentRefsByRecord.toMutableMap()
        evidence.parentRefsByRecord.forEach { (id, refs) ->
            if (parents[id]?.let { it != refs } == true) throw SyncCryptoException("auth parent evidence equivocation")
            parents[id] = refs
        }
        val epochs = seenRecordEpochs.toMutableMap()
        evidence.seenRecordEpochs.filterValues { it.isNotBlank() }.forEach { (id, epoch) ->
            if (epochs[id]?.let { it != epoch } == true) throw SyncCryptoException("auth epoch evidence equivocation")
            epochs[id] = epoch
        }
        if (parents.size > AUTH_MAX_CAUSAL_RECORDS || epochs.size > AUTH_MAX_CAUSAL_RECORDS ||
            parents.values.any { it.size > AUTH_MAX_PARENT_REFS } ||
            parents.values.sumOf { it.size } > AUTH_MAX_CAUSAL_PARENT_REFERENCES
        ) {
            return copy(status = AuthScopeCausalStatus.PAUSED_CAUSAL_BUDGET)
        }
        parents.forEach { (id, refs) ->
            if (wouldCreateCycle(id, refs, parents)) throw SyncCryptoException("auth causal evidence cycle")
        }
        val revokedParents = revokedParentIds + evidence.revokedParentIds
        if (revokedParents.size >
            AUTH_MAX_CAUSAL_PARENT_REFERENCES
        ) {
            return copy(status = AuthScopeCausalStatus.PAUSED_CAUSAL_BUDGET)
        }
        val revoked = revokedEpochs + evidence.revokedEpochs + revokedParents.mapNotNull(epochs::get)
        if (revoked.size > AUTH_MAX_REVOKED_EPOCHS) return copy(status = AuthScopeCausalStatus.PAUSED_REVOCATION_BUDGET)
        val actors = actorWatermarks.toMutableMap()
        evidence.actorWatermarks.forEach { (actor, seq) -> actors[actor] = maxOf(actors[actor] ?: 0L, seq) }
        if (actors.size > AUTH_MAX_ACTOR_WATERMARKS) return copy(status = AuthScopeCausalStatus.PAUSED_WATERMARK_BUDGET)
        val superseded = parents.values.flatten().toSet()
        val survivingHeads = heads.filterValues { it.recordId !in superseded && it.loginEpoch !in revoked }
        val survivingRevokes = unacknowledgedRevokeIds - superseded
        return copy(
            heads = survivingHeads, unacknowledgedRevokeIds = survivingRevokes,
            parentRefsByRecord = parents, seenRecordEpochs = epochs, revokedParentIds = revokedParents,
            revokedEpochs = revoked, actorWatermarks = actors,
            scopeRevocationWatermark = maxOf(scopeRevocationWatermark, evidence.scopeRevocationWatermark),
            status = statusFor(survivingHeads, survivingRevokes),
        )
    }

    /** Reclaims rejected observations while retaining accepted causal and revocation evidence. */
    fun compact(): AuthScopeCausalState {
        val retainedIds = activeRecordIds + parentRefsByRecord.keys
        return copy(
            seenRecordIds = seenRecordIds.intersect(retainedIds),
            seenRecordEpochs = seenRecordEpochs.filterKeys { it in retainedIds },
        )
    }

    fun resolveConflictKeeping(selectedRecordId: String): AuthScopeCausalState {
        val chosen = heads[selectedRecordId] ?: return this
        return copy(
            heads = mapOf(selectedRecordId to chosen),
            unacknowledgedRevokeIds = emptySet(),
            status = AuthScopeCausalStatus.READY,
        )
    }

    private fun pause(reason: AuthScopeCausalStatus) =
        copy(status = reason) to AuthIngestOutcome.REJECTED_BUDGET_PAUSED

    private fun statusFor(heads: Map<String, AuthHeadSummary>, revokes: Set<String>): AuthScopeCausalStatus =
        if (heads.size > 1 || (heads.isNotEmpty() && revokes.isNotEmpty())) {
            AuthScopeCausalStatus.CONFLICT_PENDING_USER
        } else {
            AuthScopeCausalStatus.READY
        }

    private fun wouldCreateCycle(
        recordId: String,
        parentRefs: List<String>,
        priorParents: Map<String, List<String>>,
    ): Boolean {
        val visited = mutableSetOf<String>()
        val pending = ArrayDeque(parentRefs)
        while (pending.isNotEmpty()) {
            val parent = pending.removeLast()
            if (parent == recordId) return true
            if (visited.add(parent)) pending.addAll(priorParents[parent].orEmpty())
        }
        return false
    }

    private fun AuthSessionRecord.headSummary() = AuthHeadSummary(
        recordId = recordId,
        actorId = actorId,
        seq = seq,
        loginEpoch = loginEpoch,
        kind = kind,
        accountKnown = accountIdentity is SourceSessionAccountIdentity.Known,
        accountDigestHex = (accountIdentity as? SourceSessionAccountIdentity.Known)?.let {
            it.id.encodeToByteArray().toByteString().sha256().hex()
        },
        parentRefs = parentRefs.toList(),
        recordedAtMillis = recordedAtMillis,
    )
}

object AuthSessionCryptoCodec {
    private val json = Json {
        ignoreUnknownKeys = false
        encodeDefaults = true
    }

    private val idPattern = Regex("[A-Za-z0-9_-]{1,128}")
    private val hex64Pattern = Regex("[0-9a-f]{64}")

    fun deriveSubkeys(material: SyncSpaceMaterial): AuthSubkeys {
        val secret = requirePasswordSecret(material)
        val salt = material.descriptor.authenticationData(
            "mihon-sync-auth-v1-kdf",
            AUTH_PROTOCOL_VERSION.toString(),
        )
        val ikmBytes = secret.bytes
        val prkBytes = hmacSha256(salt, ikmBytes)
        val encBytes = hkdfExpand32(prkBytes, "mihon-sync-auth-v1-aead")
        val nameBytes = hkdfExpand32(prkBytes, "mihon-sync-auth-v1-scope-id")
        return try {
            AuthSubkeys(
                encryptionKey = SyncSecret.fromBytes(encBytes),
                namingKey = SyncSecret.fromBytes(nameBytes),
            )
        } finally {
            ikmBytes.fill(0)
            prkBytes.fill(0)
            encBytes.fill(0)
            nameBytes.fill(0)
        }
    }

    fun opaqueScopeId(namingKey: SyncSecret, canonicalScopeKey: String): String {
        if (canonicalScopeKey.isBlank() || canonicalScopeKey.length > 2048) {
            throw SyncCryptoException("invalid canonical scope key")
        }
        val keyBytes = namingKey.bytes
        return try {
            hmacSha256(keyBytes, canonicalScopeKey.encodeToByteArray()).toByteString().hex()
        } finally {
            keyBytes.fill(0)
        }
    }

    fun encrypt(
        engine: SyncAeadEngine,
        material: SyncSpaceMaterial,
        record: AuthSessionRecord,
    ): AuthEncryptedRecord {
        val subkeys = deriveSubkeys(material)
        validateRecord(record)
        val payload = AuthRecordPayloadDto.fromRecord(record)
        val plaintext = json.encodeToString(payload).encodeToByteArray()
        if (plaintext.size > AUTH_MAX_PLAINTEXT_BYTES) {
            throw SyncCryptoException("auth plaintext exceeds 64 KiB limit")
        }
        val aad = recordAad(
            material = material,
            opaqueScopeId = record.opaqueScopeId,
            recordId = record.recordId,
            kind = record.kind,
        )
        val digestHex = engine.sha256(plaintext).toByteString().hex()
        val ciphertext = engine.encrypt(subkeys.encryptionKey, plaintext, aad).bytes
        if (ciphertext.size > AUTH_MAX_RECORD_BYTES) {
            throw SyncCryptoException("auth ciphertext exceeds 128 KiB limit")
        }
        return AuthEncryptedRecord(
            authVersion = AUTH_PROTOCOL_VERSION,
            spaceId = material.descriptor.spaceId,
            generation = material.descriptor.generation,
            opaqueScopeId = record.opaqueScopeId,
            recordId = record.recordId,
            kind = record.kind,
            plaintextSha256Hex = digestHex,
            ciphertextBytes = ciphertext,
        )
    }

    fun decrypt(
        engine: SyncAeadEngine,
        material: SyncSpaceMaterial,
        encrypted: AuthEncryptedRecord,
    ): AuthSessionRecord {
        val subkeys = deriveSubkeys(material)
        if (encrypted.authVersion != AUTH_PROTOCOL_VERSION) {
            throw SyncCryptoException("unsupported auth protocol version")
        }
        if (encrypted.spaceId != material.descriptor.spaceId ||
            encrypted.generation != material.descriptor.generation
        ) {
            throw SyncCryptoException("auth record space binding mismatch")
        }
        if (!hex64Pattern.matches(encrypted.opaqueScopeId) || !idPattern.matches(encrypted.recordId)) {
            throw SyncCryptoException("malformed auth record identifiers")
        }
        val aad = recordAad(
            material = material,
            opaqueScopeId = encrypted.opaqueScopeId,
            recordId = encrypted.recordId,
            kind = encrypted.kind,
        )
        val plaintext = try {
            engine.decrypt(subkeys.encryptionKey, SyncAeadCiphertext(encrypted.ciphertext), aad)
        } catch (e: SyncCryptoException) {
            throw e
        } catch (e: Exception) {
            throw SyncCryptoException("auth record decryption failed", e)
        }
        if (plaintext.size > AUTH_MAX_PLAINTEXT_BYTES) {
            throw SyncCryptoException("decrypted auth plaintext exceeds limit")
        }
        val actualDigest = engine.sha256(plaintext).toByteString().hex()
        if (actualDigest != encrypted.plaintextSha256Hex) {
            throw SyncCryptoException("auth plaintext digest mismatch")
        }
        val dto = try {
            json.decodeFromString<AuthRecordPayloadDto>(plaintext.decodeToString(throwOnInvalidSequence = true))
        } catch (e: Exception) {
            throw SyncCryptoException("malformed auth record payload", e)
        }
        val record = dto.toRecord()
        validateRecord(record)
        if (record.authVersion != encrypted.authVersion ||
            record.opaqueScopeId != encrypted.opaqueScopeId ||
            record.recordId != encrypted.recordId ||
            record.kind != encrypted.kind
        ) {
            throw SyncCryptoException("authenticated auth payload differs from outer envelope")
        }
        return record
    }

    fun encodeWireEnvelope(encrypted: AuthEncryptedRecord): ByteArray {
        val dto = AuthWireEnvelopeDto(
            authVersion = encrypted.authVersion,
            spaceId = encrypted.spaceId,
            generation = encrypted.generation,
            opaqueScopeId = encrypted.opaqueScopeId,
            recordId = encrypted.recordId,
            kind = encrypted.kind.name,
            plaintextSha256Hex = encrypted.plaintextSha256Hex,
            ciphertextBase64 = encrypted.ciphertext.toByteString().base64(),
        )
        val bytes = json.encodeToString(dto).encodeToByteArray()
        if (bytes.size > AUTH_MAX_RECORD_BYTES) {
            throw SyncCryptoException("wire auth envelope exceeds 128 KiB limit")
        }
        return bytes
    }

    fun decodeWireEnvelope(bytes: ByteArray): AuthEncryptedRecord {
        if (bytes.isEmpty() || bytes.size > AUTH_MAX_RECORD_BYTES) {
            throw SyncCryptoException("wire auth envelope size invalid")
        }
        val root: JsonObject = try {
            json.parseToJsonElement(bytes.decodeToString(throwOnInvalidSequence = true)).jsonObject
        } catch (e: Exception) {
            throw SyncCryptoException("malformed wire auth envelope", e)
        }
        val expectedKeys = setOf(
            "authVersion",
            "spaceId",
            "generation",
            "opaqueScopeId",
            "recordId",
            "kind",
            "plaintextSha256Hex",
            "ciphertextBase64",
        )
        if (root.keys != expectedKeys) {
            throw SyncCryptoException("unexpected fields in wire auth envelope")
        }
        return try {
            val authVersion = root.getValue("authVersion").jsonPrimitive.int
            val spaceId = root.getValue("spaceId").jsonPrimitive.content
            val generation = root.getValue("generation").jsonPrimitive.long
            val opaqueScopeId = root.getValue("opaqueScopeId").jsonPrimitive.content
            val recordId = root.getValue("recordId").jsonPrimitive.content
            val kind = AuthRecordKind.valueOf(root.getValue("kind").jsonPrimitive.content)
            val digestHex = root.getValue("plaintextSha256Hex").jsonPrimitive.content
            val encodedCipher = root.getValue("ciphertextBase64").jsonPrimitive.content
            val decodedCipher = encodedCipher.decodeBase64()
                ?: throw SyncCryptoException("invalid base64 ciphertext")
            if (decodedCipher.base64() != encodedCipher) {
                throw SyncCryptoException("non-canonical base64 ciphertext")
            }
            if (!hex64Pattern.matches(digestHex)) {
                throw SyncCryptoException("invalid digest hex")
            }
            AuthEncryptedRecord(
                authVersion = authVersion,
                spaceId = spaceId,
                generation = generation,
                opaqueScopeId = opaqueScopeId,
                recordId = recordId,
                kind = kind,
                plaintextSha256Hex = digestHex,
                ciphertextBytes = decodedCipher.toByteArray(),
            )
        } catch (e: SyncCryptoException) {
            throw e
        } catch (e: Exception) {
            throw SyncCryptoException("invalid wire auth envelope fields", e)
        }
    }

    internal fun validateRecord(record: AuthSessionRecord) {
        if (record.authVersion != AUTH_PROTOCOL_VERSION) {
            throw SyncCryptoException("unsupported auth version")
        }
        if (!idPattern.matches(record.recordId) || !idPattern.matches(record.actorId)) {
            throw SyncCryptoException("invalid auth record or actor id")
        }
        if (!hex64Pattern.matches(record.opaqueScopeId)) {
            throw SyncCryptoException("invalid opaque scope id")
        }
        if (record.scopeId.isBlank() || record.scopeId.length > 512) {
            throw SyncCryptoException("invalid scope id")
        }
        if (record.adapterId.isBlank() || record.adapterId.length > 128 || record.adapterVersion <= 0) {
            throw SyncCryptoException("invalid adapter identity")
        }
        if (record.seq <= 0L || record.revocationWatermark < 0L || record.recordedAtMillis < 0L) {
            throw SyncCryptoException("invalid auth sequence or timestamp")
        }
        if (record.parentRefs.size > AUTH_MAX_PARENT_REFS || record.parentRefs.any { !idPattern.matches(it) }) {
            throw SyncCryptoException("invalid parent refs")
        }
        if (record.materials.size > AUTH_MAX_COOKIES) {
            throw SyncCryptoException("auth materials exceed 256 limit")
        }
        if (record.revokedEpochs.size > AUTH_MAX_REVOKED_EPOCHS ||
            record.revokedEpochs.any { it.isBlank() || it.length > 128 }
        ) {
            throw SyncCryptoException("invalid revoked epochs")
        }
        when (record.kind) {
            AuthRecordKind.SESSION -> {
                if (record.loginEpoch.isBlank() || record.loginEpoch.length > 128) {
                    throw SyncCryptoException("session record requires loginEpoch")
                }
            }
            AuthRecordKind.REVOKE -> {
                if (record.materials.isNotEmpty()) {
                    throw SyncCryptoException("revoke record must not carry credential materials")
                }
                if (record.revokedEpochs.isEmpty() && record.revocationWatermark == 0L && record.parentRefs.isEmpty()) {
                    throw SyncCryptoException("revoke record must reference revoked epoch, parent, or watermark")
                }
            }
        }
        val policy = record.expiryPolicy
        if (policy is AuthExpiryPolicy.EphemeralSession) {
            if (policy.senderProcessSessionId.isBlank() || policy.senderProcessSessionId.length > 128 ||
                policy.capturedAtMillis < 0L ||
                policy.receiveByMillis < policy.capturedAtMillis ||
                policy.receiveByMillis - policy.capturedAtMillis > AUTH_MAX_EPHEMERAL_WINDOW_MS
            ) {
                throw SyncCryptoException("invalid ephemeral session window")
            }
        }
    }

    private fun requirePasswordSecret(material: SyncSpaceMaterial): SyncSecret {
        if (material.descriptor.protection !is SyncSpaceProtection.Password || material.secret == null) {
            throw SyncCryptoException("auth-v1 requires password-protected space")
        }
        return material.secret
    }

    private fun recordAad(
        material: SyncSpaceMaterial,
        opaqueScopeId: String,
        recordId: String,
        kind: AuthRecordKind,
    ): ByteArray = material.descriptor.authenticationData(
        "mihon-sync-auth-v1",
        AUTH_PROTOCOL_VERSION.toString(),
        opaqueScopeId,
        recordId,
        kind.name,
    )

    private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray =
        ByteString.of(*data).hmacSha256(ByteString.of(*key)).toByteArray()

    private fun hkdfExpand32(prk: ByteArray, info: String): ByteArray {
        val infoBytes = info.encodeToByteArray()
        val input = ByteArray(infoBytes.size + 1)
        infoBytes.copyInto(input)
        input[infoBytes.size] = 0x01
        return hmacSha256(prk, input)
    }

    @Serializable
    private data class AuthWireEnvelopeDto(
        val authVersion: Int,
        val spaceId: String,
        val generation: Long,
        val opaqueScopeId: String,
        val recordId: String,
        val kind: String,
        val plaintextSha256Hex: String,
        val ciphertextBase64: String,
    )

    @Serializable
    private data class AuthRecordPayloadDto(
        val authVersion: Int,
        val recordId: String,
        val opaqueScopeId: String,
        val scopeId: String,
        val adapterId: String,
        val adapterVersion: Int,
        val accountKnown: Boolean,
        val accountId: String? = null,
        val loginEpoch: String,
        val actorId: String,
        val seq: Long,
        val parentRefs: List<String>,
        val kind: AuthRecordKind,
        val revokedEpochs: List<String> = emptyList(),
        val revocationWatermark: Long = 0L,
        val expiryPolicy: AuthExpiryPolicy = AuthExpiryPolicy.Persistent,
        val recordedAtMillis: Long = 0L,
        val materials: List<AuthMaterialItem> = emptyList(),
    ) {
        fun toRecord(): AuthSessionRecord = AuthSessionRecord(
            authVersion = authVersion,
            recordId = recordId,
            opaqueScopeId = opaqueScopeId,
            scopeId = scopeId,
            adapterId = adapterId,
            adapterVersion = adapterVersion,
            accountIdentity = if (accountKnown) {
                SourceSessionAccountIdentity.Known(accountId ?: throw SyncCryptoException("missing known account id"))
            } else {
                SourceSessionAccountIdentity.Unknown
            },
            loginEpoch = loginEpoch,
            actorId = actorId,
            seq = seq,
            parentRefs = parentRefs,
            kind = kind,
            revokedEpochs = revokedEpochs.toSet(),
            revocationWatermark = revocationWatermark,
            expiryPolicy = expiryPolicy,
            recordedAtMillis = recordedAtMillis,
            materials = materials,
        )

        companion object {
            fun fromRecord(record: AuthSessionRecord): AuthRecordPayloadDto = AuthRecordPayloadDto(
                authVersion = record.authVersion,
                recordId = record.recordId,
                opaqueScopeId = record.opaqueScopeId,
                scopeId = record.scopeId,
                adapterId = record.adapterId,
                adapterVersion = record.adapterVersion,
                accountKnown = record.accountIdentity is SourceSessionAccountIdentity.Known,
                accountId = (record.accountIdentity as? SourceSessionAccountIdentity.Known)?.id,
                loginEpoch = record.loginEpoch,
                actorId = record.actorId,
                seq = record.seq,
                parentRefs = record.parentRefs,
                kind = record.kind,
                revokedEpochs = record.revokedEpochs.sorted(),
                revocationWatermark = record.revocationWatermark,
                expiryPolicy = record.expiryPolicy,
                recordedAtMillis = record.recordedAtMillis,
                materials = record.materials,
            )
        }
    }
}
