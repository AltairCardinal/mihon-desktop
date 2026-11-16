package tachiyomi.core.common.preference

/** Explicit durability capability for local admission barriers; ordinary preferences keep their semantics. */
interface CommittedPreferenceStore : PreferenceStore {
    /** Raw reads must not delete or repair an incompatible value. */
    fun readStringUnrepaired(key: String): String?
    fun readBooleanUnrepaired(key: String): Boolean?

    /** Return only after durable commit, and propagate any failure. */
    fun putCommittedString(key: String, value: String)
}
