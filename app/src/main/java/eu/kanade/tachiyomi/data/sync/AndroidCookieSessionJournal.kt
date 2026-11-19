package eu.kanade.tachiyomi.data.sync

import eu.kanade.tachiyomi.network.AndroidCookieJournal
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import mihon.domain.sync.security.SyncSecureStore

class AndroidCookieSessionJournal private constructor(
    private val store: SyncSecureStore,
    private val key: String,
) : AndroidCookieJournal {
    constructor(store: SyncSecureStore) : this(store, PENDING_KEY)

    override fun read(): String? = runBlocking(Dispatchers.IO) { store.read(key) }
    override fun compareAndSet(expected: String?, value: String?): Boolean = runBlocking(Dispatchers.IO) {
        store.compareAndSet(key, expected, value)
    }

    companion object {
        private const val PENDING_KEY = "source-session.android.pending.v1"
        private const val ACTIVATION_KEY = "source-session.android.activation.v2"

        fun activations(store: SyncSecureStore) = AndroidCookieSessionJournal(store, ACTIVATION_KEY)
    }
}
