package mihon.desktop.extension

import eu.kanade.tachiyomi.network.SourceSessionRequestGate

/** Preserve Desktop's profile DI identity while sharing request/body ownership with Android. */
class CreativeComicRequestGate(isRecoveryPending: () -> Boolean = { false }) {
    private val delegate = SourceSessionRequestGate(isRecoveryPending)

    internal fun enter(isRegistrationOpen: () -> Boolean): AutoCloseable = delegate.enter(isRegistrationOpen)

    internal fun interceptor(isRegistrationOpen: () -> Boolean) = delegate.interceptor(isRegistrationOpen)

    suspend fun closeAndAwait(timeoutMillis: Long = 5000): Boolean = delegate.closeAndAwait(timeoutMillis)

    fun reopen(): Boolean = delegate.reopen()

    internal fun resumeUnchanged(): Boolean = delegate.resumeUnchanged()
}
