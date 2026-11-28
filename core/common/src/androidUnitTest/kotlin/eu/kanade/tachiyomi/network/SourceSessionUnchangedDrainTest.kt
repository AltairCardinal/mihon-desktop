package eu.kanade.tachiyomi.network

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class SourceSessionUnchangedDrainTest {
    @Test
    fun abandonedDrainKeepsOldLeasesAndResumesTheUnchangedAccount() = runBlocking {
        val gate = SourceSessionRequestGate()
        val old = gate.enter { true }
        assertFalse(gate.closeAndAwait(0))
        assertTrue(gate.resumeUnchanged())
        val next = gate.enter { true }
        next.close()
        assertFalse("The earlier response must still own its request lease", gate.closeAndAwait(0))
        old.close()
        assertTrue(gate.closeAndAwait(0))
        assertTrue(gate.reopen())
    }

    @Test
    fun abandonedDrainCannotBypassPersistedRecoveryAdmission() = runBlocking {
        var recoveryPending = false
        val gate = SourceSessionRequestGate { recoveryPending }
        val old = gate.enter { true }
        assertFalse(gate.closeAndAwait(0))
        recoveryPending = true
        assertTrue(gate.resumeUnchanged())
        val failure = runCatching { gate.enter { true } }.exceptionOrNull()
        assertTrue(failure is IOException)
        old.close()
        assertTrue(gate.closeAndAwait(0))
    }
}
