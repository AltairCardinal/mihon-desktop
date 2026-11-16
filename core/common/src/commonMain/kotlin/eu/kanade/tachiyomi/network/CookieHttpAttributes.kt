package eu.kanade.tachiyomi.network

/** Raw response attributes must be checked before a Cookie model can discard them. */
internal object CookieHttpAttributes {
    fun hasPartitioned(raw: String): Boolean = raw.split(';').drop(1).any {
        it.substringBefore('=').trim().equals("Partitioned", true)
    }
}
