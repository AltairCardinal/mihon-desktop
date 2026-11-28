package eu.kanade.tachiyomi.data.sync

import android.content.Context
import android.os.Looper
import android.view.ViewGroup
import android.webkit.WebView
import eu.kanade.tachiyomi.extension.ExtensionManager
import eu.kanade.tachiyomi.extension.util.CreativeComicAndroidClient
import eu.kanade.tachiyomi.extension.util.CreativeComicAndroidClient.ClearAdmissionStatus
import eu.kanade.tachiyomi.network.AndroidCookieSessionStatus
import eu.kanade.tachiyomi.network.AndroidCookieSessions
import eu.kanade.tachiyomi.network.AndroidCookieWebViewReleases
import eu.kanade.tachiyomi.source.Source
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import mihon.domain.sync.security.SyncSecureStore
import okhttp3.HttpUrl
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.util.IdentityHashMap
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

/** Candidate profiles have their own journal and never become active Cookie routes. */
internal object AndroidCreativeComicCandidate {
    private const val JOURNAL_KEY = "source-session.android.ccc-candidate.v1"
    private const val NAME_PREFIX = "mihon-ccc-candidate-"
    private const val RESERVED = "reserved:"
    private const val MAX_REGISTERED = 4
    private val profileName = Regex("${NAME_PREFIX}[0-9a-f]{32}")
    private val mutex = Mutex()
    private val active = AtomicReference<Lease?>()
    private var recovered = false

    suspend fun recover(owner: AndroidCookieSessions.ColdStart) {
        mutex.withLock {
            recovered = false
            recovered = try {
                val store = Injekt.get<SyncSecureStore>()
                val raw = store.read(JOURNAL_KEY)
                if (raw == null) {
                    true
                } else {
                    val names = parse(raw) ?: return@withLock
                    val remaining = names.filterNot {
                        it.startsWith(RESERVED) || owner.deleteUnloadedIsolatedProfile(it)
                    }
                    val next = remaining.takeIf { it.isNotEmpty() }?.joinToString("\n")
                    val saved = raw == next || store.compareAndSet(JOURNAL_KEY, raw, next)
                    saved && remaining.isEmpty()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                false
            }
        }
    }

    suspend fun open(source: Source): Lease? {
        var created: Lease? = null
        return try {
            withContext(Dispatchers.IO) {
                mutex.withLock {
                    if (!recovered || active.get() != null || !allowsCandidateAccess()) return@withLock null
                    val publication = Injekt.get<ExtensionManager>().pinCreativeComicPublication(source)
                        ?: return@withLock null
                    val store = Injekt.get<SyncSecureStore>()
                    val raw = store.read(JOURNAL_KEY)
                    val names = if (raw == null) emptyList() else parse(raw) ?: return@withLock null
                    if (names.size >= MAX_REGISTERED) return@withLock null
                    val name = NAME_PREFIX + UUID.randomUUID().toString().replace("-", "")
                    if (names.any { it.removePrefix(RESERVED) == name } ||
                        !AndroidCookieSessions.isUnusedIsolatedProfileName(name) ||
                        !publication() || !allowsCandidateAccess()
                    ) {
                        return@withLock null
                    }
                    val reservation = (names + "$RESERVED$name").joinToString("\n")
                    if (!store.compareAndSet(JOURNAL_KEY, raw, reservation)) return@withLock null
                    // After this durable transition, recovery must assume native creation may have begun.
                    if (!store.compareAndSet(JOURNAL_KEY, reservation, (names + name).joinToString("\n"))) {
                        return@withLock null
                    }
                    val profile = AndroidCookieSessions.createIsolatedProfile(name) ?: return@withLock null
                    if (!publication() || !allowsCandidateAccess()) return@withLock null
                    Lease(profile, publication).also {
                        created = it
                        active.set(it)
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable + Dispatchers.Main.immediate) { created?.close() }
            throw cancelled
        } catch (_: Exception) {
            null
        }
    }

    private fun allowsCandidateAccess(): Boolean =
        CreativeComicAndroidClient.clearAdmissionStatus == ClearAdmissionStatus.Ready &&
            AndroidCookieSessions.status == AndroidCookieSessionStatus.Ready

    private fun parse(raw: String): List<String>? {
        if (raw.length > MAX_REGISTERED * (RESERVED.length + NAME_PREFIX.length + 33)) return null
        val names = raw.split('\n')
        val nativeNames = names.map { it.removePrefix(RESERVED) }
        return names.takeIf {
            it.size <= MAX_REGISTERED && nativeNames.distinct().size == it.size && nativeNames.all(profileName::matches)
        }
    }

    class Lease internal constructor(
        private val profile: AndroidCookieSessions.IsolatedProfile,
        private val publication: () -> Boolean,
    ) {
        @Volatile private var closed = false
        private val browsers = IdentityHashMap<WebView, MutableList<() -> Unit>>()

        @Volatile var frozen = false
            private set
        var frozenUserAgent: String? = null
            private set
        private var reading = false
        private var readerToRelease: WebView? = null

        fun isCurrent(): Boolean = !closed && active.get() === this && allowsCandidateAccess() && publication()

        /** Takes ownership only after a new, untouched view is successfully bound. */
        fun bindBrowser(view: WebView): Boolean {
            checkMain()
            if (frozen || !isCurrent() || !profile.bind(view)) return false
            browsers[view] = mutableListOf()
            return true
        }

        /** Exact declared request URLs only. Unknown native metadata is never interpreted as an empty group. */
        fun hasNoCookies(urls: Set<HttpUrl>): Boolean = isCurrent() && profile.hasNoCookies(urls) && isCurrent()

        fun hasOnlyNonAccountCookies(contract: AndroidCreativeComicReturnContract): Boolean =
            isCurrent() && profile.hasOnlyCookies(contract.urls, contract::accepts) && isCurrent()

        fun releaseBrowser(view: WebView, onReleased: () -> Unit = {}) {
            checkMain()
            val callbacks = browsers[view]
            if (callbacks == null) {
                onReleased()
                return
            }
            callbacks += onReleased
            val released = AndroidCookieWebViewReleases.release(view) { browserReleased(view) }
            if (released) browserReleased(view)
        }

        fun observeBrowserRelease(view: WebView, onReleased: () -> Unit) {
            checkMain()
            browsers[view]?.add(onReleased)
        }

        /** Stop all untrusted documents before the offline reader and account proof are admitted. */
        fun freeze(): Boolean {
            checkMain()
            if (!isCurrent()) return false
            if (!frozen) {
                val agents = browsers.keys.map { it.settings.userAgentString }.distinct()
                if (agents.size != 1 || agents.single().isNullOrBlank()) return false
                frozenUserAgent = agents.single()
            }
            frozen = true
            browsers.keys.toList().forEach { view ->
                runCatching { view.stopLoading() }
                runCatching { view.settings.javaScriptEnabled = false }
                runCatching { view.settings.blockNetworkLoads = true }
                (view.parent as? ViewGroup)?.removeView(view)
                releaseBrowser(view)
            }
            return browsers.isEmpty() && isCurrent()
        }

        suspend fun captureAccessToken(context: Context): AndroidCreativeComicSiteStorage.ReadResult =
            withContext(Dispatchers.Main.immediate) {
                if (!isCurrent() || reading || readerToRelease != null) {
                    return@withContext AndroidCreativeComicSiteStorage.ReadResult.Unavailable
                }
                reading = true
                try {
                    AndroidCreativeComicSiteStorage.readAccessToken(
                        context,
                        object : AndroidCreativeComicSiteStorage.ReadProfile {
                            override fun bind(view: WebView): Boolean = isCurrent() && profile.bind(view)
                            override fun verify(view: WebView): Boolean = isCurrent() && profile.matches(view)
                        },
                        release = ::releaseReader,
                        isCurrent = ::isCurrent,
                    )
                } finally {
                    reading = false
                    releaseIfClosed()
                }
            }

        /** A profile loaded in this process remains journaled until the next startup. */
        fun close(): Boolean {
            checkMain()
            if (!closed) {
                closed = true
                browsers.keys.toList().forEach { releaseBrowser(it) }
            }
            releaseIfClosed()
            return active.get() !== this
        }

        private fun releaseReader(view: WebView): Boolean {
            readerToRelease = view
            val released = AndroidCookieWebViewReleases.release(view) { readerReleased(view) }
            if (released) readerReleased(view)
            return released
        }

        private fun readerReleased(view: WebView) {
            if (readerToRelease === view) readerToRelease = null
            releaseIfClosed()
        }

        private fun browserReleased(view: WebView) {
            browsers.remove(view)?.forEach { it() }
            releaseIfClosed()
        }

        private fun releaseIfClosed() {
            if (closed && browsers.isEmpty() && !reading && readerToRelease == null) {
                active.compareAndSet(this, null)
            }
        }

        private fun checkMain() {
            check(Looper.myLooper() == Looper.getMainLooper()) { "Candidate WebViews require Main" }
        }
    }
}
