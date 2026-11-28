package eu.kanade.tachiyomi.network

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import okhttp3.Interceptor
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import okio.ForwardingSource
import okio.buffer
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * One explicitly scoped source session retains request leases through response body ownership.
 * Recovery state must be a short local read; installed-source identity checks run outside the counting lock.
 */
class SourceSessionRequestGate(private val isRecoveryPending: () -> Boolean = { false }) {
    private val lock = ReentrantLock()
    private val drained = lock.newCondition()
    private var closed = false
    private var requests = 0

    fun enter(isRegistrationOpen: () -> Boolean): AutoCloseable {
        val lease = lock.withLock {
            val unavailable = try {
                closed || isRecoveryPending()
            } catch (_: Exception) {
                true
            }
            if (unavailable || requests == Int.MAX_VALUE) throw IOException("Source session recovery is required")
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
        // An admitted lease is visible to closeAndAwait before any potentially blocking identity lookup.
        var admitted = false
        try {
            val open = try {
                isRegistrationOpen()
            } catch (_: Exception) {
                false
            }
            if (!open) throw IOException("Source session recovery is required")
            admitted = true
            return lease
        } finally {
            if (!admitted) lease.close()
        }
    }

    /** Create once per registration and install outside its entire original interceptor chain. */
    fun interceptor(isRegistrationOpen: () -> Boolean): Interceptor =
        observingInterceptor(isRegistrationOpen) {}

    /** Persist source-local observations before releasing the last ownership of the original response. */
    fun observingInterceptor(
        isRegistrationOpen: () -> Boolean,
        beforeRelease: () -> Unit,
    ): Interceptor = Interceptor { chain ->
        val lease = enter(isRegistrationOpen)
        val released = AtomicBoolean()
        fun release() {
            if (released.compareAndSet(false, true)) {
                try {
                    beforeRelease()
                } finally {
                    lease.close()
                }
            }
        }
        var received: Response? = null
        try {
            val response = chain.proceed(chain.request())
            received = response
            val body = response.body
            if (body.contentLength() == 0L) {
                release()
                response
            } else {
                val source = object : ForwardingSource(body.source()) {
                    override fun read(sink: Buffer, byteCount: Long): Long = try {
                        super.read(sink, byteCount).also { if (it == -1L) release() }
                    } catch (failure: Throwable) {
                        try {
                            close()
                        } catch (closeFailure: Throwable) {
                            failure.addSuppressed(closeFailure)
                        }
                        throw failure
                    }

                    override fun close() {
                        try {
                            super.close()
                        } finally {
                            release()
                        }
                    }
                }.buffer()
                response.newBuilder().body(
                    object : ResponseBody() {
                        override fun contentType() = body.contentType()
                        override fun contentLength() = body.contentLength()
                        override fun source() = source
                    },
                ).build()
            }
        } catch (failure: Throwable) {
            try {
                received?.close()
            } catch (closeFailure: Throwable) {
                failure.addSuppressed(closeFailure)
            } finally {
                release()
            }
            throw failure
        }
    }

    /**
     * Timeout or cancellation after closure keeps the gate closed; the owner may retry draining later.
     * The caller must serialize clear/import/recovery authority: this gate only counts and blocks requests.
     */
    suspend fun closeAndAwait(timeoutMillis: Long = 5000): Boolean {
        require(timeoutMillis >= 0)
        return runInterruptible(Dispatchers.IO) {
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

    /**
     * Only the serialized transaction owner may reopen; draining alone does not grant that authority.
     * Recovery pending is checked again at admission even after the explicit gate reopens.
     */
    fun reopen(): Boolean = lock.withLock {
        if (requests != 0) return@withLock false
        closed = false
        true
    }

    /** The serialized owner may abandon a drain only while every persisted and runtime material is unchanged. */
    fun resumeUnchanged(): Boolean = lock.withLock {
        closed = false
        true
    }
}
