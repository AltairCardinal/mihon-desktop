package eu.kanade.tachiyomi.data.sync

import eu.kanade.tachiyomi.network.AndroidCookieChangeOrigin
import eu.kanade.tachiyomi.network.AndroidCookieChanges
import eu.kanade.tachiyomi.network.CookieScope
import eu.kanade.tachiyomi.network.await
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import mihon.data.sync.runtime.SourceSessionExchangeCandidate
import mihon.data.sync.session.SourceSessionLogoutHttp
import mihon.domain.sync.session.SourceSessionLogoutContract
import mihon.domain.sync.session.SourceSessionLogoutProof
import mihon.domain.sync.session.SourceSessionLogoutTicket
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.UUID

sealed interface AndroidSourceLogoutResult {
    data class Verified(val proof: SourceSessionLogoutProof) : AndroidSourceLogoutResult
    data object Stale : AndroidSourceLogoutResult
    data object Failed : AndroidSourceLogoutResult
    data object Busy : AndroidSourceLogoutResult
}

internal class AndroidSourceLogoutCoordinator(
    private val adapter: AndroidSourceSessionPlatformAdapter,
    private val clock: () -> Long,
) {
    private val mutex = Mutex()
    private val lock = Any()
    private val pending = mutableMapOf<String, SourceSessionLogoutProof>()

    fun peek(candidate: SourceSessionExchangeCandidate): SourceSessionLogoutProof? = synchronized(lock) {
        val contract = candidate.cookieContract ?: return@synchronized null
        val key = contract.canonicalScopeKey()
        val proof = pending[key] ?: return@synchronized null
        val current = AndroidCookieChanges.hostOperationGeneration(contract.host)
        if (proof.ticket.expiresAtMillis <= clock() || proof.ticket.source != candidate.scope.source ||
            proof.ticket.registrationId != candidate.catalogRevision || current != proof.localOperationGeneration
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
        contract: SourceSessionLogoutContract,
        ticket: SourceSessionLogoutTicket,
        current: () -> Boolean,
        permitted: suspend () -> Boolean,
    ): AndroidSourceLogoutResult {
        if (!mutex.tryLock()) return AndroidSourceLogoutResult.Busy
        val watches = mutableListOf<eu.kanade.tachiyomi.network.AndroidCookieWatch>()
        try {
            peek(candidate)?.takeIf { it.ticket.id == ticket.id }?.let { return AndroidSourceLogoutResult.Verified(it) }
            if (synchronized(lock) { pending.size >= 32 }) return AndroidSourceLogoutResult.Busy
            currentCoroutineContext().ensureActive()
            if (!permitted() || !current() || ticket.expiresAtMillis <= clock() ||
                ticket.canonicalScopeKey != contract.cookieContract.canonicalScopeKey() ||
                ticket.source != candidate.scope.source || ticket.registrationId != candidate.catalogRevision
            ) {
                return AndroidSourceLogoutResult.Stale
            }
            val before = adapter.capture(candidate) ?: return AndroidSourceLogoutResult.Stale
            val preimage = before.cookies
            if (before.localOperationGeneration != ticket.localOperationGeneration || preimage.isEmpty() ||
                preimage.map { it.key }.toSet() != contract.cookieContract.cookieKeys ||
                preimage.map { it.name }.distinct().size != preimage.size
            ) {
                return AndroidSourceLogoutResult.Stale
            }
            val root = contract.cookieContract.origin.toHttpUrlOrNull() ?: return AndroidSourceLogoutResult.Stale
            val watchId = UUID.randomUUID().toString()
            for ((index, key) in contract.cookieContract.cookieKeys.withIndex()) {
                val target = root.newBuilder().encodedPath(key.path).build()
                val watch = AndroidCookieChanges.watch(
                    CookieScope("logout:$watchId:$index", setOf(target.host)),
                    key,
                    target,
                ) ?: return AndroidSourceLogoutResult.Failed
                watches.add(watch)
            }
            if (!permitted() || !current() ||
                AndroidCookieChanges.hostOperationGeneration(root.host) != before.localOperationGeneration
            ) {
                return AndroidSourceLogoutResult.Stale
            }
            val verified = source.client.newCall(SourceSessionLogoutHttp.request(contract)).await().use { response ->
                SourceSessionLogoutHttp.verifies(contract, preimage, response, clock())
            }
            currentCoroutineContext().ensureActive()
            if (!verified) return AndroidSourceLogoutResult.Failed
            if (!permitted() || !current() || ticket.expiresAtMillis <= clock()) return AndroidSourceLogoutResult.Stale
            val generation =
                AndroidCookieChanges.hostOperationGeneration(root.host) ?: return AndroidSourceLogoutResult.Stale
            val events = watches.map { watch ->
                val batch = AndroidCookieChanges.events(watch)
                if (batch.rescanRequired || batch.events.size != 1) return AndroidSourceLogoutResult.Stale
                batch.events.single()
            }
            if (events.any { it.origin != AndroidCookieChangeOrigin.JarWrite || !it.explicitDelete } ||
                events.map { it.operation }.distinct().size != 1 ||
                !AndroidCookieChanges.isCurrentOperation(root.host, events.first().operation, generation)
            ) {
                return AndroidSourceLogoutResult.Stale
            }
            val after = adapter.capture(candidate) ?: return AndroidSourceLogoutResult.Stale
            if (after.cookies.isNotEmpty() || after.localOperationGeneration != generation ||
                !AndroidCookieChanges.isCurrentOperation(root.host, events.first().operation, generation)
            ) {
                return AndroidSourceLogoutResult.Stale
            }
            val proof = SourceSessionLogoutProof(ticket, clock(), generation, contract.cookieContract.cookieKeys)
            synchronized(lock) { pending[ticket.canonicalScopeKey] = proof }
            return AndroidSourceLogoutResult.Verified(proof)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return AndroidSourceLogoutResult.Failed
        } finally {
            watches.forEach(AndroidCookieChanges::close)
            mutex.unlock()
        }
    }
}
