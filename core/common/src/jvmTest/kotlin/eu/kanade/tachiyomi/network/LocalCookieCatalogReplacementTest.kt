package eu.kanade.tachiyomi.network

import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class LocalCookieCatalogReplacementTest {
    @Test
    fun `successful local replacement carries the same grant onto its new catalog registration`() = runTest {
        val scope = setOf("declared-token-scope")
        val changes = LocalCookieChanges()
        var version = "2:3:5:7"
        var revisions = emptyMap<String, LocalCookieChange>()
        backgroundScope.launch { changes.revisionsForScopes(scope) { version }.collect { revisions = it } }
        runCurrent()
        val original = changes.captureScopeAuthorization()
        version = "2:3:5:8"
        changes.recordScopesAfterCatalogReplacement(scope, original, "7", "8")
        runCurrent()
        assertEquals(version, revisions.getValue(scope.single()).authorizationVersion)
    }

    @Test
    fun `unrelated catalog and grant changes cannot schedule an earlier local replacement`() = runTest {
        val scope = setOf("declared-token-scope")
        val changes = LocalCookieChanges()
        var version = "2:3:5:7"
        var revisions = emptyMap<String, LocalCookieChange>()
        backgroundScope.launch { changes.revisionsForScopes(scope) { version }.collect { revisions = it } }
        runCurrent()
        val original = changes.captureScopeAuthorization()
        for (unrelated in listOf("4:3:5:8", "2:4:5:8", "2:3:6:8", "2:3:5:9")) {
            version = unrelated
            changes.recordScopesAfterCatalogReplacement(scope, original, "7", "8")
            runCurrent()
            assertTrue(revisions.isEmpty())
        }
    }
}
