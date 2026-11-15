package mihon.desktop.network

import eu.kanade.tachiyomi.network.DesktopCookieJar
import eu.kanade.tachiyomi.source.Source
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import mihon.desktop.platform.DesktopUrlOpener
import okhttp3.Cookie
import tachiyomi.domain.source.service.AuthenticatedCookie
import tachiyomi.domain.source.service.AuthenticatedSession
import tachiyomi.domain.source.service.AuthenticatedSessionCommitter
import tachiyomi.domain.source.service.BrowserFailureReason
import tachiyomi.domain.source.service.BrowserLoginAdapter
import tachiyomi.domain.source.service.BrowserLoginResult
import tachiyomi.domain.source.service.BrowserLoginSession
import tachiyomi.domain.source.service.BrowserOpenResult
import tachiyomi.domain.source.service.BrowserPreparedCommit
import tachiyomi.domain.source.service.SourceLoginRequest
import tachiyomi.domain.source.service.SourceLoginSession
import java.net.URI
import java.util.IdentityHashMap

fun interface DesktopBrowserOpener {
    fun open(uri: URI, completion: DesktopBrowserLoginTicket): Boolean
}

interface DesktopBrowserLoginTicket {
    val isActive: Boolean get() = true
    fun observeTerminal(listener: () -> Unit): AutoCloseable = AutoCloseable {}
    fun complete(session: AuthenticatedSession): Boolean
    fun prepare(commit: BrowserPreparedCommit): Boolean = false
    fun cancel(): Boolean
}

fun interface DesktopNativeBrowserLoginOpener {
    suspend fun open(
        context: DesktopSourceLoginContext,
        request: SourceLoginRequest,
        ticket: DesktopBrowserLoginTicket,
    ): Boolean
}

class DesktopSourceLoginContext(val sourceId: Long, val source: Source) {
    override fun toString(): String = "DesktopSourceLoginContext(sourceId=$sourceId)"
}

class DesktopBrowserLoginCompletion {
    internal fun register(onTerminal: (DesktopBrowserLoginTicket) -> Unit = {}): RegisteredBrowserLogin {
        val result = CompletableDeferred<BrowserLoginResult>()
        val ticket = ControlledBrowserLoginTicket(result, onTerminal)
        return RegisteredBrowserLogin(ticket, ControlledBrowserLoginSession(result, ticket))
    }

    private class ControlledBrowserLoginSession(
        private val result: CompletableDeferred<BrowserLoginResult>,
        private val ticket: DesktopBrowserLoginTicket,
    ) : BrowserLoginSession {
        override suspend fun awaitResult(): BrowserLoginResult = result.await()

        override fun cancel() {
            ticket.cancel()
        }
    }

    private class ControlledBrowserLoginTicket(
        private val result: CompletableDeferred<BrowserLoginResult>,
        private val onTerminal: (DesktopBrowserLoginTicket) -> Unit,
    ) : DesktopBrowserLoginTicket {
        private val lock = Any()
        private var terminal = false
        private var prepared: BrowserPreparedCommit? = null
        private var terminalObserver: (() -> Unit)? = null

        override val isActive: Boolean get() = synchronized(lock) { !terminal }

        override fun observeTerminal(listener: () -> Unit): AutoCloseable {
            val immediate = synchronized(lock) {
                if (terminal) {
                    true
                } else {
                    false.also {
                        check(terminalObserver == null) { "A native ticket owner is already registered" }
                        terminalObserver = listener
                    }
                }
            }
            if (immediate) listener()
            return AutoCloseable {
                synchronized(lock) { if (terminalObserver === listener) terminalObserver = null }
            }
        }

        override fun complete(session: AuthenticatedSession): Boolean = finish(BrowserLoginResult.Completed(session))

        override fun prepare(commit: BrowserPreparedCommit): Boolean = synchronized(lock) {
            if (terminal || prepared != null) return@synchronized false
            val owned = object : BrowserPreparedCommit {
                override suspend fun apply(callerIsActive: () -> Boolean) = try {
                    commit.apply(callerIsActive)
                } finally {
                    markTerminal()
                }

                override fun cancel(): Boolean = commit.cancel().also { if (it) markTerminal() }
            }
            prepared = owned
            result.complete(BrowserLoginResult.PreparedCommit(owned))
        }

        override fun cancel(): Boolean {
            val current = synchronized(lock) {
                if (terminal) return false
                if (prepared == null) {
                    terminal = true
                    result.complete(BrowserLoginResult.Cancelled)
                    null
                } else {
                    prepared
                }
            }
            if (current == null) {
                notifyTerminal()
                return true
            }
            return current.cancel()
        }

        private fun finish(value: BrowserLoginResult): Boolean {
            val won = synchronized(lock) {
                if (terminal || prepared != null) {
                    false
                } else {
                    true.also {
                        terminal = true
                        result.complete(value)
                    }
                }
            }
            if (won) notifyTerminal()
            return won
        }

        private fun markTerminal() {
            val won = synchronized(lock) {
                if (terminal) false else true.also { terminal = true }
            }
            if (won) notifyTerminal()
        }

        private fun notifyTerminal() {
            val observer = synchronized(lock) { terminalObserver.also { terminalObserver = null } }
            try {
                onTerminal(this)
            } finally {
                observer?.invoke()
            }
        }

        override fun toString(): String = "DesktopBrowserLoginTicket(<opaque>)"
    }
}

internal data class RegisteredBrowserLogin(
    val ticket: DesktopBrowserLoginTicket,
    val session: BrowserLoginSession,
)

class DesktopBrowserLoginAdapter(
    private val browserOpener: DesktopBrowserOpener = SystemDesktopBrowserOpener,
    private val completion: DesktopBrowserLoginCompletion,
    private val onTicketRegistered: (DesktopBrowserLoginTicket) -> Boolean = { true },
    private val onTicketTerminal: (DesktopBrowserLoginTicket) -> Unit = {},
    private val sourceContext: DesktopSourceLoginContext? = null,
    private val nativeBrowserOpener: DesktopNativeBrowserLoginOpener? = null,
) : BrowserLoginAdapter {
    override suspend fun open(request: SourceLoginRequest): BrowserOpenResult {
        val registered = completion.register(onTicketTerminal)
        if (!onTicketRegistered(registered.ticket)) {
            registered.ticket.cancel()
            return BrowserOpenResult.Unavailable
        }
        val opened = if (sourceContext == null) {
            runCatching { browserOpener.open(request.url.toUri(), registered.ticket) }.getOrDefault(false)
        } else {
            try {
                nativeBrowserOpener?.open(sourceContext, request, registered.ticket) ?: false
            } catch (rejected: SourceBrowserOpenException) {
                registered.ticket.cancel()
                return BrowserOpenResult.Rejected(
                    when (rejected.reason) {
                        SourceBrowserOpenFailure.NetworkContextUnsupported ->
                            BrowserFailureReason.NetworkContextUnsupported
                        SourceBrowserOpenFailure.RuntimeMissing -> BrowserFailureReason.RuntimeMissing
                        SourceBrowserOpenFailure.Unavailable -> BrowserFailureReason.Unavailable
                        SourceBrowserOpenFailure.Busy -> BrowserFailureReason.Busy
                        SourceBrowserOpenFailure.InvalidSource -> BrowserFailureReason.InvalidSource
                    },
                )
            } catch (cancelled: CancellationException) {
                registered.ticket.cancel()
                throw cancelled
            } catch (_: Exception) {
                false
            }
        }
        if (!opened) {
            registered.ticket.cancel()
            return BrowserOpenResult.Unavailable
        }
        return BrowserOpenResult.Opened(registered.session)
    }
}

class DesktopSourceLoginSessionFactory(
    val committer: AuthenticatedSessionCommitter,
    private val browserOpener: DesktopBrowserOpener = SystemDesktopBrowserOpener,
    private val completion: DesktopBrowserLoginCompletion = DesktopBrowserLoginCompletion(),
    private val nativeBrowserOpener: DesktopNativeBrowserLoginOpener? = null,
) {
    fun create(
        onTicketRegistered: (DesktopBrowserLoginTicket) -> Boolean,
        onTicketTerminal: (DesktopBrowserLoginTicket) -> Unit,
        sourceContext: DesktopSourceLoginContext? = null,
    ): SourceLoginSession = SourceLoginSession(
        DesktopBrowserLoginAdapter(
            browserOpener,
            completion,
            onTicketRegistered,
            onTicketTerminal,
            sourceContext = sourceContext.takeIf { browserOpener === SystemDesktopBrowserOpener },
            nativeBrowserOpener = nativeBrowserOpener,
        ),
        committer,
        allowPreparedCommits =
        sourceContext != null && browserOpener === SystemDesktopBrowserOpener && nativeBrowserOpener != null,
    )
}

class DesktopChallengeBrowserLoginBridge(
    private val completion: DesktopBrowserLoginCompletion = DesktopBrowserLoginCompletion(),
    browserOpener: DesktopBrowserOpener? = null,
) {
    private val browserOpener = browserOpener ?: SystemDesktopBrowserOpener
    private val pending = IdentityHashMap<CloudflareChallenge, DesktopBrowserLoginTicket>()

    fun adapterFor(challenge: CloudflareChallenge): BrowserLoginAdapter = DesktopBrowserLoginAdapter(
        browserOpener = browserOpener,
        completion = completion,
        onTicketRegistered = { ticket ->
            synchronized(pending) {
                if (pending.containsKey(challenge)) false else true.also { pending[challenge] = ticket }
            }
        },
        onTicketTerminal = { ticket ->
            synchronized(pending) {
                if (pending[challenge] === ticket) pending.remove(challenge)
            }
        },
    )

    fun complete(challenge: CloudflareChallenge, session: AuthenticatedSession): Boolean =
        synchronized(pending) { pending[challenge] }?.complete(session) ?: false

    fun cancel(challenge: CloudflareChallenge): Boolean =
        synchronized(pending) { pending[challenge] }?.cancel() ?: false

    override fun toString(): String =
        "DesktopChallengeBrowserLoginBridge(pending=${synchronized(pending) { pending.size }})"
}

class DesktopAuthenticatedSessionCommitter(
    private val cookieJar: DesktopCookieJar,
) : AuthenticatedSessionCommitter {
    override suspend fun commit(request: SourceLoginRequest, session: AuthenticatedSession) {
        cookieJar.commitAuthenticatedSession(request.url, session.cookies.map(AuthenticatedCookie::toOkHttpCookie))
    }
}

private object SystemDesktopBrowserOpener : DesktopBrowserOpener {
    override fun open(uri: URI, completion: DesktopBrowserLoginTicket): Boolean =
        DesktopUrlOpener.open(uri.toString()).isSuccess
}

private fun AuthenticatedCookie.toOkHttpCookie(): Cookie = Cookie.Builder()
    .name(name)
    .value(value)
    .apply {
        if (hostOnly) hostOnlyDomain(domain.trimStart('.')) else domain(domain.trimStart('.'))
    }
    .path(path)
    .apply { expiresAt?.let(::expiresAt) }
    .apply { if (secure) secure() }
    .apply { if (httpOnly) httpOnly() }
    .build()
