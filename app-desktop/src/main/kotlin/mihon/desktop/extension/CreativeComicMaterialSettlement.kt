package mihon.desktop.extension

import eu.kanade.tachiyomi.network.CookieApplyMaterialParticipant
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import mihon.domain.sync.security.SyncSecureStore
import java.security.MessageDigest

/** One encrypted slot, owned by the operation whose Cookie Prepared marker already holds the HTTP gate. */
internal class CreativeComicMaterialSettlement(private val store: SyncSecureStore) : CookieApplyMaterialParticipant {
    suspend fun canContinueClear(operationId: String): Boolean = guarded {
        val record = store.read(STAGING_KEY)?.let(::decode) ?: return@guarded false
        if (record.operationId != operationId) return@guarded false
        val active = store.read(ACTIVE_KEY)
        when (record.kind) {
            Kind.Pending ->
                record.after == null && record.committed != false &&
                    (active == record.before || active == null)
            Kind.Receipt -> record.committed == true && active == null && record.activeFingerprint == fingerprint(null)
        }
    }

    /** The caller must hold a durable Cookie Prepared gate before replacing a prior completed receipt. */
    suspend fun stage(operationId: String, expectedActive: String?, target: String?): Boolean = guarded {
        require(validOperation(operationId) && validToken(expectedActive) && validToken(target))
        val previousRaw = store.read(STAGING_KEY)
        val previous = previousRaw?.let(::decode)
        if (previous?.kind == Kind.Pending) {
            return@guarded previous.operationId == operationId && previous.before == expectedActive &&
                previous.after == target && previous.committed == null && store.read(ACTIVE_KEY) == expectedActive
        }
        if (previous?.operationId == operationId || store.read(ACTIVE_KEY) != expectedActive) return@guarded false
        val pending =
            encode(Record(operationId = operationId, kind = Kind.Pending, before = expectedActive, after = target))
        if (!store.compareAndSet(STAGING_KEY, previousRaw, pending)) return@guarded false
        store.read(STAGING_KEY) == pending && store.read(ACTIVE_KEY) == expectedActive
    }

    override suspend fun settle(operationId: String, committed: Boolean): Boolean = guarded {
        require(validOperation(operationId))
        var pendingRaw = store.read(STAGING_KEY) ?: return@guarded !committed
        var record = decode(pendingRaw)
        if (record.kind == Kind.Receipt) {
            return@guarded if (record.operationId == operationId) {
                record.committed == committed && fingerprint(store.read(ACTIVE_KEY)) == record.activeFingerprint
            } else {
                !committed
            }
        }
        if (record.operationId != operationId || (record.committed != null && record.committed != committed)) {
            return@guarded false
        }
        if (record.committed == null) {
            val claimed = record.copy(committed = committed)
            val claimedRaw = encode(claimed)
            if (!store.compareAndSet(STAGING_KEY, pendingRaw, claimedRaw)) return@guarded false
            record = claimed
            pendingRaw = claimedRaw
        }
        val target = if (committed) record.after else record.before
        val active = store.read(ACTIVE_KEY)
        if (committed && active != target) {
            if (active != record.before || !store.compareAndSet(ACTIVE_KEY, record.before, target)) return@guarded false
        }
        // A rejected Cookie commit never authorizes overwriting a later local login with the old token.
        if (store.read(ACTIVE_KEY) != target) return@guarded false
        val receipt = encode(
            Record(
                operationId = operationId,
                kind = Kind.Receipt,
                committed = committed,
                activeFingerprint = fingerprint(target),
            ),
        )
        if (!store.compareAndSet(STAGING_KEY, pendingRaw, receipt)) return@guarded false
        store.read(STAGING_KEY) == receipt && fingerprint(store.read(ACTIVE_KEY)) == fingerprint(target)
    }

    private fun decode(raw: String): Record {
        require(raw.encodeToByteArray().size <= MAX_RECORD_BYTES)
        val record = json.decodeFromString<Record>(raw)
        require(record.schemaVersion == 1 && validOperation(record.operationId))
        when (record.kind) {
            Kind.Pending -> require(
                validToken(record.before) && validToken(record.after) && record.activeFingerprint == null,
            )
            Kind.Receipt -> require(
                record.before == null && record.after == null && record.committed != null &&
                    record.activeFingerprint?.matches(FINGERPRINT) == true,
            )
        }
        return record
    }

    private fun encode(record: Record): String = json.encodeToString(record).also {
        require(it.encodeToByteArray().size <= MAX_RECORD_BYTES)
    }

    private fun fingerprint(value: String?): String {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update("mihon-ccc-active-material-v1\u0000".toByteArray(Charsets.UTF_8))
        digest.update(if (value == null) 0.toByte() else 1.toByte())
        value?.let { digest.update(it.toByteArray(Charsets.UTF_8)) }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun validOperation(value: String): Boolean = value.matches(OPERATION_ID)

    private fun validToken(value: String?): Boolean = value == null ||
        (value.length in 1..8192 && value.none(Char::isISOControl) && value.encodeToByteArray().size <= 8192)

    private suspend fun guarded(action: suspend () -> Boolean): Boolean = try {
        action()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        false
    }

    @Serializable
    private enum class Kind { Pending, Receipt }

    @Serializable
    private data class Record(
        val schemaVersion: Int = 1,
        val operationId: String,
        val kind: Kind,
        val before: String? = null,
        val after: String? = null,
        val committed: Boolean? = null,
        val activeFingerprint: String? = null,
    ) {
        override fun toString(): String = "CreativeComicMaterialRecord(<redacted>)"
    }

    companion object {
        const val PARTICIPANT_ID = "creativecomic.material.v1"
        const val STAGING_KEY = "source-session.creativecomic.material-staging-v1"
        private const val ACTIVE_KEY = CreativeComicBrowserStorage.RECORD_KEY
        private const val MAX_RECORD_BYTES = 40_960
        private val OPERATION_ID = Regex("[A-Za-z0-9][A-Za-z0-9_.:-]{0,255}")
        private val FINGERPRINT = Regex("[0-9a-f]{64}")
        private val json = Json { encodeDefaults = true }
    }
}
