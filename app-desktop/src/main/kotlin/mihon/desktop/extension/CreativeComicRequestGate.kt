package mihon.desktop.extension

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** One profile's CCC requests retain a lease through the returned response body's lifetime. */
class CreativeComicRequestGate(private val isRecoveryPending: () -> Boolean = { false }) {
    private val lock = ReentrantLock()
    private val drained = lock.newCondition()
    private var closed = false
    private var requests = 0

    internal fun enter(isRegistrationOpen: () -> Boolean): AutoCloseable = lock.withLock {
        val unavailable = try {
            closed || isRecoveryPending() || !isRegistrationOpen()
        } catch (_: Exception) {
            true
        }
        if (unavailable || requests == Int.MAX_VALUE) throw IOException("CCC session recovery is required")
        requests++
        object : AutoCloseable {
            private val released = AtomicBoolean()
            override fun close() {
                if (released.compareAndSet(false, true)) {
                    lock.withLock {
                        requests--
                        if (requests == 0) drained.signalAll()
                    }
                }
            }
        }
    }

    /** A timeout keeps the gate closed. The owner can retry after remaining response bodies close. */
    suspend fun closeAndAwait(timeoutMillis: Long = 5000): Boolean {
        require(timeoutMillis >= 0)
        return withContext(Dispatchers.IO) {
            lock.withLock {
                closed = true
                var remaining = TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
                while (requests > 0) {
                    if (remaining <= 0) return@withLock false
                    remaining = drained.awaitNanos(remaining)
                }
                true
            }
        }
    }

    /** Recovery pending is checked again at admission even after the explicit gate reopens. */
    fun reopen(): Boolean = lock.withLock {
        if (requests != 0) return@withLock false
        closed = false
        true
    }
}
