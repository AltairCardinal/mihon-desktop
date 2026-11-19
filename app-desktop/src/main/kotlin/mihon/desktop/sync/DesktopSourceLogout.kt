package mihon.desktop.sync

import eu.kanade.tachiyomi.network.CookieScope
import eu.kanade.tachiyomi.network.DesktopCookieJar
import eu.kanade.tachiyomi.network.await
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import mihon.data.sync.runtime.SourceSessionExchangeCandidate
import mihon.domain.sync.session.SourceSessionLogoutProof
import mihon.domain.sync.session.SourceSessionLogoutTicket

typealias DesktopSourceLogoutContract = mihon.domain.sync.session.SourceSessionLogoutContract
typealias DesktopSourceLogoutContracts = mihon.domain.sync.session.SourceSessionLogoutContracts

sealed interface DesktopSourceLogoutResult {
    data class Verified(val proof: SourceSessionLogoutProof) : DesktopSourceLogoutResult
    data object Stale : DesktopSourceLogoutResult
    data object Failed : DesktopSourceLogoutResult
    data object Busy : DesktopSourceLogoutResult
}

/** A bounded, host-owned confirmation chain. Pending proofs are peeked, never consumed by capture. */
internal class DesktopSourceLogoutCoordinator(
    private val jar: DesktopCookieJar,
    private val clock: () -> Long,
) {
    private val mutex = Mutex()
    private val lock = Any()
    private val pending = mutableMapOf<String, SourceSessionLogoutProof>()

    fun peek(candidate: SourceSessionExchangeCandidate): SourceSessionLogoutProof? = synchronized(lock) {
        val contract = candidate.cookieContract ?: return@synchronized null
        val key = contract.canonicalScopeKey()
        val proof = pending[key] ?: return@synchronized null
        val current = jar.snapshot(CookieScope("host:${contract.host}", setOf(contract.host)))
        if (proof.ticket.expiresAtMillis <= clock() || proof.ticket.source != candidate.scope.source ||
            proof.ticket.registrationId != candidate.catalogRevision ||
            current.revision != proof.localOperationGeneration
        ) {
            pending.remove(key)
            return@synchronized null
        }
        proof
    }

    fun acknowledge(proof: SourceSessionLogoutProof) = synchronized(lock) {
        if (pending[proof.ticket.canonicalScopeKey] === proof) pending.remove(proof.ticket.canonicalScopeKey)
    }

    suspend fun execute(
        source: HttpSource,
        candidate: SourceSessionExchangeCandidate,
        contract: DesktopSourceLogoutContract,
        ticket: SourceSessionLogoutTicket,
        current: () -> Boolean,
        permitted: suspend () -> Boolean,
    ): DesktopSourceLogoutResult {
        if (!mutex.tryLock()) return DesktopSourceLogoutResult.Busy
        try {
            peek(candidate)?.takeIf { it.ticket.id == ticket.id }?.let { return DesktopSourceLogoutResult.Verified(it) }
            if (synchronized(lock) { pending.size >= 32 }) return DesktopSourceLogoutResult.Busy
            currentCoroutineContext().ensureActive()
            if (!permitted() || !current() || ticket.expiresAtMillis <= clock() ||
                ticket.canonicalScopeKey != contract.cookieContract.canonicalScopeKey() ||
                ticket.source != candidate.scope.source || ticket.registrationId != candidate.catalogRevision
            ) {
                return DesktopSourceLogoutResult.Stale
            }
            val scope = CookieScope("host:${contract.cookieContract.host}", setOf(contract.cookieContract.host))
            val before = jar.snapshot(scope)
            val preimage = contract.cookieContract.project(before.cookies)
            if (before.revision != ticket.localOperationGeneration || preimage.isEmpty() ||
                preimage.map { it.key }.toSet() != contract.cookieContract.cookieKeys ||
                preimage.map { it.name }.distinct().size != preimage.size
            ) {
                return DesktopSourceLogoutResult.Stale
            }
            val request = mihon.data.sync.session.SourceSessionLogoutHttp.request(contract)
            val verified = source.client.newCall(request).await().use { response ->
                mihon.data.sync.session.SourceSessionLogoutHttp.verifies(contract, preimage, response, clock())
            }
            currentCoroutineContext().ensureActive()
            if (!verified) return DesktopSourceLogoutResult.Failed
            if (!permitted() || !current() || ticket.expiresAtMillis <= clock()) return DesktopSourceLogoutResult.Stale
            val after = jar.snapshot(scope)
            // A single managed Bridge expiry write advances this authority once. Any other
            // mutation, including a login arriving while the request was in flight, loses proof.
            if (after.epoch != before.epoch || after.revision != before.revision + 1 ||
                contract.cookieContract.project(after.cookies).isNotEmpty()
            ) {
                return DesktopSourceLogoutResult.Stale
            }
            val proof = SourceSessionLogoutProof(ticket, clock(), after.revision, contract.cookieContract.cookieKeys)
            synchronized(lock) { pending[ticket.canonicalScopeKey] = proof }
            return DesktopSourceLogoutResult.Verified(proof)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return DesktopSourceLogoutResult.Failed
        } finally {
            mutex.unlock()
        }
    }
}
