package mihon.desktop.platform.browser

import eu.kanade.tachiyomi.network.CookieApplyResult
import eu.kanade.tachiyomi.network.CookieApplyStatus
import eu.kanade.tachiyomi.network.CookieProjectionResult
import eu.kanade.tachiyomi.network.CookieScope
import eu.kanade.tachiyomi.network.CookieSnapshot
import eu.kanade.tachiyomi.source.Source
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import mihon.desktop.network.DesktopBrowserLoginTicket
import mihon.desktop.network.DesktopPreparedBrowserCommit
import mihon.desktop.network.SourceBrowserNetworkContext
import mihon.desktop.network.SourceBrowserOpenException
import mihon.desktop.network.SourceBrowserOpenFailure
import mihon.desktop.network.WindowsCookieProjectionPort
import mihon.desktop.network.WindowsSourceBrowserHost
import mihon.desktop.platform.DesktopNetworkHelper
import mihon.desktop.platform.DesktopPlatformPaths
import okhttp3.HttpUrl
import tachiyomi.domain.source.service.BrowserCommitResult
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

enum class DesktopSourceBrowserPurpose { Browse, LoginRecovery }

enum class DesktopSourceBrowserFailure {
    RuntimeMissing,
    NetworkContextUnsupported,
    Unavailable,
    Busy,
    InvalidSource,
    SnapshotIncomplete,
    CookiesRejected,
    ConcurrentMutation,
    CommitFailed,
    NativeApplyPending,
    Cancelled,
    TimedOut,
    CleanupPending,
}

/** Instance-owned window orchestration. Construction never creates a native browser. */
class DesktopSourceBrowserController(
    private val paths: DesktopPlatformPaths,
    private val helper: DesktopNetworkHelper,
) {
    private val sessionState = MutableStateFlow<WindowsSourceBrowserSession?>(null)
    val activeSession: StateFlow<WindowsSourceBrowserSession?> = sessionState.asStateFlow()
    private val feedbackState = MutableStateFlow<DesktopSourceBrowserFailure?>(null)
    val feedback: StateFlow<DesktopSourceBrowserFailure?> = feedbackState.asStateFlow()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val current = AtomicReference<Active?>()
    private val stopped = AtomicBoolean()

    private class Active(
        val session: WindowsSourceBrowserSession,
        val cookieScope: CookieScope,
        val context: SourceBrowserNetworkContext,
        val purpose: DesktopSourceBrowserPurpose,
        val ticket: DesktopBrowserLoginTicket?,
        val isCurrentSource: () -> Boolean,
    ) {
        val cancelled = AtomicBoolean()
        val imported = AtomicBoolean()
        val retrying = AtomicBoolean()

        @Volatile var base: CookieSnapshot? = null

        @Volatile var operation: DesktopPreparedBrowserCommit? = null

        @Volatile var result: CookieApplyResult? = null

        @Volatile var lease: AutoCloseable? = null

        @Volatile var observer: AutoCloseable? = null

        @Volatile var watch: Job? = null

        @Volatile var cleanup: Job? = null
    }

    private class WorkFailure(val reason: DesktopSourceBrowserFailure) :
        IllegalStateException("Source browser operation failed")

    suspend fun open(
        sourceId: Long,
        source: Source,
        url: HttpUrl,
        networkContext: SourceBrowserNetworkContext,
        purpose: DesktopSourceBrowserPurpose = DesktopSourceBrowserPurpose.Browse,
        ticket: DesktopBrowserLoginTicket? = null,
        isCurrentSource: () -> Boolean = { true },
    ): Result<Unit> {
        if (stopped.get() || !runCatching { isCurrentSource() && networkContext.isCurrent() }.getOrDefault(false)) {
            return failure(DesktopSourceBrowserFailure.InvalidSource)
        }
        if (purpose == DesktopSourceBrowserPurpose.LoginRecovery && ticket == null) {
            return failure(DesktopSourceBrowserFailure.InvalidSource)
        }
        lateinit var owned: Active
        val session = WindowsSourceBrowserSession.create(
            paths,
            url,
            networkContext = networkContext,
            prepareNavigation = { native -> prepare(owned, native) },
            navigationAllowed = { sourceCurrent(owned) && !owned.cancelled.get() },
            onReturn = { native -> returned(owned, native) },
        )
        owned = Active(
            session,
            CookieScope(
                "source-browser-$sourceId",
                networkContext.allowedOrigins.mapTo(linkedSetOf(url.host)) { it.host },
            ),
            networkContext,
            purpose,
            ticket,
            isCurrentSource,
        )
        if (!current.compareAndSet(null, owned)) return failure(DesktopSourceBrowserFailure.Busy)
        feedbackState.value = null
        sessionState.value = session
        owned.observer = ticket?.observeTerminal {
            // Ticket callbacks only schedule local work; they never enter COM or wait for a session lock.
            if (owned.result == null && !owned.imported.get()) cancelOwned(owned)
        }
        owned.watch = scope.launch {
            while (current.get() === owned) {
                if (session.state.value.phase == WindowsSourceBrowserSession.Phase.Closed) {
                    windowClosed(session)
                    break
                }
                if (!owned.cancelled.get() && !sourceCurrent(owned)) cancelOwned(owned)
                delay(50)
            }
        }
        return try {
            val state = withTimeout(25_000) {
                session.state.first {
                    it.phase in setOf(
                        WindowsSourceBrowserSession.Phase.Ready,
                        WindowsSourceBrowserSession.Phase.Failed,
                        WindowsSourceBrowserSession.Phase.CleanupPending,
                        WindowsSourceBrowserSession.Phase.Closed,
                    )
                }
            }
            if (state.phase == WindowsSourceBrowserSession.Phase.Ready && !owned.cancelled.get()) {
                Result.success(Unit)
            } else {
                failure(
                    when (state.openReason) {
                        WindowsSourceBrowserHost.Reason.RuntimeMissing -> DesktopSourceBrowserFailure.RuntimeMissing
                        WindowsSourceBrowserHost.Reason.NetworkContextUnsupported ->
                            DesktopSourceBrowserFailure.NetworkContextUnsupported
                        else -> feedbackState.value ?: DesktopSourceBrowserFailure.Unavailable
                    },
                )
            }
        } catch (cancelled: CancellationException) {
            cancelOwned(owned)
            throw cancelled
        }
    }

    private suspend fun prepare(owned: Active, native: WindowsSourceBrowserHost) = withContext(Dispatchers.IO) {
        if (!sourceCurrent(owned) || owned.cancelled.get()) throw WorkFailure(DesktopSourceBrowserFailure.InvalidSource)
        owned.lease?.close()
        val port = WindowsCookieProjectionPort(native)
        owned.lease = helper.sourceSessionApplier.bindProjection(port)
        when (helper.sourceSessionApplier.recover()) {
            is CookieApplyResult.Applied, CookieApplyResult.NothingPending -> Unit
            else -> throw failWork(DesktopSourceBrowserFailure.NativeApplyPending)
        }
        val base = helper.cookieJar.snapshot(owned.cookieScope)
        val seed = port.withLease { current.get() === owned && !owned.cancelled.get() && !stopped.get() }
            .replaceScope(UUID.randomUUID().toString(), base)
        if (seed != CookieProjectionResult.Applied) throw failWork(DesktopSourceBrowserFailure.SnapshotIncomplete)
        if (!sourceCurrent(owned) || owned.cancelled.get()) throw failWork(DesktopSourceBrowserFailure.InvalidSource)
        owned.base = base
    }

    private suspend fun returned(owned: Active, native: WindowsSourceBrowserHost) {
        if (owned.cancelled.get()) throw failWork(DesktopSourceBrowserFailure.Cancelled)
        if (helper.cookieJar.status.value != CookieApplyStatus.Ready) {
            // A prior claimed commit has a durable result. Retrying its projection is not a new import.
            owned.retrying.set(true)
            try {
                val result = withContext(NonCancellable) { helper.sourceSessionApplier.retry() }
                owned.result = result
                if (result !is CookieApplyResult.Applied) throw failWork(reason(result))
                owned.imported.set(true)
                return
            } finally {
                owned.retrying.set(false)
            }
        }
        val base = owned.base ?: throw failWork(DesktopSourceBrowserFailure.SnapshotIncomplete)
        val captured = native.captureCookies(base) as? WindowsSourceBrowserHost.CookieCaptureResult.Complete
            ?: throw failWork(DesktopSourceBrowserFailure.SnapshotIncomplete)
        if (!sourceCurrent(owned)) throw failWork(DesktopSourceBrowserFailure.InvalidSource)
        if (owned.purpose == DesktopSourceBrowserPurpose.LoginRecovery && owned.ticket?.isActive != true) {
            throw failWork(DesktopSourceBrowserFailure.Cancelled)
        }
        val operation = DesktopPreparedBrowserCommit { claim ->
            val result = helper.sourceSessionApplier.apply(base, captured.snapshot) {
                sourceCurrent(owned) && !owned.cancelled.get() && claim()
            }
            owned.result = result
            if (result is CookieApplyResult.Applied) {
                owned.imported.set(true)
                BrowserCommitResult.Applied(
                    result.snapshot.cookies.mapTo(linkedSetOf()) {
                        it.name
                    },
                    result.snapshot.cookies.size,
                )
            } else {
                feedbackState.value = reason(result)
                if (result == CookieApplyResult.Cancelled) BrowserCommitResult.Cancelled else BrowserCommitResult.Failed
            }
        }
        owned.operation = operation
        val result = if (owned.purpose == DesktopSourceBrowserPurpose.LoginRecovery) {
            if (owned.ticket?.prepare(operation) != true) throw failWork(DesktopSourceBrowserFailure.Cancelled)
            operation.awaitResult()
        } else {
            operation.apply { sourceCurrent(owned) && !owned.cancelled.get() }
        }
        if (result !is BrowserCommitResult.Applied) {
            throw failWork(feedbackState.value ?: DesktopSourceBrowserFailure.CommitFailed)
        }
        feedbackState.value = null
    }

    fun returnToApp() {
        current.get()?.session?.returnToApp()
    }
    fun retry() {
        current.get()?.session?.let { session ->
            if (session.state.value.phase == WindowsSourceBrowserSession.Phase.Ready) {
                session.returnToApp()
            } else {
                session.retry()
            }
        }
    }

    fun cancel(): Boolean = current.get()?.let(::cancelOwned) ?: true

    private fun cancelOwned(owned: Active): Boolean {
        if (owned.retrying.get() || owned.imported.get()) return false
        val operation = owned.operation
        if (operation != null && !operation.cancel() && owned.result == null) return false
        owned.cancelled.set(true)
        owned.ticket?.cancel()
        synchronized(owned) {
            if (owned.cleanup?.isActive != true) {
                owned.cleanup = scope.launch {
                    try {
                        owned.session.discardAndClose { resetNative(owned, it) }
                        windowClosed(owned.session)
                    } catch (_: Exception) {
                        feedbackState.value = DesktopSourceBrowserFailure.CleanupPending
                    }
                }
            }
        }
        return true
    }

    private suspend fun resetNative(owned: Active, native: WindowsSourceBrowserHost) {
        // The policy handler already closed this failed engine. Keep any durable master gate intact;
        // the next healthy host must recover/seed it, rather than projecting into disconnected COM.
        if (native.state().policyFailed) return
        if (helper.cookieJar.status.value != CookieApplyStatus.Ready) {
            when (helper.sourceSessionApplier.recover()) {
                is CookieApplyResult.Applied, CookieApplyResult.NothingPending -> Unit
                else -> throw failWork(DesktopSourceBrowserFailure.NativeApplyPending)
            }
        }
        val current = helper.cookieJar.snapshot(owned.cookieScope)
        val port = WindowsCookieProjectionPort(native)
        val result = port.replaceScope(UUID.randomUUID().toString(), current)
        if (result == CookieProjectionResult.Unrepresentable) {
            // Unknown legacy master attributes cannot be guessed. Discard this scope in native only;
            // every future open must seed from the master before navigation, so it cannot import it later.
            if (port.replaceScope(UUID.randomUUID().toString(), current.copy(cookies = emptyList())) !=
                CookieProjectionResult.Applied
            ) {
                throw failWork(DesktopSourceBrowserFailure.CleanupPending)
            }
        } else if (result != CookieProjectionResult.Applied) {
            throw failWork(DesktopSourceBrowserFailure.CleanupPending)
        }
    }

    suspend fun closeAndJoin() = withContext(NonCancellable) {
        stopped.set(true)
        current.get()?.let { owned ->
            val operation = owned.operation
            if (operation != null && !operation.cancel()) operation.awaitResult()
            owned.cancelled.set(true)
            owned.session.discardAndClose { resetNative(owned, it) }
            windowClosed(owned.session)
        }
        scope.cancel()
    }

    fun windowClosed(session: WindowsSourceBrowserSession) {
        val owned = current.get()?.takeIf { it.session === session } ?: return
        if (session.state.value.phase != WindowsSourceBrowserSession.Phase.Closed ||
            !current.compareAndSet(owned, null)
        ) {
            return
        }
        owned.observer?.close()
        owned.lease?.close()
        owned.watch?.cancel()
        sessionState.value = null
    }

    private fun sourceCurrent(owned: Active): Boolean = !stopped.get() && current.get() === owned &&
        runCatching { owned.isCurrentSource() && owned.context.isCurrent() }.getOrDefault(false)

    private fun failWork(reason: DesktopSourceBrowserFailure): WorkFailure {
        feedbackState.value = reason
        return WorkFailure(reason)
    }

    private fun reason(result: CookieApplyResult): DesktopSourceBrowserFailure = when (result) {
        is CookieApplyResult.Conflict, CookieApplyResult.Stale -> DesktopSourceBrowserFailure.ConcurrentMutation
        is CookieApplyResult.Pending, is CookieApplyResult.RepairRequired ->
            DesktopSourceBrowserFailure.NativeApplyPending
        is CookieApplyResult.Rejected -> DesktopSourceBrowserFailure.CookiesRejected
        CookieApplyResult.Cancelled -> DesktopSourceBrowserFailure.Cancelled
        else -> DesktopSourceBrowserFailure.CommitFailed
    }

    private fun failure(reason: DesktopSourceBrowserFailure): Result<Unit> {
        feedbackState.value = reason
        val open = when (reason) {
            DesktopSourceBrowserFailure.RuntimeMissing -> SourceBrowserOpenFailure.RuntimeMissing
            DesktopSourceBrowserFailure.NetworkContextUnsupported -> SourceBrowserOpenFailure.NetworkContextUnsupported
            DesktopSourceBrowserFailure.Busy -> SourceBrowserOpenFailure.Busy
            DesktopSourceBrowserFailure.InvalidSource -> SourceBrowserOpenFailure.InvalidSource
            else -> SourceBrowserOpenFailure.Unavailable
        }
        return Result.failure(SourceBrowserOpenException(open))
    }
}
