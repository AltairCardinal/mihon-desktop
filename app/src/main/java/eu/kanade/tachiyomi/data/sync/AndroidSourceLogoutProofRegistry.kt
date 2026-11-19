package eu.kanade.tachiyomi.data.sync

import mihon.domain.sync.session.SourceSessionLogoutProof

/** Bounded host-owned proofs; only the identical acknowledged proof may remove a receipt. */
internal class AndroidSourceLogoutProofRegistry(private val clock: () -> Long) {
    private val pending = mutableMapOf<String, SourceSessionLogoutProof>()

    @Synchronized
    fun full(): Boolean {
        discardExpired()
        return pending.size >= 32
    }

    @Synchronized
    fun peek(key: String): SourceSessionLogoutProof? {
        discardExpired()
        return pending[key]
    }

    @Synchronized
    fun put(proof: SourceSessionLogoutProof) {
        pending[proof.ticket.canonicalScopeKey] = proof
    }

    @Synchronized
    fun acknowledge(proof: SourceSessionLogoutProof) {
        if (pending[proof.ticket.canonicalScopeKey] === proof) pending.remove(proof.ticket.canonicalScopeKey)
    }

    private fun discardExpired() {
        val now = clock()
        pending.entries.removeAll { it.value.ticket.expiresAtMillis <= now }
    }
}
