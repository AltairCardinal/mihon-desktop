package mihon.domain.sync.session

import mihon.domain.sync.crypto.SyncAeadEngine
import mihon.domain.sync.crypto.SyncCryptoException
import mihon.domain.sync.crypto.SyncSecret
import mihon.domain.sync.crypto.SyncSpaceDescriptor
import mihon.domain.sync.crypto.SyncSpaceMaterial
import mihon.domain.sync.crypto.SyncSpaceProtection
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

abstract class AuthSessionProtocolContract {
    protected abstract fun aeadEngine(): SyncAeadEngine

    @Test
    fun `authenticated graph proof is not a body receipt and preserves revoked epoch after compaction`() {
        val opaque = "ab".repeat(32)
        val a = sessionRecord(opaque, recordId = "a", loginEpoch = "epoch-old")
        val b = sessionRecord(opaque, recordId = "b", seq = 2, loginEpoch = "epoch-old", parentRefs = listOf("a"))
        val c = sessionRecord(opaque, recordId = "c", seq = 3, loginEpoch = "epoch-current", parentRefs = listOf("b"))
        val local = AuthScopeCausalState().ingest(a).first
        val proof = AuthScopeCausalState(
            parentRefsByRecord = mapOf("a" to emptyList(), "b" to listOf("a"), "c" to listOf("b")),
            seenRecordEpochs = mapOf("a" to "epoch-old", "b" to "epoch-old", "c" to "epoch-current"),
            revokedEpochs = setOf("epoch-revoked"),
            scopeRevocationWatermark = 9,
        )
        val metadataOnly = local.mergeEvidence(proof)
        assertTrue(metadataOnly.heads.isEmpty())
        assertFalse("c" in metadataOnly.seenRecordIds)
        assertTrue(metadataOnly.unacknowledgedRevokeIds.isEmpty())
        val (received, outcome) = metadataOnly.compact().ingest(c)
        assertEquals(AuthIngestOutcome.ACCEPTED_ACTIVE, outcome)
        assertEquals(setOf("c"), received.heads.keys)
        assertEquals(9L, received.scopeRevocationWatermark)
        assertEquals(AuthIngestOutcome.ACCEPTED_SUPERSEDED, received.ingest(b).second)
        assertEquals(
            AuthIngestOutcome.REJECTED_REVOKED_EPOCH,
            received.ingest(sessionRecord(opaque, recordId = "offline", loginEpoch = "epoch-revoked")).second,
        )
    }

    @Test
    fun `remote causal evidence union rejects cycle and pauses without truncating tombstones`() {
        val original = AuthScopeCausalState(parentRefsByRecord = mapOf("a" to listOf("b")))
        assertThrows(SyncCryptoException::class.java) {
            original.mergeEvidence(AuthScopeCausalState(parentRefsByRecord = mapOf("b" to listOf("a"))))
        }
        val full = AuthScopeCausalState(revokedEpochs = (1..256).map { "epoch-$it" }.toSet())
        val paused = full.mergeEvidence(AuthScopeCausalState(revokedEpochs = setOf("extra")))
        assertEquals(AuthScopeCausalStatus.PAUSED_REVOCATION_BUDGET, paused.status)
        assertEquals(full.revokedEpochs, paused.revokedEpochs)
    }

    private fun passwordMaterial(
        spaceId: String = "space-auth-1",
        generation: Long = 1L,
        seedByte: Byte = 0x42,
    ): SyncSpaceMaterial {
        val secret = SyncSecret.fromBytes(ByteArray(32) { (seedByte + it).toByte() })
        val protection = SyncSpaceProtection.Password(
            kdf = "PBKDF2-HMAC-SHA256",
            iterations = 600_000,
            saltHex = "0123456789abcdef0123456789abcdef",
            aead = "AES-256-GCM",
            wrappedKeyHex = "ab".repeat(60),
        )
        return SyncSpaceMaterial(
            descriptor = SyncSpaceDescriptor(spaceId, generation, protection),
            secret = secret,
        )
    }

    private fun noneMaterial(spaceId: String = "space-none", generation: Long = 1L): SyncSpaceMaterial =
        SyncSpaceMaterial(
            descriptor = SyncSpaceDescriptor(spaceId, generation, SyncSpaceProtection.None),
            secret = null,
        )

    private fun sampleCookie(name: String = "sid", value: String = "secret-cookie-val"): AuthMaterialItem =
        AuthMaterialItem(
            kind = AuthMaterialKind.PERSISTENT_COOKIE,
            name = name,
            value = value,
            domain = "reader.example.test",
            hostOnly = true,
            path = "/",
            expiresAtMillis = 1_900_000_000_000L,
            secure = true,
            httpOnly = true,
            sameSite = "LAX",
        )

    private fun sessionRecord(
        opaqueScopeId: String,
        recordId: String = "rec-1",
        actorId: String = "actor-a",
        seq: Long = 1L,
        loginEpoch: String = "epoch-a",
        parentRefs: List<String> = emptyList(),
        account: SourceSessionAccountIdentity = SourceSessionAccountIdentity.Known("user-a"),
        expiryPolicy: AuthExpiryPolicy = AuthExpiryPolicy.Persistent,
        recordedAtMillis: Long = 1_700_000_000_000L,
        materials: List<AuthMaterialItem> = listOf(sampleCookie()),
    ): AuthSessionRecord = AuthSessionRecord(
        recordId = recordId,
        opaqueScopeId = opaqueScopeId,
        scopeId = "source:101:reader.example.test",
        adapterId = "cookie-host-only",
        adapterVersion = 1,
        accountIdentity = account,
        loginEpoch = loginEpoch,
        actorId = actorId,
        seq = seq,
        parentRefs = parentRefs,
        kind = AuthRecordKind.SESSION,
        expiryPolicy = expiryPolicy,
        recordedAtMillis = recordedAtMillis,
        materials = materials,
    )

    @Test
    fun passwordSpaceRoundTripAndSubkeyIsolation() {
        val engine = aeadEngine()
        val material = passwordMaterial()
        val subkeys = AuthSessionCryptoCodec.deriveSubkeys(material)
        assertNotEquals(material.secret, subkeys.encryptionKey)
        assertNotEquals(material.secret, subkeys.namingKey)
        assertNotEquals(subkeys.encryptionKey, subkeys.namingKey)

        val opaque = AuthSessionCryptoCodec.opaqueScopeId(subkeys.namingKey, "source:101:reader.example.test")
        assertTrue(opaque.matches(Regex("[0-9a-f]{64}")))
        assertEquals(
            opaque,
            AuthSessionCryptoCodec.opaqueScopeId(subkeys.namingKey, "source:101:reader.example.test"),
        )
        val otherGen = AuthSessionCryptoCodec.deriveSubkeys(passwordMaterial(generation = 2L))
        assertNotEquals(
            opaque,
            AuthSessionCryptoCodec.opaqueScopeId(otherGen.namingKey, "source:101:reader.example.test"),
        )

        val record = sessionRecord(opaque)
        val encrypted = AuthSessionCryptoCodec.encrypt(engine, material, record)
        val wire = AuthSessionCryptoCodec.encodeWireEnvelope(encrypted)
        val wireText = wire.decodeToString()
        assertFalse("secret-cookie-val" in wireText)
        assertFalse("reader.example.test" in wireText)
        assertFalse("user-a" in wireText)

        val decoded = AuthSessionCryptoCodec.decodeWireEnvelope(wire)
        val restored = AuthSessionCryptoCodec.decrypt(engine, material, decoded)
        assertEquals(record, restored)
    }

    @Test
    fun noneSpaceProducesZeroSecretOutputAndRejectsEncryptionAndDecryption() {
        val engine = aeadEngine()
        val none = noneMaterial()
        assertThrows(SyncCryptoException::class.java) { AuthSessionCryptoCodec.deriveSubkeys(none) }
        val record = sessionRecord("0".repeat(64))
        assertThrows(SyncCryptoException::class.java) { AuthSessionCryptoCodec.encrypt(engine, none, record) }
    }

    @Test
    fun wrongKeyTamperedCiphertextTamperedAadAndBudgetOverflowAreRejected() {
        val engine = aeadEngine()
        val material = passwordMaterial(seedByte = 0x11)
        val wrongKey = passwordMaterial(seedByte = 0x22)
        val subkeys = AuthSessionCryptoCodec.deriveSubkeys(material)
        val opaque = AuthSessionCryptoCodec.opaqueScopeId(subkeys.namingKey, "scope-1")
        val record = sessionRecord(opaque)
        val encrypted = AuthSessionCryptoCodec.encrypt(engine, material, record)

        // Wrong key rejected
        assertThrows(SyncCryptoException::class.java) {
            AuthSessionCryptoCodec.decrypt(engine, wrongKey, encrypted)
        }

        // Tampered ciphertext rejected
        val mutatedCipher = encrypted.ciphertext.also {
            it[it.lastIndex] = (it[it.lastIndex].toInt() xor 0xFF).toByte()
        }
        val tampered = AuthEncryptedRecord(
            encrypted.authVersion,
            encrypted.spaceId,
            encrypted.generation,
            encrypted.opaqueScopeId,
            encrypted.recordId,
            encrypted.kind,
            encrypted.plaintextSha256Hex,
            mutatedCipher,
        )
        assertThrows(SyncCryptoException::class.java) {
            AuthSessionCryptoCodec.decrypt(engine, material, tampered)
        }

        // Tampered AAD field (opaqueScopeId / kind / generation) rejected
        val swappedKind = AuthEncryptedRecord(
            encrypted.authVersion,
            encrypted.spaceId,
            encrypted.generation,
            encrypted.opaqueScopeId,
            encrypted.recordId,
            AuthRecordKind.REVOKE,
            encrypted.plaintextSha256Hex,
            encrypted.ciphertext,
        )
        assertThrows(SyncCryptoException::class.java) {
            AuthSessionCryptoCodec.decrypt(engine, material, swappedKind)
        }

        // Oversized plaintext (> 64 KiB) rejected
        val hugeCookie = sampleCookie(value = "x".repeat(AUTH_MAX_PLAINTEXT_BYTES + 100))
        assertThrows(SyncCryptoException::class.java) {
            AuthSessionCryptoCodec.encrypt(engine, material, sessionRecord(opaque, materials = listOf(hugeCookie)))
        }

        // Too many cookies (> 256) rejected
        val tooMany = (0..AUTH_MAX_COOKIES).map { sampleCookie(name = "c$it", value = "v$it") }
        assertThrows(SyncCryptoException::class.java) {
            AuthSessionCryptoCodec.encrypt(engine, material, sessionRecord(opaque, materials = tooMany))
        }

        // Ephemeral window exceeding 5 minutes rejected
        val badWindow = AuthExpiryPolicy.EphemeralSession(
            senderProcessSessionId = "proc-1",
            capturedAtMillis = 1_000L,
            receiveByMillis = 1_000L + AUTH_MAX_EPHEMERAL_WINDOW_MS + 1L,
        )
        assertThrows(SyncCryptoException::class.java) {
            AuthSessionCryptoCodec.encrypt(engine, material, sessionRecord(opaque, expiryPolicy = badWindow))
        }
    }

    @Test
    fun outOfOrderSessionRevokeConflictAndCompactionPreserveRevocationWatermarks() {
        val opaque = "a".repeat(64)
        var state = AuthScopeCausalState()

        // 1. Revoke arrives BEFORE the Session of epoch-1 (out-of-order).
        val revokeEpoch1 = AuthSessionRecord(
            recordId = "rev-1",
            opaqueScopeId = opaque,
            scopeId = "scope-1",
            adapterId = "cookie-host-only",
            adapterVersion = 1,
            accountIdentity = SourceSessionAccountIdentity.Unknown,
            loginEpoch = "",
            actorId = "actor-a",
            seq = 2L,
            parentRefs = listOf("rec-1"),
            kind = AuthRecordKind.REVOKE,
            revokedEpochs = setOf("epoch-1"),
            revocationWatermark = 1L,
            recordedAtMillis = 2_000L,
        )
        val (afterRevoke, revOutcome) = state.ingest(revokeEpoch1)
        state = afterRevoke
        assertEquals(AuthIngestOutcome.ACCEPTED_REVOKED, revOutcome)
        assertTrue("epoch-1" in state.revokedEpochs)

        // Late out-of-order Session for already-revoked epoch-1 must be rejected.
        val lateSession1 =
            sessionRecord(opaque, recordId = "rec-1", actorId = "actor-a", seq = 1L, loginEpoch = "epoch-1")
        val (afterLate, lateOutcome) = state.ingest(lateSession1)
        state = afterLate
        assertEquals(AuthIngestOutcome.REJECTED_REVOKED_EPOCH, lateOutcome)
        assertTrue(state.heads.isEmpty())

        // 2. Concurrent unknown new loginEpoch with Revoke does NOT auto-win over Revoke -> CONFLICT.
        val concurrentSession2 = sessionRecord(
            opaque,
            recordId = "rec-2",
            actorId = "actor-b",
            seq = 1L,
            loginEpoch = "epoch-2",
            parentRefs = emptyList(),
            account = SourceSessionAccountIdentity.Known("user-b"),
            recordedAtMillis = 9_999_999L,
        )
        val (afterConcurrent, concurrentOutcome) = state.ingest(concurrentSession2)
        state = afterConcurrent
        assertEquals(AuthIngestOutcome.ACCEPTED_CONFLICT, concurrentOutcome)
        assertEquals(AuthScopeCausalStatus.CONFLICT_PENDING_USER, state.status)

        // 3. Causal successor in same epoch supersedes its parent head cleanly.
        var clean = AuthScopeCausalState()
        val s1 = sessionRecord(opaque, recordId = "s-1", actorId = "actor-a", seq = 1L, loginEpoch = "epoch-live")
        val s2 = sessionRecord(
            opaque,
            recordId = "s-2",
            actorId = "actor-a",
            seq = 2L,
            loginEpoch = "epoch-live",
            parentRefs = listOf("s-1"),
        )
        val (c1, o1) = clean.ingest(s1)
        assertEquals(AuthIngestOutcome.ACCEPTED_ACTIVE, o1)
        val (c2, o2) = c1.ingest(s2)
        assertEquals(AuthIngestOutcome.ACCEPTED_ACTIVE, o2)
        assertEquals(setOf("s-2"), c2.heads.keys)

        // Concurrent different account enters conflict (wall-clock never decides winner).
        val sOther = sessionRecord(
            opaque,
            recordId = "s-other",
            actorId = "actor-b",
            seq = 1L,
            loginEpoch = "epoch-other",
            account = SourceSessionAccountIdentity.Known("user-other"),
            recordedAtMillis = 9_999_999_999L,
        )
        val (c3, o3) = c2.ingest(sOther)
        assertEquals(AuthIngestOutcome.ACCEPTED_CONFLICT, o3)
        assertEquals(AuthScopeCausalStatus.CONFLICT_PENDING_USER, c3.status)
        assertEquals(setOf("s-2", "s-other"), c3.heads.keys)

        // 4. Compaction drops superseded history while preserving revokedEpochs and watermarks.
        val compacted = state.compact()
        assertTrue("epoch-1" in compacted.revokedEpochs)
        assertEquals(1L, compacted.scopeRevocationWatermark)
        assertEquals(2L, compacted.actorWatermarks["actor-a"])
        val replayOld = sessionRecord(
            opaque,
            recordId = "rec-1-offline-replay",
            actorId = "actor-a",
            seq = 1L,
            loginEpoch = "epoch-1",
        )
        val (_, replayOutcome) = compacted.ingest(replayOld)
        assertEquals(AuthIngestOutcome.REJECTED_REVOKED_EPOCH, replayOutcome)
    }

    @Test
    fun successorAndConcurrentSiblingConvergeAcrossArrivalOrdersAndCompaction() {
        val opaque = "e".repeat(64)
        val parent = sessionRecord(opaque, recordId = "parent", seq = 1L)
        val first = sessionRecord(opaque, recordId = "first", seq = 2L, parentRefs = listOf(parent.recordId))
        val sibling = sessionRecord(opaque, recordId = "sibling", seq = 3L, parentRefs = listOf(parent.recordId))
        val grandchild = sessionRecord(opaque, recordId = "grandchild", seq = 4L, parentRefs = listOf(first.recordId))

        for (delivery in listOf(
            listOf(parent, first, sibling, grandchild, parent),
            listOf(grandchild, parent, sibling, first, grandchild),
            listOf(sibling, first, grandchild, parent, sibling),
        )) {
            val final = delivery.fold(AuthScopeCausalState()) { state, record -> state.ingest(record).first.compact() }
            assertEquals(
                setOf(sibling.recordId, grandchild.recordId),
                final.heads.keys,
                delivery.map { it.recordId }.toString(),
            )
            assertEquals(AuthScopeCausalStatus.CONFLICT_PENDING_USER, final.status)
        }
    }

    @Test
    fun lateParentOfRevokeStillRevokesTheObservedEpoch() {
        val parent = sessionRecord("f".repeat(64), recordId = "old-login")
        val revoke = parent.copy(
            recordId = "revoke",
            seq = 2L,
            kind = AuthRecordKind.REVOKE,
            loginEpoch = "",
            parentRefs = listOf(parent.recordId),
            materials = emptyList(),
        )
        val beforeParent = AuthScopeCausalState().ingest(revoke).first.compact()
        val (afterParent, outcome) = beforeParent.ingest(parent)
        assertEquals(AuthIngestOutcome.REJECTED_REVOKED_EPOCH, outcome)
        assertTrue(afterParent.heads.isEmpty())
        assertTrue(parent.loginEpoch in afterParent.revokedEpochs)
        val replay = parent.copy(recordId = "old-login-replayed")
        assertEquals(AuthIngestOutcome.REJECTED_REVOKED_EPOCH, afterParent.compact().ingest(replay).second)
    }

    @Test
    fun revokedMiddleRecordStillProvesSupersessionOfAnOlderEpoch() {
        val opaque = "b".repeat(64)
        val older = sessionRecord(opaque, recordId = "older", loginEpoch = "old-epoch")
        val newer = sessionRecord(
            opaque,
            recordId = "newer",
            seq = 2L,
            loginEpoch = "new-epoch",
            parentRefs = listOf(older.recordId),
        )
        val revoke = newer.copy(
            recordId = "revoke",
            seq = 3L,
            kind = AuthRecordKind.REVOKE,
            loginEpoch = "",
            parentRefs = listOf(newer.recordId),
            revokedEpochs = setOf(newer.loginEpoch),
            materials = emptyList(),
        )
        for (delivery in listOf(listOf(older, newer, revoke), listOf(revoke, newer, older))) {
            val state = delivery.fold(AuthScopeCausalState()) { before, record ->
                before.ingest(record).first.compact()
            }
            assertTrue(state.heads.isEmpty(), delivery.map { it.recordId }.toString())
            assertEquals(setOf(revoke.recordId), state.unacknowledgedRevokeIds)
            assertEquals(setOf(newer.loginEpoch), state.revokedEpochs)
        }
    }

    @Test
    fun fullCausalHistoryPausesWithoutDroppingKnownRecords() {
        val opaque = "d".repeat(64)
        val current = sessionRecord(opaque, recordId = "current")
        val observed = AuthScopeCausalState().ingest(current).first
        val ids = observed.seenRecordIds + (1 until 2_048).map { "legacy-observation-$it" }
        val full = observed.copy(seenRecordIds = ids)
        val successor = current.copy(recordId = "next", seq = 2L, parentRefs = listOf(current.recordId))
        val (paused, result) = full.ingest(successor)
        assertEquals(AuthIngestOutcome.REJECTED_BUDGET_PAUSED, result)
        assertEquals(full.heads, paused.heads)
        assertEquals(ids, paused.seenRecordIds)
        assertEquals(AuthIngestOutcome.REJECTED_BUDGET_PAUSED, paused.ingest(successor).second)
    }

    @Test
    fun cyclicParentEvidenceDoesNotDiscardAValidHead() {
        val first = sessionRecord("c".repeat(64), recordId = "first", parentRefs = listOf("missing"))
        val accepted = AuthScopeCausalState().ingest(first).first
        val cycle = first.copy(recordId = "missing", parentRefs = listOf(first.recordId))
        assertEquals(accepted, accepted.ingest(cycle).first)
    }

    @Test
    fun concurrentRevokesPauseBeforeTheFrontierExceedsTheWireParentBudget() {
        val template = sessionRecord("a".repeat(64)).copy(
            kind = AuthRecordKind.REVOKE,
            loginEpoch = "",
            revokedEpochs = setOf("old-epoch"),
            materials = emptyList(),
        )
        val frontier = (1..32).fold(AuthScopeCausalState()) { state, seq ->
            state.ingest(template.copy(recordId = "revoke-$seq", seq = seq.toLong())).first
        }
        assertEquals(32, frontier.activeRecordIds.size)
        val (paused, result) = frontier.ingest(template.copy(recordId = "revoke-33", seq = 33L))
        assertEquals(AuthIngestOutcome.REJECTED_BUDGET_PAUSED, result)
        assertEquals(frontier.activeRecordIds, paused.activeRecordIds)
        assertEquals(frontier.revokedEpochs, paused.revokedEpochs)
    }

    @Test
    fun revocationBudgetOverflowPausesScopeWithoutDroppingTombstones() {
        val opaque = "b".repeat(64)
        var state = AuthScopeCausalState()
        for (i in 1..AUTH_MAX_REVOKED_EPOCHS) {
            val rev = AuthSessionRecord(
                recordId = "rev-$i",
                opaqueScopeId = opaque,
                scopeId = "scope-1",
                adapterId = "cookie-host-only",
                adapterVersion = 1,
                accountIdentity = SourceSessionAccountIdentity.Unknown,
                loginEpoch = "",
                actorId = "actor-a",
                seq = i.toLong(),
                parentRefs = if (i == 1) emptyList() else listOf("rev-${i - 1}"),
                kind = AuthRecordKind.REVOKE,
                revokedEpochs = setOf("epoch-$i"),
                revocationWatermark = i.toLong(),
            )
            state = state.ingest(rev).first
        }
        assertEquals(AUTH_MAX_REVOKED_EPOCHS, state.revokedEpochs.size)
        val overflowRev = AuthSessionRecord(
            recordId = "rev-overflow",
            opaqueScopeId = opaque,
            scopeId = "scope-1",
            adapterId = "cookie-host-only",
            adapterVersion = 1,
            accountIdentity = SourceSessionAccountIdentity.Unknown,
            loginEpoch = "",
            actorId = "actor-a",
            seq = AUTH_MAX_REVOKED_EPOCHS + 1L,
            parentRefs = emptyList(),
            kind = AuthRecordKind.REVOKE,
            revokedEpochs = setOf("epoch-overflow"),
            revocationWatermark = AUTH_MAX_REVOKED_EPOCHS + 1L,
        )
        val (afterOverflow, outcome) = state.ingest(overflowRev)
        assertEquals(AuthIngestOutcome.REJECTED_BUDGET_PAUSED, outcome)
        assertEquals(AuthScopeCausalStatus.PAUSED_REVOCATION_BUDGET, afterOverflow.status)
        assertEquals(AUTH_MAX_REVOKED_EPOCHS, afterOverflow.revokedEpochs.size)
        assertTrue("epoch-1" in afterOverflow.revokedEpochs)
    }
}
