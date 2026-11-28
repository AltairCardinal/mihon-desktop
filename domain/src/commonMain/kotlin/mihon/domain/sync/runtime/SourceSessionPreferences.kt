package mihon.domain.sync.runtime

import tachiyomi.core.common.preference.CommittedPreferenceStore
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import java.util.WeakHashMap

/** Installation-local policy. Raw preferences deliberately stay private. */
class SourceSessionPreferences(private val store: PreferenceStore) {
    // The application injects one canonical store per profile. Recreated preference facades share
    // its lock and failure latch; a weak key never extends the profile store's lifetime.
    private val authority = synchronized(authorities) { authorities.getOrPut(store) { Authority() } }
    data class Flag(val requested: Boolean, val revision: String) {
        override fun toString(): String = "SourceSessionFlag(requested=$requested, revision=<redacted>)"
    }

    data class SourceKey(
        val spaceId: String,
        val generation: Long,
        val sourceId: Long,
        val ownerPackage: String,
        val signer: String,
    ) {
        init {
            require(spaceId.isNotBlank() && generation >= 0 && ownerPackage.isNotBlank() && signer.isNotBlank())
        }

        override fun toString(): String = "SourceSessionPreferenceKey(<redacted>)"
    }

    fun global(): Flag = read(GLOBAL_KEY)

    fun setGlobal(enabled: Boolean) = write(GLOBAL_KEY, enabled)

    /** A new setup submission may retry its own failed durable global write. */
    fun commitGlobalForSetup(enabled: Boolean) = write(GLOBAL_KEY, enabled, retryFailedWrite = true)

    fun source(key: SourceKey): Flag = read(key(key))

    fun setSource(key: SourceKey, enabled: Boolean) = write(key(key), enabled)

    /** Shares the policy lock with opt-out writes through the final native commit. */
    fun <T> withCommittedPolicy(action: () -> T): T = synchronized(authority) { action() }

    /** A lock-free marker for local writes that are observed before any policy lookup can suspend. */
    fun localChangeVersion(): Long = authority.localChangeVersion

    private fun read(key: String): Flag = synchronized(authority) {
        if (authority.failure != null) throw SourceSessionPolicyStorageException()
        try {
            readRecord(key)
        } catch (_: Exception) {
            authority.failure = Failure.READ
            throw SourceSessionPolicyStorageException()
        }
    }

    private fun readRecord(key: String): Flag {
        val committed = store as? CommittedPreferenceStore ?: throw SourceSessionPolicyStorageException()
        val encoded = try {
            committed.readStringUnrepaired(key)
        } catch (_: ClassCastException) {
            // Android keeps native Boolean types; Desktop stores their textual representation.
            val value = committed.readBooleanUnrepaired(key) ?: throw SourceSessionPolicyStorageException()
            return Flag(value, "legacy-$value")
        }
        return when (encoded) {
            null -> Flag(true, "initial")
            "true", "false" -> Flag(encoded == "true", "legacy-$encoded")
            else -> {
                val fields = encoded.split('|')
                if (fields.size != 3 || fields[0] != "v1" || fields[1] !in setOf("0", "1") ||
                    !REVISION.matches(fields[2])
                ) {
                    throw SourceSessionPolicyStorageException()
                }
                Flag(fields[1] == "1", fields[2])
            }
        }
    }

    private fun write(key: String, enabled: Boolean, retryFailedWrite: Boolean = false) = synchronized(authority) {
        // One atomic preference value binds intent to its admission revision. A Boolean and a
        // separate revision would permit torn reads; deleting it would reintroduce an ABA stamp.
        val failure = authority.failure
        if (failure != null && !(retryFailedWrite && failure == Failure.GLOBAL_WRITE)) {
            throw SourceSessionPolicyStorageException()
        }
        try {
            val committed = store as? CommittedPreferenceStore ?: throw SourceSessionPolicyStorageException()
            committed.putCommittedString(key, "v1|${if (enabled) 1 else 0}|${UUID.randomUUID()}")
            authority.failure = null
        } catch (_: Exception) {
            // Commit failure can leave a changed in-memory value. Never grant admission from it.
            authority.failure = if (key == GLOBAL_KEY) Failure.GLOBAL_WRITE else Failure.SOURCE_WRITE
            throw SourceSessionPolicyStorageException()
        } finally {
            authority.localChangeVersion++
        }
    }

    private fun key(key: SourceKey): String {
        val fields =
            listOf(key.spaceId, key.generation.toString(), key.sourceId.toString(), key.ownerPackage, key.signer)
        val canonical = fields.joinToString("") { "${it.length}:$it" }
        val hash = Base64.getUrlEncoder().withoutPadding().encodeToString(
            MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8)),
        )
        return Preference.appStateKey("sync_ss_$hash")
    }

    private companion object {
        enum class Failure {
            READ,
            GLOBAL_WRITE,
            SOURCE_WRITE,
        }

        class Authority(var failure: Failure? = null) {
            @Volatile var localChangeVersion = 0L
        }
        val authorities = WeakHashMap<PreferenceStore, Authority>()
        val GLOBAL_KEY = Preference.appStateKey("sync_source_sessions")
        val REVISION = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
    }
}

class SourceSessionPolicyStorageException : IllegalStateException("Source session policy requires repair")
