package mihon.desktop.extension

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

class CreativeComicRequestGateTest {
    @Test
    fun `closed profile gate rejects new requests and only reopens after every lease exits`() = runBlocking<Unit> {
        val gate = CreativeComicRequestGate()
        val first = gate.enter { true }
        val second = gate.enter { true }
        assertFalse(gate.closeAndAwait(10))
        assertThrows(IOException::class.java) { gate.enter { true } }
        assertFalse(gate.reopen())
        first.close()
        first.close()
        assertFalse(gate.closeAndAwait(10))
        second.close()
        assertTrue(gate.closeAndAwait(100))
        assertThrows(IOException::class.java) { gate.enter { true } }
        assertTrue(gate.reopen())
        gate.enter { true }.close()
    }

    @Test
    fun `recovery predicate and retired registration remain rejected after reopening`() = runBlocking<Unit> {
        val pending = AtomicBoolean(true)
        val gate = CreativeComicRequestGate(pending::get)
        assertTrue(gate.closeAndAwait(100))
        assertTrue(gate.reopen())
        assertThrows(IOException::class.java) { gate.enter { true } }
        pending.set(false)
        assertThrows(IOException::class.java) { gate.enter { false } }
        gate.enter { true }.close()
        pending.set(true)
        assertThrows(IOException::class.java) { gate.enter { true } }
    }
}
