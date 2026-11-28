package eu.kanade.tachiyomi.data.sync

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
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

    @Serializable
    private data class ManagedRecord(
        val version: Int = 2,
        val token: String? = null,
        val account: String? = null,
        val expiresAtMillis: Long? = null,
        val operationId: String,
    ) {
        override fun toString() = "CccManagedRecord(<redacted>)"
    }

    internal fun decode(raw: String): String? {
        require(raw.length <= 16_384)
        return when (json.parseToJsonElement(raw).jsonObject["version"]?.jsonPrimitive?.content) {
            "1" -> json.decodeFromString<Record>(raw).let {
                validate(it.token, it.account, it.expiresAtMillis)
                it.token
            }
            "2" -> json.decodeFromString<ManagedRecord>(raw).let {
                require(java.util.UUID.fromString(it.operationId).toString() == it.operationId)
                if (it.token == null) {
                    require(it.account == null && it.expiresAtMillis == null)
                } else {
                    validate(it.token, requireNotNull(it.account), requireNotNull(it.expiresAtMillis))
                }
                it.token
            }
            else -> error("Unsupported CCC local authority version")
        }
    }

    internal fun encodeManaged(target: mihon.data.sync.session.CreativeComicVerifiedAccess?): String {
        target?.let { validate(it.token, it.accountId, it.expiresAtMillis) }
        return json.encodeToString(
            ManagedRecord(
                token = target?.token,
                account = target?.accountId,
                expiresAtMillis = target?.expiresAtMillis,
                operationId = java.util.UUID.randomUUID().toString(),
            ),
        )
    }

    /** An absent record leaves the original native WebStorage path in control. */
    fun read(): Pair<Boolean, String?> = runBlocking(Dispatchers.IO) {
        val raw = Injekt.get<SyncSecureStore>().read(KEY) ?: return@runBlocking false to null
        true to decode(raw)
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
