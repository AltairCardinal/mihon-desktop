package eu.kanade.tachiyomi.network

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test

class LocalSessionScopeChangesTest {
    @Test
    fun `a token scope shares the same captured authorization boundary as Cookie writes`() = runBlocking<Unit> {
        val changes = LocalCookieChanges()
        var policy = "before"
        val received = async(start = CoroutineStart.UNDISPATCHED) {
            changes.revisionsForScopes(setOf("token-scope")) { policy }.first { it.isNotEmpty() }
        }
        val old = changes.captureScopeAuthorization()
        policy = "after"
        changes.recordScopes(setOf("token-scope"), old)
        yield()
        assertFalse(received.isCompleted)
        changes.recordScopes(setOf("token-scope"), changes.captureScopeAuthorization())
        val result = withTimeout(1000) { received.await() }
        assertEquals(setOf("token-scope"), result.keys)
        assertEquals("after", result.getValue("token-scope").authorizationVersion)
    }

    @Test
    fun `a scope observation does not invent a Cookie key or publish to a Cookie observer`() = runBlocking<Unit> {
        val changes = LocalCookieChanges()
        val cookie = async(start = CoroutineStart.UNDISPATCHED) {
            changes.revisions(mapOf("cookie-scope" to setOf(CookieKey("sid", "fixture.invalid", "/")))) { "policy" }
                .first { it.isNotEmpty() }
        }
        val token = async(start = CoroutineStart.UNDISPATCHED) {
            changes.revisionsForScopes(setOf("token-scope")) { "policy" }.first { it.isNotEmpty() }
        }
        changes.recordScopes(setOf("token-scope"), changes.captureScopeAuthorization())
        assertEquals(setOf("token-scope"), withTimeout(1000) { token.await() }.keys)
        yield()
        assertFalse(cookie.isCompleted)
        cookie.cancel()
    }
}
