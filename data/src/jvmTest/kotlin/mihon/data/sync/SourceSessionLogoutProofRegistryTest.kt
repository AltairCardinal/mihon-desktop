package mihon.data.sync

import mihon.data.sync.session.SourceSessionLogoutProofRegistry
import mihon.domain.sync.session.SourceSessionLogoutProof
import mihon.domain.sync.session.SourceSessionLogoutTicket
import mihon.domain.sync.session.SourceSessionSourceIdentity
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SourceSessionLogoutProofRegistryTest {
    @Test
    fun expiredScopesFreeCapacityWhileLiveProofRemainsUntilItsOwnAcknowledgement() {
        var now = 1_000L
        val registry = SourceSessionLogoutProofRegistry { now }
        val expired = (0 until 31).map { proof(it, 1_100L) }
        val live = proof(31, 5_000L)
        expired.forEach { registry.put(it) }
        registry.put(live)
        assertTrue(registry.full())
        assertSame(live, registry.peek(live.ticket.canonicalScopeKey))
        now = 1_100L
        assertFalse(registry.full(), "Expired proofs must release bounded capacity")
        assertNull(registry.peek(expired.first().ticket.canonicalScopeKey))
        assertSame(live, registry.peek(live.ticket.canonicalScopeKey))
        val next = proof(32, 5_000L)
        registry.put(next)
        registry.acknowledge(proof(31, 5_000L))
        assertSame(
            live,
            registry.peek(live.ticket.canonicalScopeKey),
            "A different proof object must not acknowledge the live receipt",
        )
        registry.acknowledge(live)
        assertNull(registry.peek(live.ticket.canonicalScopeKey))
        assertSame(next, registry.peek(next.ticket.canonicalScopeKey))
    }

    private fun proof(index: Int, expires: Long): SourceSessionLogoutProof {
        val ticket = SourceSessionLogoutTicket(
            id = "ticket-$index", spaceId = "fixture-space", generation = 1,
            canonicalScopeKey = "scope-$index",
            source = SourceSessionSourceIdentity(index.toLong(), "fixture.source", "a".repeat(64)),
            registrationId = "fixture-registration", recordId = "record-$index", loginEpoch = "epoch-$index",
            materialDigestHex = "b".repeat(64), localOperationGeneration = index.toLong(),
            issuedAtMillis = 1_000L, expiresAtMillis = expires,
        )
        return SourceSessionLogoutProof(ticket, 1_000L, index.toLong(), emptySet())
    }
}
