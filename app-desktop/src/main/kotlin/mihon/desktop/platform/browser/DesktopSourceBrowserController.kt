package mihon.desktop.platform.browser

import com.sun.jna.Platform
import eu.kanade.tachiyomi.network.CookieApplyResult
import eu.kanade.tachiyomi.network.CookieApplyStatus
import eu.kanade.tachiyomi.network.CookieProjectionResult
import eu.kanade.tachiyomi.network.CookieScope
import eu.kanade.tachiyomi.network.CookieSnapshot
import eu.kanade.tachiyomi.network.DesktopCookieJar
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import mihon.data.sync.session.CreativeComicAccountProof
import mihon.desktop.extension.CreativeComicBrowserStorage
import mihon.desktop.extension.CreativeComicMaterialSettlement
import mihon.desktop.extension.CreativeComicSessionRuntime
import mihon.desktop.network.BrowserAccessTokenCapture
import mihon.desktop.network.BrowserUserAgentProjectionPort
import mihon.desktop.network.DesktopBrowserLoginTicket
import mihon.desktop.network.DesktopPreparedBrowserCommit
import mihon.desktop.network.DesktopSourceBrowserCookies
import mihon.desktop.network.SourceBrowserNetworkContext
import mihon.desktop.network.SourceBrowserOpenException
import mihon.desktop.network.SourceBrowserOpenFailure
import mihon.desktop.network.SourceBrowserRoute
import mihon.desktop.network.isUnseededLegacyCookie
import mihon.desktop.network.isWindowsSiteBrowse
import mihon.desktop.network.windowsSiteBrowseId
import mihon.desktop.platform.DesktopNetworkHelper
import mihon.desktop.platform.DesktopPlatformPaths
import mihon.domain.sync.security.SyncSecureStore
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import tachiyomi.domain.source.service.BrowserCommitResult
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

enum class DesktopSourceBrowserPurpose { Browse, LoginRecovery, Verification }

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
    private val registeredSources: () -> List<Source> = { emptyList() },
    private val registeredSourceId: (Source) -> Long? = { null },
    private val creativeComicRegistration: (Source) -> String? = { null },
    private val creativeComicSecureStore: () -> SyncSecureStore? = { null },
    private val creativeComicClearRuntime: () -> CreativeComicSessionRuntime? = { null },
) {
    private val sessionState = MutableStateFlow<DesktopSourceBrowserSession?>(null)
    val activeSession: StateFlow<DesktopSourceBrowserSession?> = sessionState.asStateFlow()
    private val feedbackState = MutableStateFlow<DesktopSourceBrowserFailure?>(null)
    val feedback: StateFlow<DesktopSourceBrowserFailure?> = feedbackState.asStateFlow()
    private val clearingState = MutableStateFlow(false)
    val clearing: StateFlow<Boolean> = clearingState.asStateFlow()
    private val clearCanDismissState = MutableStateFlow(false)
    val clearCanDismiss: StateFlow<Boolean> = clearCanDismissState.asStateFlow()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val current = AtomicReference<Active?>()
    private val stopped = AtomicBoolean()
    private val openAdmission = Any()
    private val recoveryAdmission = Mutex()

    @Volatile private var clearRecovery: DesktopSourceCookieClearer? = null
    private val creativeComicAccountProof = CreativeComicAccountProof()

    private class Active(
        val session: DesktopSourceBrowserSession,
        val cookieScope: CookieScope,
        val context: SourceBrowserNetworkContext,
        val purpose: DesktopSourceBrowserPurpose,
        val ticket: DesktopBrowserLoginTicket?,
        val isCurrentSource: () -> Boolean,
        val sourceId: Long,
        val source: Source,
        val target: HttpUrl,
        val browserChanges: DesktopCookieJar.BrowserChanges?,
    ) {
        val cancelled = AtomicBoolean()
        val imported = AtomicBoolean()
        val retrying = AtomicBoolean()

        @Volatile var base: CookieSnapshot? = null

        @Volatile var webProof: CookieSnapshot? = null

        @Volatile var operation: DesktopPreparedBrowserCommit? = null

        @Volatile var result: CookieApplyResult? = null

        @Volatile var materialOperationId: String? = null

        @Volatile var lease: AutoCloseable? = null

        @Volatile var observer: AutoCloseable? = null

        @Volatile var watch: Job? = null

        @Volatile var cleanup: Job? = null

        @Volatile var returning = false

        @Volatile var cancelling = false

        @Volatile var clearAttempt: ClearAttempt? = null

        @Volatile var actionToken: Any = Any()
    }

    private class ClearAttempt(
        val confirmation: DesktopSourceBrowserClearConfirmation,
        val service: DesktopSourceCookieClearer,
    ) {
        @Volatile var done = CompletableDeferred<Unit>()

        @Volatile var result: CookieApplyResult? = null
    }

    private class WorkFailure(val reason: DesktopSourceBrowserFailure) :
        IllegalStateException("Source browser operation failed")

    suspend fun prepareClear(
        session: DesktopSourceBrowserSession,
    ): Result<DesktopSourceBrowserClearConfirmation> = withContext(
        Dispatchers.IO,
    ) {
        val owned = current.get()?.takeIf { it.session === session }
            ?: return@withContext Result.failure(SourceBrowserOpenException(SourceBrowserOpenFailure.InvalidSource))
        if (owned.context.isolatedBrowse) {
            return@withContext Result.failure(SourceBrowserOpenException(SourceBrowserOpenFailure.Unavailable))
        }
        val clearAccount = owned.sourceId == CreativeComicBrowserStorage.SOURCE_ID
        if (clearAccount &&
            (
                !Platform.isWindows() || creativeComicRegistration(owned.source) == null ||
                    owned.cookieScope != CreativeComicSessionRuntime.CLEAR_SCOPE || creativeComicClearRuntime() == null
                )
        ) {
            return@withContext Result.failure(SourceBrowserOpenException(SourceBrowserOpenFailure.Unavailable))
        }
        if (!sourceCurrent(owned) || owned.cancelled.get() || owned.clearAttempt != null || owned.returning ||
            session.state.value.phase != DesktopSourceBrowserSession.Phase.Ready ||
            helper.cookieJar.status.value != CookieApplyStatus.Ready
        ) {
            return@withContext Result.failure(SourceBrowserOpenException(SourceBrowserOpenFailure.Busy))
        }
        val actionToken = owned.actionToken
        val snapshot = helper.cookieJar.snapshot(owned.cookieScope)
        val boundaries = owned.cookieScope.allowedHosts.mapTo(linkedSetOf()) { host ->
            HttpUrl.Builder().scheme("https").host(host).build().topPrivateDomain() ?: host
        }
        val sources = runCatching { registeredSources().asSequence().take(4097).toList() }.getOrNull()
            ?: return@withContext Result.failure(SourceBrowserOpenException(SourceBrowserOpenFailure.Unavailable))
        if (sources.size >
            4096
        ) {
            return@withContext Result.failure(SourceBrowserOpenException(SourceBrowserOpenFailure.Unavailable))
        }
        val labels = linkedMapOf<Long, DesktopSourceBrowserRelatedSource>()
        labels[owned.sourceId] =
            DesktopSourceBrowserRelatedSource(owned.sourceId, safeSourceName(owned.source, session.displayHost))
        for (source in sources) {
            val host = runCatching { (source as? HttpSource)?.baseUrl?.toHttpUrlOrNull()?.host }.getOrNull() ?: continue
            if (boundaries.none { host == it || host.endsWith(".$it") }) continue
            val id = runCatching { registeredSourceId(source) }.getOrNull() ?: continue
            labels[id] = DesktopSourceBrowserRelatedSource(id, safeSourceName(source, host))
            if (labels.size >
                256
            ) {
                return@withContext Result.failure(SourceBrowserOpenException(SourceBrowserOpenFailure.Unavailable))
            }
        }
        Result.success(
            DesktopSourceBrowserClearConfirmation(
                session.displayHost,
                (
                    snapshot.scope.allowedHosts + snapshot.cookies.map {
                        it.canonicalDomain
                    } + boundaries
                    ).toSet(),
                labels.values.toList(),
                owned,
                snapshot.scope,
                snapshot.revision,
                snapshot.epoch,
                session.state.value.phase,
                actionToken,
                includesCreativeComicAccount = clearAccount,
            ),
        )
    }

    private fun safeSourceName(source: Source, fallback: String): String =
        runCatching { source.name }.getOrDefault(fallback).asSequence().filterNot { it.isISOControl() }
            .take(128).joinToString("").ifBlank { fallback }

    suspend fun confirmClear(confirmation: DesktopSourceBrowserClearConfirmation): Result<Unit> {
        currentCoroutineContext().ensureActive()
        val owned = current.get()?.takeIf { it === confirmation.owner }
            ?: return failure(DesktopSourceBrowserFailure.InvalidSource)
        if (owned.context.isolatedBrowse) return failure(DesktopSourceBrowserFailure.InvalidSource)
        val attempt = synchronized(owned) {
            val snapshot = helper.cookieJar.snapshot(owned.cookieScope)
            if (!sourceCurrent(owned) || owned.cancelled.get() || owned.cancelling || owned.returning ||
                owned.clearAttempt != null ||
                owned.session.state.value.phase != confirmation.phase ||
                confirmation.phase != DesktopSourceBrowserSession.Phase.Ready ||
                helper.cookieJar.status.value != CookieApplyStatus.Ready ||
                snapshot.revision != confirmation.revision ||
                owned.actionToken !== confirmation.actionToken ||
                snapshot.epoch != confirmation.epoch || !confirmation.consumed.compareAndSet(false, true) ||
                (owned.operation != null && owned.result == null)
            ) {
                null
            } else {
                val runtime = if (confirmation.includesCreativeComicAccount) {
                    creativeComicClearRuntime() ?: return@synchronized null
                } else {
                    null
                }
                ClearAttempt(confirmation, DesktopSourceCookieClearer(paths, helper, runtime)).also {
                    owned.clearAttempt = it
                    clearingState.value = true
                    clearCanDismissState.value = false
                    feedbackState.value = null
                }
            }
        } ?: return failure(DesktopSourceBrowserFailure.ConcurrentMutation)
        return runClear(owned, attempt, retry = false)
    }

    private suspend fun runClear(owned: Active, attempt: ClearAttempt, retry: Boolean): Result<Unit> = withContext(
        NonCancellable + Dispatchers.IO,
    ) {
        try {
            // No return/import callback runs here. Host.close verifies the old process and profile release.
            owned.session.discardAndClose()
            owned.lease?.close()
            owned.lease = null
            val result = attempt.service.execute(attempt.confirmation, retry) {
                !owned.cancelled.get() && owned.clearAttempt === attempt &&
                    if (retry && attempt.confirmation.includesCreativeComicAccount) {
                        !stopped.get() && current.get() === owned
                    } else {
                        sourceCurrent(owned)
                    }
            }
            attempt.result = result
            owned.result = result
            if (result is CookieApplyResult.Applied && result.committed) {
                owned.cancelled.set(true)
                owned.ticket?.cancel()
                owned.clearAttempt = null
                feedbackState.value = null
                clearCanDismissState.value = false
                windowClosed(owned.session)
                Result.success(Unit)
            } else {
                clearCanDismissState.value =
                    helper.cookieJar.status.value == CookieApplyStatus.Ready && !attempt.service.cleanupPending
                failure(
                    if (result is CookieApplyResult.Applied || result == CookieApplyResult.NothingPending) {
                        DesktopSourceBrowserFailure.CommitFailed
                    } else {
                        reason(result)
                    },
                )
            }
        } catch (_: Exception) {
            attempt.result = attempt.service.result
            clearCanDismissState.value = owned.session.state.value.phase == DesktopSourceBrowserSession.Phase.Closed &&
                helper.cookieJar.status.value == CookieApplyStatus.Ready && !attempt.service.cleanupPending
            failure(
                if (attempt.service.cleanupPending ||
                    owned.session.state.value.phase != DesktopSourceBrowserSession.Phase.Closed
                ) {
                    DesktopSourceBrowserFailure.CleanupPending
                } else {
                    DesktopSourceBrowserFailure.CommitFailed
                },
            )
        } finally {
            clearingState.value = false
            attempt.done.complete(Unit)
        }
    }

    fun dismissClearFailure(session: DesktopSourceBrowserSession): Boolean {
        val owned = current.get()?.takeIf { it.session === session } ?: return false
        synchronized(owned) {
            if (owned.clearAttempt == null || clearingState.value || !clearCanDismissState.value ||
                helper.cookieJar.status.value != CookieApplyStatus.Ready ||
                session.state.value.phase != DesktopSourceBrowserSession.Phase.Closed
            ) {
                return false
            }
            owned.clearAttempt = null
            owned.cancelled.set(true)
            owned.result = CookieApplyResult.StorageFailure
        }
        owned.ticket?.cancel()
        clearCanDismissState.value = false
        feedbackState.value = null
        windowClosed(session)
        return true
    }

    suspend fun open(
        sourceId: Long,
        source: Source,
        url: HttpUrl,
        networkContext: SourceBrowserNetworkContext,
        purpose: DesktopSourceBrowserPurpose = DesktopSourceBrowserPurpose.Browse,
        ticket: DesktopBrowserLoginTicket? = null,
        verificationCookieNames: Set<String> = emptySet(),
        isCurrentSource: () -> Boolean = { true },
    ): Result<Unit> {
        if (stopped.get() || !runCatching { isCurrentSource() && networkContext.isCurrent() }.getOrDefault(false)) {
            return failure(DesktopSourceBrowserFailure.InvalidSource)
        }
        if (purpose == DesktopSourceBrowserPurpose.LoginRecovery && (ticket == null || networkContext.isolatedBrowse)) {
            return failure(DesktopSourceBrowserFailure.InvalidSource)
        }
        if (purpose == DesktopSourceBrowserPurpose.Verification) {
            check(networkContext.isolatedBrowse && ticket == null)
            val displayed = current.get()
            if (displayed != null && displayed.context.isolatedBrowse && displayed.source === source &&
                displayed.target.scheme == url.scheme && displayed.target.host == url.host &&
                displayed.target.port == url.port && sourceCurrent(displayed) && !displayed.cancelled.get() &&
                displayed.session.requestForeground(verificationCookieNames)
            ) {
                return Result.success(Unit)
            }
        }
        lateinit var owned: Active
        val hostFactory = if (Platform.isMac()) {
            MacSourceBrowserPlatformHost.factory(paths.configDir, networkContext)
        } else {
            val browserPaths = if (networkContext.isolatedBrowse) {
                paths.copy(configDir = paths.configDir.resolve("source-browser/isolated/$sourceId"))
            } else {
                paths
            }
            WindowsSourceBrowserPlatformHost.factory(browserPaths, null, networkContext)
        }
        val session = DesktopSourceBrowserSession.createForPlatform(
            hostFactory,
            url,
            networkContext = networkContext,
            prepareNavigation = { native -> prepare(owned, native) },
            navigationAllowed = { sourceCurrent(owned) && !owned.cancelled.get() && owned.clearAttempt == null },
            onReturn = { native -> returned(owned, native) },
            verificationPage = purpose == DesktopSourceBrowserPurpose.Verification,
            verificationCookieNames = verificationCookieNames,
        )
        owned = Active(
            session,
            CookieScope(
                if (Platform.isWindows() && purpose == DesktopSourceBrowserPurpose.Browse &&
                    sourceId != CreativeComicBrowserStorage.SOURCE_ID
                ) {
                    windowsSiteBrowseId(sourceId)
                } else {
                    "source-browser-$sourceId"
                },
                networkContext.cookieHosts + url.host,
            ),
            networkContext,
            purpose,
            ticket,
            isCurrentSource,
            sourceId,
            source,
            url,
            if (networkContext.isolatedBrowse) null else helper.cookieJar.observeBrowserChanges(),
        )
        val admitted = synchronized(openAdmission) {
            !stopped.get() && !recoveryAdmission.isLocked && clearRecovery == null &&
                current.compareAndSet(null, owned)
        }
        if (!admitted) return failure(DesktopSourceBrowserFailure.Busy)
        feedbackState.value = null
        sessionState.value = session
        owned.observer = ticket?.observeTerminal {
            // Ticket callbacks only schedule local work; they never enter COM or wait for a session lock.
            if (owned.result == null && !owned.imported.get()) cancelOwned(owned)
        }
        owned.watch = scope.launch {
            while (current.get() === owned) {
                if (session.state.value.phase == DesktopSourceBrowserSession.Phase.Closed &&
                    owned.clearAttempt == null
                ) {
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
                        DesktopSourceBrowserSession.Phase.Ready,
                        DesktopSourceBrowserSession.Phase.Failed,
                        DesktopSourceBrowserSession.Phase.CleanupPending,
                        DesktopSourceBrowserSession.Phase.Closed,
                    )
                }
            }
            if (state.phase == DesktopSourceBrowserSession.Phase.Ready && !owned.cancelled.get()) {
                Result.success(Unit)
            } else {
                if (purpose == DesktopSourceBrowserPurpose.Verification && cancelOwned(owned)) owned.cleanup?.join()
                failure(
                    when (state.openReason) {
                        SourceBrowserOpenFailure.RuntimeMissing -> DesktopSourceBrowserFailure.RuntimeMissing
                        SourceBrowserOpenFailure.NetworkContextUnsupported ->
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

    internal suspend fun resumePendingCreativeComicClear(source: Source, isCurrentSource: () -> Boolean): Result<Unit> =
        recoverConfirmedCreativeComicClear(source, isCurrentSource)?.let(::failure) ?: Result.success(Unit)

    private suspend fun recoverConfirmedCreativeComicClear(
        source: Source,
        isCurrentSource: () -> Boolean,
    ): DesktopSourceBrowserFailure? {
        val record = (helper.cookieJar.status.value as? CookieApplyStatus.Blocked)?.record
            ?.takeIf { it.materialParticipantId == CreativeComicSessionRuntime.CLEAR_PARTICIPANT_ID }
        if (record == null && clearRecovery == null) return null
        val admitted = synchronized(openAdmission) {
            current.get() == null && !stopped.get() &&
                recoveryAdmission.tryLock()
        }
        if (!admitted) return DesktopSourceBrowserFailure.Busy
        try {
            val previous = clearRecovery
            if (previous != null && previous.cleanupPending) {
                withContext(NonCancellable + Dispatchers.IO) { previous.close() }
                clearRecovery = null
            }
            if (record == null) return null
            val runtime = creativeComicClearRuntime()
            if (runtime == null || record.scope != CreativeComicSessionRuntime.CLEAR_SCOPE ||
                creativeComicRegistration(source) == null || !isCurrentSource()
            ) {
                return DesktopSourceBrowserFailure.NativeApplyPending
            }
            val service = DesktopSourceCookieClearer(paths, helper, runtime, record.operationId)
            clearRecovery = service
            val result = withContext(NonCancellable + Dispatchers.IO) {
                service.resumeCreativeComic { !stopped.get() && isCurrentSource() }
            }
            return if (result is CookieApplyResult.Applied) {
                if (result.committed) DesktopSourceBrowserFailure.InvalidSource else null
            } else {
                reason(result)
            }
        } catch (_: Exception) {
            return DesktopSourceBrowserFailure.CleanupPending
        } finally {
            if (clearRecovery?.cleanupPending != true) clearRecovery = null
            recoveryAdmission.unlock()
        }
    }

    private suspend fun prepare(owned: Active, native: DesktopSourceBrowserCookies) = withContext(Dispatchers.IO) {
        if (!sourceCurrent(owned) || owned.cancelled.get()) throw WorkFailure(DesktopSourceBrowserFailure.InvalidSource)
        if (owned.context.isolatedBrowse) return@withContext
        owned.lease?.close()
        val port =
            BrowserUserAgentProjectionPort(native.projectionPort(), onApplied = { target, leaseCurrent ->
                val web = owned.webProof
                val base = owned.base
                if (web == null || base == null) {
                    true
                } else {
                    helper.bindBrowserUserAgent(
                        owned.target,
                        owned.context.userAgent,
                        base,
                        web,
                        target,
                        leaseCurrent,
                    )
                }
            })
        owned.lease = helper.sourceSessionApplier.bindProjection(port)
        when (helper.sourceSessionApplier.recover()) {
            is CookieApplyResult.Applied, CookieApplyResult.NothingPending -> Unit
            else -> throw failWork(DesktopSourceBrowserFailure.NativeApplyPending)
        }
        // A finished foreign clear has no active marker. Refresh once through the original gate
        // before taking a seed snapshot; the periodic identity check remains entirely local.
        helper.cookieJar.get(owned.target)
        if (!sourceCurrent(owned) || owned.cancelled.get()) throw failWork(DesktopSourceBrowserFailure.InvalidSource)
        val base = helper.cookieJar.snapshot(owned.cookieScope)
        val seed = port.withLease { current.get() === owned && !owned.cancelled.get() && !stopped.get() }
            .replaceScope(UUID.randomUUID().toString(), base)
        if (seed != CookieProjectionResult.Applied) throw failWork(DesktopSourceBrowserFailure.SnapshotIncomplete)
        if (!sourceCurrent(owned) || owned.cancelled.get()) throw failWork(DesktopSourceBrowserFailure.InvalidSource)
        owned.base = base
    }

    private suspend fun returned(owned: Active, native: DesktopSourceBrowserCookies) {
        synchronized(owned) {
            if (owned.clearAttempt != null || owned.cancelling ||
                owned.returning
            ) {
                throw failWork(DesktopSourceBrowserFailure.Busy)
            }
            owned.returning = true
            owned.actionToken = Any()
        }
        try {
            returnedWork(owned, native)
        } finally {
            synchronized(owned) { owned.returning = false }
        }
    }

    private suspend fun returnedWork(owned: Active, native: DesktopSourceBrowserCookies) {
        if (owned.cancelled.get()) throw failWork(DesktopSourceBrowserFailure.Cancelled)
        if (owned.context.isolatedBrowse) return
        val status = helper.cookieJar.status.value
        if (status != CookieApplyStatus.Ready) {
            val materialOperation = owned.materialOperationId
            if (owned.sourceId == CreativeComicBrowserStorage.SOURCE_ID) {
                val pending = (status as? CookieApplyStatus.Blocked)?.record
                if (materialOperation == null || pending?.operationId != materialOperation ||
                    pending.scope != owned.cookieScope ||
                    pending.materialParticipantId != CreativeComicMaterialSettlement.PARTICIPANT_ID
                ) {
                    throw failWork(DesktopSourceBrowserFailure.NativeApplyPending)
                }
            }
            // A prior claimed commit has a durable result. Retrying its projection is not a new import.
            owned.retrying.set(true)
            try {
                val result = withContext(NonCancellable) { helper.sourceSessionApplier.retry(materialOperation) }
                owned.result = result
                if (result !is CookieApplyResult.Applied) throw failWork(reason(result))
                if (materialOperation != null && !result.committed) {
                    throw failWork(DesktopSourceBrowserFailure.CommitFailed)
                }
                val base = owned.base
                val web = owned.webProof
                if (base != null &&
                    web != null
                ) {
                    requireNotNull(owned.browserChanges).committed(base, web, result.snapshot)
                }
                owned.imported.set(true)
                return
            } finally {
                owned.retrying.set(false)
            }
        }
        val base = owned.base ?: throw failWork(DesktopSourceBrowserFailure.SnapshotIncomplete)
        val observed = native.captureForReturn(base)
            ?: throw failWork(DesktopSourceBrowserFailure.SnapshotIncomplete)
        // An absent key is a deletion only if this visit could have sent it to the browser.
        // Retain the original record for the three-way merge; concurrent HTTP changes still win.
        val captured = if (owned.cookieScope.isWindowsSiteBrowse()) {
            val observedKeys = observed.cookies.mapTo(mutableSetOf()) { it.key } + observed.explicitDeletes
            val unseen = base.cookies.filter { it.isUnseededLegacyCookie() && it.key !in observedKeys }
            observed.copy(cookies = observed.cookies + unseen)
        } else {
            observed
        }
        if (!sourceCurrent(owned)) throw failWork(DesktopSourceBrowserFailure.InvalidSource)
        if (owned.purpose == DesktopSourceBrowserPurpose.LoginRecovery && owned.ticket?.isActive != true) {
            throw failWork(DesktopSourceBrowserFailure.Cancelled)
        }
        val material = if (owned.sourceId == CreativeComicBrowserStorage.SOURCE_ID) {
            prepareCreativeComicReturn(owned, native, base, captured)
        } else {
            null
        }
        val commitSnapshot = material?.cookieSnapshot ?: captured
        owned.webProof = commitSnapshot
        val operation = DesktopPreparedBrowserCommit { claim ->
            val result = if (material == null) {
                helper.sourceSessionApplier.apply(base, captured) {
                    sourceCurrent(owned) && !owned.cancelled.get() && claim()
                }
            } else {
                owned.materialOperationId = material.operationId
                material.apply(helper.sourceSessionApplier, claim)
            }
            owned.result = result
            if (result is CookieApplyResult.Applied) {
                requireNotNull(owned.browserChanges).committed(base, commitSnapshot, result.snapshot)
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

    private suspend fun prepareCreativeComicReturn(
        owned: Active,
        native: DesktopSourceBrowserCookies,
        base: CookieSnapshot,
        captured: CookieSnapshot,
    ): PreparedCreativeComicReturn {
        val windows = (native as? WindowsSourceBrowserPlatformHost)?.native
            ?: throw failWork(DesktopSourceBrowserFailure.SnapshotIncomplete)
        val revision = creativeComicRegistration(owned.source)
            ?: throw failWork(DesktopSourceBrowserFailure.InvalidSource)
        val store = creativeComicSecureStore() ?: throw failWork(DesktopSourceBrowserFailure.CommitFailed)
        fun current() = sourceCurrent(owned) && !owned.cancelled.get() &&
            creativeComicRegistration(owned.source) == revision
        val proxy = when (val route = owned.context.route) {
            SourceBrowserRoute.Direct -> Proxy.NO_PROXY
            is SourceBrowserRoute.HttpProxy -> Proxy(
                Proxy.Type.HTTP,
                InetSocketAddress.createUnresolved(route.host, route.port),
            )
            is SourceBrowserRoute.WindowsSystemProxy ->
                route.proxyFor(CreativeComicAccountProof.ENDPOINT.toHttpUrl().host)
            SourceBrowserRoute.System -> throw failWork(DesktopSourceBrowserFailure.NetworkContextUnsupported)
        }
        return prepareCreativeComicMaterial(
            store,
            base,
            captured,
            current = ::current,
            currentCookies = { helper.cookieJar.snapshot(base.scope) },
            browserCookies = { windows.captureForReturn(base) },
            captureToken = {
                val capture = windows.readCreativeComicAccessToken(
                    CreativeComicBrowserStorage.BROWSER_ORIGIN,
                    ::current,
                )
                    as? BrowserAccessTokenCapture.Present
                capture?.let {
                    CreativeComicBrowserCapture(it.value) { guard ->
                        windows.revalidateCreativeComicAccessToken(it, guard)
                    }
                }
            },
            verifyAccount = { token ->
                val client = helper.clientForSource(owned.sourceId).newBuilder().proxy(proxy).build()
                creativeComicAccountProof.verify(client, token, owned.context.userAgent)
            },
            runtime = creativeComicClearRuntime(),
            reject = { throw failWork(it) },
        )
    }

    fun returnToApp() {
        current.get()?.let { owned ->
            synchronized(owned) {
                if (owned.clearAttempt != null) return
                owned.actionToken = Any()
            }
            owned.session.returnToApp()
        }
    }
    fun retry() {
        current.get()?.let { owned ->
            val attempt = owned.clearAttempt
            if (attempt != null) {
                synchronized(owned) {
                    if (clearingState.value || clearCanDismissState.value) return
                    clearingState.value = true
                    attempt.done = CompletableDeferred()
                }
                scope.launch { runClear(owned, attempt, retry = true) }
                return
            }
        }
        current.get()?.session?.let { session ->
            current.get()?.actionToken = Any()
            if (session.state.value.phase == DesktopSourceBrowserSession.Phase.Ready) {
                session.returnToApp()
            } else {
                session.retry()
            }
        }
    }

    fun cancel(): Boolean = current.get()?.let(::cancelOwned) ?: true

    private fun cancelOwned(owned: Active): Boolean {
        synchronized(owned) {
            if (owned.clearAttempt != null || owned.cancelling || owned.retrying.get() ||
                owned.imported.get()
            ) {
                return false
            }
            owned.cancelling = true
        }
        try {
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
        } finally {
            owned.cancelling = false
        }
    }

    private suspend fun resetNative(owned: Active, native: DesktopSourceBrowserCookies) {
        if (owned.context.isolatedBrowse) return
        // A policy failure can disconnect the engine. Keep the durable gate for the next healthy host.
        if (native.requestPolicyFailed()) return
        if (helper.cookieJar.status.value != CookieApplyStatus.Ready) {
            when (helper.sourceSessionApplier.recover()) {
                is CookieApplyResult.Applied, CookieApplyResult.NothingPending -> Unit
                else -> throw failWork(DesktopSourceBrowserFailure.NativeApplyPending)
            }
        }
        val current = helper.cookieJar.snapshot(owned.cookieScope)
        val port = native.projectionPort()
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
        recoveryAdmission.withLock {
            clearRecovery?.close()
            clearRecovery = null
        }
        current.get()?.let { owned ->
            val clearing = owned.clearAttempt
            if (clearing != null) {
                clearing.done.await()
                clearing.service.close()
                owned.session.discardAndClose()
                owned.clearAttempt = null
                owned.cancelled.set(true)
                owned.result = clearing.result ?: CookieApplyResult.StorageFailure
                owned.ticket?.cancel()
                windowClosed(owned.session)
                scope.cancel()
                return@withContext
            }
            val operation = owned.operation
            if (operation != null && !operation.cancel()) operation.awaitResult()
            owned.cancelled.set(true)
            owned.session.discardAndClose { resetNative(owned, it) }
            windowClosed(owned.session)
        }
        scope.cancel()
    }

    fun windowClosed(session: DesktopSourceBrowserSession) {
        val owned = current.get()?.takeIf { it.session === session } ?: return
        if (owned.clearAttempt != null) return
        if (session.state.value.phase != DesktopSourceBrowserSession.Phase.Closed ||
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
