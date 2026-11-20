package eu.kanade.tachiyomi.data.sync

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import mihon.domain.sync.security.SyncSecureStore
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

/** One encrypted slot is the authority for a token-only return. */
internal object AndroidCreativeComicReturnStorage {
    const val KEY = "source-session.android.ccc-local-return.v1"
    private val json = Json { encodeDefaults = true }

    @Serializable
    private data class Record(
        val version: Int = 1,
        val token: String,
        val account: String,
        val expiresAtMillis: Long,
    ) {
        override fun toString() = "CccLocalReturnRecord(<redacted>)"
    }

    /** An absent record leaves the original native WebStorage path in control. */
    fun read(): Pair<Boolean, String?> = runBlocking(Dispatchers.IO) {
        val raw = Injekt.get<SyncSecureStore>().read(KEY) ?: return@runBlocking false to null
        require(raw.length <= 16_384)
        val record = json.decodeFromString<Record>(raw)
        require(record.version == 1)
        validate(record.token, record.account, record.expiresAtMillis)
        true to record.token
    }

    fun encode(token: String, account: String, expiresAtMillis: Long): String {
        validate(token, account, expiresAtMillis)
        return json.encodeToString(Record(token = token, account = account, expiresAtMillis = expiresAtMillis))
    }

    suspend fun clear(): Boolean {
        val store = Injekt.get<SyncSecureStore>()
        val before = store.read(KEY) ?: return true
        return store.compareAndSet(KEY, before, null)
    }

    private fun validate(token: String, account: String, expiresAtMillis: Long) {
        require(token.length in 1..8192 && token.encodeToByteArray().size <= 8192 && token.none(Char::isISOControl))
        require(account.length in 1..128 && account.trim() == account && account.none(Char::isISOControl))
        require(expiresAtMillis > 0)
    }
}
