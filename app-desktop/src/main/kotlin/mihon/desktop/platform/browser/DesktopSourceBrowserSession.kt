package mihon.desktop.platform.browser

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.SwingPanel
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import mihon.desktop.network.DesktopSourceBrowserCookies
import mihon.desktop.network.SourceBrowserNetworkContext
import mihon.desktop.network.SourceBrowserOpenFailure
import mihon.desktop.network.WindowsSourceBrowserHost
import mihon.desktop.platform.DesktopPlatformPaths
import okhttp3.HttpUrl
import java.awt.BorderLayout
import java.awt.Canvas
import java.awt.EventQueue
import java.awt.Window
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.FocusAdapter
import java.awt.event.FocusEvent
import java.awt.event.HierarchyBoundsAdapter
import java.awt.event.HierarchyEvent
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.JPanel
import javax.swing.SwingUtilities
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Owns the browser until native cleanup succeeds. Normal return closes native before Closed removes
 * the Compose Window and disposes its Canvas peer. External owners must await closeAndJoin before
 * unmounting the composition. Forced external unmount cannot promise native-before-peer ordering;
 * peer loss retains this cleanup owner and attempts native close without claiming ordered shutdown.
 */
class DesktopSourceBrowserSession private constructor(
    private val hostFactory: DesktopSourceBrowserHost.Factory,
    private val target: HttpUrl,
    private val onReturn: suspend (DesktopSourceBrowserCookies) -> Unit,
    private val networkContext: SourceBrowserNetworkContext?,
    private val prepareNavigation: suspend (DesktopSourceBrowserCookies) -> Unit,
    private val navigationAllowed: () -> Boolean,
    internal val verificationPage: Boolean = false,
    verificationCookieNames: Set<String> = emptySet(),
) {
    enum class Phase { Opening, Ready, Returning, Failed, CleanupPending, Closed }
    enum class Failure { Open, Return, Cleanup }
    data class State(
        val phase: Phase,
        val failure: Failure? = null,
        val focusExitSerial: Long = 0,
        val focusExitDirection: Int = 0,
        val openReason: SourceBrowserOpenFailure? = null,
        val historyNavigating: Boolean = false,
        val verificationCookiesPresent: Boolean = false,
    )

    val displayHost: String = target.host
    internal val isolatedBrowse: Boolean get() = networkContext?.isolatedBrowse == true
    private val mutableState = MutableStateFlow(State(Phase.Opening))
    val state = mutableState.asStateFlow()
    private val foregroundRequests = MutableStateFlow(0L)
    val foregroundRequest = foregroundRequests.asStateFlow()

    private val observedVerificationCookieNames = MutableStateFlow(verificationCookieNames)

    internal fun requestForeground(cookieNames: Set<String>): Boolean {
        if (state.value.phase != Phase.Ready) return false
        observedVerificationCookieNames.value = cookieNames
        foregroundRequests.update { it + 1 }
        return true
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val lock = Mutex()
    private val returnGate = AtomicBoolean()
    private val backGate = AtomicBoolean()
    private val syncGate = AtomicBoolean()
    private val syncDirty = AtomicBoolean()

    @Volatile private var host: DesktopSourceBrowserHost? = null

    private data class CanvasAttachment(
        val canvas: BrowserCanvasPeer,
        val host: DesktopSourceBrowserHost,
        val focus: DesktopSourceBrowserHost.FocusAttachment,
    )

    @Volatile private var focusAttachment: CanvasAttachment? = null

    @Volatile private var peer: BrowserCanvasPeer? = null

    @Volatile private var opening: Job? = null
    private var monitor: Job? = null
    private val closed = CompletableDeferred<Unit>()

    @Volatile private var closeAttempt: CompletableDeferred<Unit>? = null
    private var observedNativeReturn = false
    private var observedBackRequest = 0L
    private var returnPrepared = false

    class ClosePendingException(val session: DesktopSourceBrowserSession) :
        IllegalStateException("Browser return or cleanup is pending; retain this session and retry")

    private class NetworkPolicyFailure : IllegalStateException("Browser request policy failed")

    private fun peerReady(canvas: BrowserCanvasPeer) {
        peer = canvas
        opening = scope.launch {
            lock.withLock {
                if (mutableState.value.phase == Phase.Closed || returnGate.get()) return@withLock
                try {
                    if (host != null) {
                        synchronizeCanvas(canvas)
                        return@withLock
                    }
                    when (val result = hostFactory.open(canvas)) {
                        is DesktopSourceBrowserHost.OpenResult.Opened -> host = result.host
                        is DesktopSourceBrowserHost.OpenResult.CleanupPending -> {
                            host = result.host
                            mutableState.value = State(Phase.CleanupPending, Failure.Cleanup)
                            return@withLock
                        }
                        is DesktopSourceBrowserHost.OpenResult.Unavailable -> {
                            mutableState.value = State(Phase.Failed, Failure.Open, openReason = result.reason)
                            return@withLock
                        }
                    }
                    val current = checkNotNull(host)
                    observedNativeReturn = false
                    observedBackRequest = 0
                    returnPrepared = false
                    synchronizeCanvas(canvas)
                    prepareNavigation(current)
                    check(networkContext?.isCurrent?.invoke() != false && navigationAllowed()) {
                        "Browser navigation context expired"
                    }
                    val navigationsBefore = current.state().navigations
                    current.navigate(target, isCurrent = {
                        networkContext?.isCurrent?.invoke() != false && navigationAllowed()
                    })
                    val opened = withTimeoutOrNull(20_000) {
                        while (true) {
                            val native = current.state()
                            if (native.policyFailed) throw NetworkPolicyFailure()
                            check(!native.navigationFailed) { "Native browser navigation failed" }
                            if (native.navigations > navigationsBefore || (isolatedBrowse && native.documentReady)) break
                            delay(25)
                        }
                        true
                    }
                    check(opened == true) { "Browser document did not load before the navigation deadline" }
                    mutableState.value = State(Phase.Ready)
                    browserEdt { requestCanvasFocus(canvas, DesktopSourceBrowserHost.FocusReason.PROGRAMMATIC) }
                    monitor = scope.launch {
                        if (isolatedBrowse) launch { observeVerificationCookies(current) }
                        try {
                            while (true) {
                                val native = current.state()
                                if (native.policyFailed) {
                                    lock.withLock {
                                        if (mutableState.value.phase != Phase.Closed) {
                                            mutableState.value = State(
                                                Phase.Failed,
                                                Failure.Open,
                                                openReason = SourceBrowserOpenFailure.NetworkContextUnsupported,
                                            )
                                        }
                                    }
                                    return@launch
                                }
                                if (native.returnRequested && !observedNativeReturn) {
                                    observedNativeReturn = true
                                    returnToApp()
                                }
                                if (native.backRequestedSerial != observedBackRequest) {
                                    observedBackRequest = native.backRequestedSerial
                                    backOrReturn()
                                }
                                mutableState.update { currentState ->
                                    if (!returnGate.get() && currentState.phase == Phase.Ready) {
                                        currentState.copy(
                                            focusExitSerial = native.focusExitSerial,
                                            focusExitDirection = native.focusExitDirection,
                                        )
                                    } else {
                                        currentState
                                    }
                                }
                                delay(50)
                            }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            // Return may close the real backend and then fail. Serialize with the
                            // callback's final state so a transient Returning cannot swallow failure.
                            lock.withLock {
                                if (!returnGate.get() && mutableState.value.phase == Phase.Ready) {
                                    mutableState.value = State(Phase.Failed, Failure.Open)
                                }
                            }
                        }
                    }
                } catch (pending: DesktopSourceBrowserHost.CleanupPendingException) {
                    host = pending.host
                    mutableState.value = State(Phase.CleanupPending, Failure.Cleanup)
                } catch (_: NetworkPolicyFailure) {
                    mutableState.value = State(
                        Phase.Failed,
                        Failure.Open,
                        openReason = SourceBrowserOpenFailure.NetworkContextUnsupported,
                    )
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    mutableState.value = State(Phase.Failed, Failure.Open)
                }
            }
        }
    }

    private suspend fun observeVerificationCookies(current: DesktopSourceBrowserHost) {
        val site = target.newBuilder()
            .username("").password("").encodedPath("/").query(null).fragment(null).build()
        while (state.value.phase == Phase.Ready && !returnGate.get()) {
            val names = observedVerificationCookieNames.value
            val present = if (names.isEmpty()) {
                false
            } else {
                try {
                    current.hasVerificationCookies(site, names)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    false
                }
            }
            mutableState.update {
                if (it.phase == Phase.Ready && !returnGate.get()) {
                    it.copy(verificationCookiesPresent = present && names == observedVerificationCookieNames.value)
                } else {
                    it
                }
            }
            delay(750)
        }
    }

    /** Page history has priority; only its actual absence enters the existing capture/return path. */
    fun backOrReturn() {
        synchronized(backGate) {
            if (mutableState.value.phase != Phase.Ready || returnGate.get() || backGate.get()) return
            backGate.set(true)
            mutableState.update { it.copy(historyNavigating = true) }
        }
        scope.launch {
            var atStart = false
            try {
                lock.withLock {
                    if (mutableState.value.phase != Phase.Ready || returnGate.get()) return@withLock
                    val current = host ?: return@withLock
                    val before = current.state()
                    if (before.policyFailed) throw NetworkPolicyFailure()
                    val step = current.goBackStep {
                        networkContext?.isCurrent?.invoke() != false && navigationAllowed()
                    }
                    if (step.wentBack) {
                        kotlinx.coroutines.withTimeout(20_000) {
                            while (true) {
                                val native = current.state()
                                if (native.policyFailed) throw NetworkPolicyFailure()
                                check(!native.navigationFailed) { "Native browser history navigation failed" }
                                if (native.historyChangedSerial > step.historySerial ||
                                    native.navigations > step.navigations
                                ) {
                                    break
                                }
                                delay(25)
                            }
                        }
                        mutableState.value = mutableState.value.copy(failure = null)
                    } else {
                        atStart = true
                    }
                }
                if (atStart) returnToApp()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                lock.withLock {
                    if (!returnGate.get() && mutableState.value.phase == Phase.Ready) {
                        mutableState.value = mutableState.value.copy(failure = Failure.Open)
                    }
                }
            } finally {
                synchronized(backGate) {
                    mutableState.update { it.copy(historyNavigating = false) }
                    backGate.set(false)
                }
            }
        }
    }

    /** Failed save keeps the native owner and page available; retry never claims a session was saved. */
    fun returnToApp() {
        val attempt = synchronized(returnGate) {
            if (!returnGate.compareAndSet(false, true)) return
            CompletableDeferred<Unit>().also { closeAttempt = it }
        }
        revokeFocusIntent()
        opening?.cancel()
        scope.launch {
            try {
                lock.withLock {
                    val current = host
                    if (current != null && !returnPrepared && mutableState.value.phase != Phase.CleanupPending) {
                        mutableState.value = State(Phase.Returning)
                        try {
                            onReturn(current)
                            returnPrepared = true
                        } catch (_: Exception) {
                            mutableState.value = State(Phase.Ready, Failure.Return)
                            returnGate.set(false)
                            throw ClosePendingException(this@DesktopSourceBrowserSession)
                        }
                    }
                    finishClose()
                    if (mutableState.value.phase !=
                        Phase.Closed
                    ) {
                        throw ClosePendingException(this@DesktopSourceBrowserSession)
                    }
                }
                attempt.complete(Unit)
            } catch (error: Exception) {
                attempt.completeExceptionally(error)
            }
        }
    }

    private suspend fun finishClose() {
        mutableState.value = State(Phase.Returning)
        try {
            host?.close()
            host = null
            focusAttachment = null
            monitor?.cancel()
            mutableState.value = State(Phase.Closed)
            closed.complete(Unit)
            scope.cancel()
        } catch (_: Exception) {
            mutableState.value = State(Phase.CleanupPending, Failure.Cleanup)
            returnGate.set(false)
        }
    }

    fun retry() {
        if (mutableState.value.phase == Phase.CleanupPending) {
            returnToApp()
        } else if (mutableState.value.phase == Phase.Failed) {
            scope.launch {
                lock.withLock {
                    try {
                        host?.close()
                        host = null
                    } catch (_: Exception) {
                        mutableState.value = State(Phase.CleanupPending, Failure.Cleanup)
                        return@withLock
                    }
                    mutableState.value = State(Phase.Opening)
                    peer?.let(::peerReady)
                }
            }
        }
    }

    suspend fun closeAndJoin() {
        if (closed.isCompleted) return
        returnToApp()
        checkNotNull(closeAttempt).await()
    }

    /** Discards an unclaimed browser attempt without running its return/import callback. */
    suspend fun discardAndClose(cleanup: suspend (DesktopSourceBrowserCookies) -> Unit = {}) =
        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
            opening?.cancel()
            opening?.join()
            lock.withLock {
                if (mutableState.value.phase == Phase.Closed) return@withLock
                returnGate.set(true)
                revokeFocusIntent()
                try {
                    host?.let { cleanup(it) }
                    returnPrepared = true
                    finishClose()
                    if (mutableState.value.phase !=
                        Phase.Closed
                    ) {
                        throw ClosePendingException(this@DesktopSourceBrowserSession)
                    }
                } catch (failure: Exception) {
                    if (mutableState.value.phase != Phase.CleanupPending) {
                        mutableState.value = State(Phase.Ready, Failure.Return)
                    }
                    returnGate.set(false)
                    throw failure
                }
            }
        }

    fun focusPage() {
        EventQueue.invokeLater { peer?.requestFocusInWindow() }
    }

    /** The callback runs on EDT only when this real native window still owns foreground focus. */
    suspend fun focusToolbar(direction: Int, action: () -> Unit): Boolean = browserEdt {
        val canvas = peer
        if (canvas != null && SwingUtilities.getWindowAncestor(canvas)?.isActive == true &&
            mutableState.value.phase == Phase.Ready && !returnGate.get()
        ) {
            revokeFocusIntent(canvas)
            if (direction == 2) canvas.transferFocusBackward() else canvas.transferFocus()
            action()
            true
        } else {
            false
        }
    }

    private suspend fun synchronizeCanvas(canvas: BrowserCanvasPeer) {
        val current = host ?: return
        focusAttachment = CanvasAttachment(canvas, current, current.attachTo(canvas))
    }

    private fun focusGained(canvas: BrowserCanvasPeer, event: FocusEvent) {
        val reason = when (event.cause) {
            FocusEvent.Cause.TRAVERSAL_FORWARD -> DesktopSourceBrowserHost.FocusReason.NEXT
            FocusEvent.Cause.TRAVERSAL_BACKWARD -> DesktopSourceBrowserHost.FocusReason.PREVIOUS
            else -> DesktopSourceBrowserHost.FocusReason.PROGRAMMATIC
        }
        requestCanvasFocus(canvas, reason)
    }

    /** Only the actual focused foreground Canvas may authorize native focus transfer. */
    private fun requestCanvasFocus(canvas: BrowserCanvasPeer, reason: DesktopSourceBrowserHost.FocusReason) {
        val attachment = focusAttachment ?: return
        if (canvas !== peer || attachment.canvas !== canvas || attachment.host !== host ||
            !canvas.isFocusOwner || !canvas.isShowing || SwingUtilities.getWindowAncestor(canvas)?.isActive != true ||
            returnGate.get() || mutableState.value.phase != Phase.Ready
        ) {
            return
        }
        val token = attachment.focus.grant()
        if (token == 0L) return
        scope.launch {
            lock.withLock {
                if (!returnGate.get() && mutableState.value.phase == Phase.Ready) {
                    attachment.focus.request(token, reason)
                }
            }
        }
    }

    /** Native-only invalidation bypasses queued IO/STA work and the host's blocking monitor. */
    private fun revokeFocusIntent(canvas: BrowserCanvasPeer? = peer) {
        val attachment = focusAttachment ?: return
        if (canvas === peer && attachment.canvas === canvas) attachment.focus.revoke()
    }

    private fun syncPeer() {
        // Canvas geometry events are coalesced; no native wait occurs inside an AWT callback.
        syncDirty.set(true)
        if (!syncGate.compareAndSet(false, true)) return
        scope.launch {
            try {
                do {
                    syncDirty.set(false)
                    lock.withLock {
                        if (!returnGate.get() &&
                            mutableState.value.phase == Phase.Ready
                        ) {
                            peer?.let { synchronizeCanvas(it) }
                        }
                    }
                } while (syncDirty.get())
            } catch (_: Exception) {
                if (!returnGate.get()) mutableState.value = State(Phase.Failed, Failure.Open)
            } finally {
                syncGate.set(false)
                if (syncDirty.get() && mutableState.value.phase != Phase.Closed) syncPeer()
            }
        }
    }

    private fun peerLost(canvas: BrowserCanvasPeer) {
        if (canvas !== peer) return
        revokeFocusIntent(canvas)
        if (mutableState.value.phase != Phase.Closed) {
            // An external owner violated close-before-unmount. Retain this owner until cleanup succeeds.
            mutableState.value = State(Phase.CleanupPending, Failure.Cleanup)
            returnToApp()
        }
    }

    private class BrowserCanvasPeer(private val session: DesktopSourceBrowserSession) : Canvas() {
        private var owner: Window? = null
        private val ownerFocusListener = object : WindowAdapter() {
            override fun windowDeactivated(e: WindowEvent) = session.revokeFocusIntent(this@BrowserCanvasPeer)
            override fun windowLostFocus(e: WindowEvent) = session.revokeFocusIntent(this@BrowserCanvasPeer)
        }

        init {
            isFocusable = true
            addComponentListener(object : ComponentAdapter() {
                override fun componentResized(e: ComponentEvent) = session.syncPeer()
                override fun componentShown(e: ComponentEvent) = session.syncPeer()
                override fun componentHidden(e: ComponentEvent) {
                    session.revokeFocusIntent(this@BrowserCanvasPeer)
                    session.syncPeer()
                }
            })
            addHierarchyBoundsListener(object : HierarchyBoundsAdapter() {
                override fun ancestorMoved(e: HierarchyEvent) = session.syncPeer()
                override fun ancestorResized(e: HierarchyEvent) = session.syncPeer()
            })
            addHierarchyListener {
                if (!isShowing) session.revokeFocusIntent(this)
                session.syncPeer()
            }
            addFocusListener(object : FocusAdapter() {
                override fun focusGained(e: FocusEvent) {
                    session.focusGained(this@BrowserCanvasPeer, e)
                }

                override fun focusLost(e: FocusEvent) = session.revokeFocusIntent(this@BrowserCanvasPeer)
            })
        }
        override fun addNotify() {
            super.addNotify()
            owner = SwingUtilities.getWindowAncestor(this)?.also {
                it.addWindowListener(ownerFocusListener)
                it.addWindowFocusListener(ownerFocusListener)
            }
            session.peerReady(this)
        }
        override fun removeNotify() {
            session.peerLost(this)
            owner?.removeWindowListener(ownerFocusListener)
            owner?.removeWindowFocusListener(ownerFocusListener)
            owner = null
            super.removeNotify()
        }
    }

    internal fun createPanel(): JPanel = JPanel(BorderLayout()).apply {
        add(BrowserCanvasPeer(this@DesktopSourceBrowserSession))
    }

    /** Retain the native page/peer while a Compose modal occupies its visual region. Runs on EDT. */
    internal fun obscurePanel(panel: JPanel, obscured: Boolean) {
        val canvas = panel.components.filterIsInstance<BrowserCanvasPeer>().single()
        if (obscured) revokeFocusIntent(canvas)
        panel.isOpaque = !obscured
        canvas.isVisible = !obscured
    }

    companion object {
        internal fun createForPlatform(
            hostFactory: DesktopSourceBrowserHost.Factory,
            target: HttpUrl,
            networkContext: SourceBrowserNetworkContext,
            prepareNavigation: suspend (DesktopSourceBrowserCookies) -> Unit,
            navigationAllowed: () -> Boolean,
            onReturn: suspend (DesktopSourceBrowserCookies) -> Unit,
            verificationPage: Boolean = false,
            verificationCookieNames: Set<String> = emptySet(),
        ) = DesktopSourceBrowserSession(
            hostFactory,
            target,
            onReturn,
            networkContext,
            prepareNavigation,
            navigationAllowed,
            verificationPage,
            verificationCookieNames,
        )

        internal fun createWindowsFixture(
            paths: DesktopPlatformPaths,
            target: HttpUrl,
            resourceDirectory: File? = null,
            networkContext: SourceBrowserNetworkContext? = null,
            prepareNavigation: suspend (WindowsSourceBrowserHost) -> Unit = {},
            navigationAllowed: () -> Boolean = { true },
            onReturn: suspend (WindowsSourceBrowserHost) -> Unit,
        ) = DesktopSourceBrowserSession(
            WindowsSourceBrowserPlatformHost.factory(paths, resourceDirectory, networkContext),
            target,
            { onReturn((it as WindowsSourceBrowserPlatformHost).native) },
            networkContext,
            { prepareNavigation((it as WindowsSourceBrowserPlatformHost).native) },
            navigationAllowed,
        )
    }
}

@Composable
fun SourceBrowserCanvas(
    session: DesktopSourceBrowserSession,
    modifier: Modifier = Modifier,
    obscured: Boolean = false,
) {
    // Swing interop also clips Compose layers in its bounds. Keep the same mounted peer, but
    // reserve its layout with Box while the modal temporarily owns that visual region.
    Box(modifier) {
        SwingPanel(
            factory = session::createPanel,
            modifier = if (obscured) Modifier.size(0.dp) else Modifier.matchParentSize(),
            update = { session.obscurePanel(it, obscured) },
        )
    }
}

internal suspend fun <T> browserEdt(action: () -> T): T = suspendCancellableCoroutine { continuation ->
    EventQueue.invokeLater {
        if (continuation.isActive) {
            try {
                continuation.resume(action())
            } catch (error: Throwable) {
                continuation.resumeWithException(error)
            }
        }
    }
}
