package mihon.desktop.extension

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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
    fun `closing counts an ongoing registration check without waiting for its lock`() = runBlocking<Unit> {
        val gate = CreativeComicRequestGate()
        val checking = CountDownLatch(1)
        val release = CountDownLatch(1)
        val pending = async(Dispatchers.IO) {
            gate.enter {
                checking.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
        }

        try {
            assertTrue(checking.await(5, TimeUnit.SECONDS))
            assertFalse(withTimeout(2_000) { gate.closeAndAwait(0) })
            val checkedWhileClosed = AtomicBoolean(false)
            assertThrows(IOException::class.java) {
                gate.enter {
                    checkedWhileClosed.set(true)
                    true
                }
            }
            assertFalse(checkedWhileClosed.get())
        } finally {
            release.countDown()
        }
        pending.await().close()
        assertTrue(gate.closeAndAwait(1_000))
        assertTrue(gate.reopen())
    }

    @Test
    fun `cancelling an active drain returns promptly and keeps admission closed until retry`() = runBlocking<Unit> {
        val gate = CreativeComicRequestGate()
        val response = gate.enter { true }
        val draining = launch(Dispatchers.IO) { gate.closeAndAwait(30_000) }

        try {
            withTimeout(5_000) {
                while (true) {
                    try {
                        gate.enter { true }.close()
                    } catch (_: IOException) {
                        break
                    }
                    delay(5)
                }
            }
            draining.cancel()
            withTimeout(2_000) { draining.join() }
            assertThrows(IOException::class.java) { gate.enter { true } }
        } finally {
            response.close()
        }

        assertTrue(gate.closeAndAwait(1_000))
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
