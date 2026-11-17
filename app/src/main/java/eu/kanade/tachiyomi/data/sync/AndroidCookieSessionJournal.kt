package eu.kanade.tachiyomi.data.sync

import eu.kanade.tachiyomi.network.AndroidCookieJournal
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import mihon.domain.sync.security.SyncSecureStore

class AndroidCookieSessionJournal(private val store: SyncSecureStore) : AndroidCookieJournal {
    override fun read(): String? = runBlocking(Dispatchers.IO) { store.read(KEY) }
    override fun compareAndSet(expected: String?, value: String?): Boolean = runBlocking(Dispatchers.IO) {
        store.compareAndSet(KEY, expected, value)
    }
    private companion object {
        const val KEY = "source-session.android.pending.v1"
    }
}
