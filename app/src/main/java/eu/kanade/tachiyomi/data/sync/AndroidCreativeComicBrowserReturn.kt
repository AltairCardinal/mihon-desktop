package eu.kanade.tachiyomi.data.sync

import android.content.Context
import android.webkit.WebView
import eu.kanade.tachiyomi.extension.ExtensionManager
import eu.kanade.tachiyomi.extension.util.CreativeComicAndroidClient
import eu.kanade.tachiyomi.network.AndroidCookieExportResult
import eu.kanade.tachiyomi.network.CookieKey
import eu.kanade.tachiyomi.network.CookieScope
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.network.SessionCookie
import eu.kanade.tachiyomi.source.Source
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import mihon.data.sync.session.CreativeComicAccountProof
import mihon.domain.sync.security.SyncSecureStore
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import tachiyomi.domain.source.service.SourceManager
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.util.concurrent.atomic.AtomicReference

/** A token-only contract must identify every retained Cookie as unrelated to account authentication. */
internal class AndroidCreativeComicReturnContract(
    val urls: Set<HttpUrl>,
    val nonAccountCookies: Set<CookieKey>,
) {
    init {
        require(urls.isNotEmpty() && urls.size <= 16)
        require(
            urls.all {
                it.isHttps && it.port == 443 && it.host in HOSTS && it.query == null && it.fragment == null &&
                    it.username.isEmpty() && it.password.isEmpty()
            },
        )
        require(nonAccountCookies.size <= 16)
    }

    companion object {
        val HOSTS = setOf("www.creative-comic.tw", "api.creative-comic.tw")
    }
}

/** Real-site companion Cookies remain unknown. Local fixtures can supply their independently verified contract. */
internal fun interface AndroidCreativeComicReturnContracts {
    fun find(source: Source): AndroidCreativeComicReturnContract?
}

internal object AndroidCreativeComicSessionOperations {
    val mutex = Mutex()
}

internal class AndroidCreativeComicBrowserReturn private constructor(
    private val context: Context,
    private val source: Source,
    val lease: AndroidCreativeComicCandidate.Lease,
    private val contract: AndroidCreativeComicReturnContract,
    private val originalCookies: List<SessionCookie>,
    private val before: String?,
    private val store: SyncSecureStore,
    private val network: NetworkHelper,
    private val extensions: ExtensionManager,
) {
    private enum class State { Open, Applying, Applied, Cancelled }
    private val state = AtomicReference(State.Open)
    private val operation = Mutex()

    fun bind(view: WebView): Boolean = state.get() == State.Open && lease.bindBrowser(view)

    fun cancel() {
        state.compareAndSet(State.Open, State.Cancelled)
        lease.close()
    }

    suspend fun complete(): Boolean {
        if (!operation.tryLock()) return false
        val caller = currentCoroutineContext()
        val gate = CreativeComicAndroidClient.requestGate
        var closedGate = false
        var ownsSession = false
        try {
            if (!current() || !withContext(Dispatchers.Main.immediate) { lease.freeze() } ||
                !unchangedCookies() || !lease.hasNoCookies(contract.urls)
            ) {
                return false
            }
            val captured = lease.captureAccessToken(context) as? AndroidCreativeComicSiteStorage.ReadResult.Value
                ?: return false
            val proof = CreativeComicAccountProof().verify(
                network.nonCloudflareClient,
                captured.value,
                lease.frozenUserAgent,
            )
                as? CreativeComicAccountProof.Result.Verified ?: return false
            caller.ensureActive()
            if (!current() || !captured.isCurrent()) return false
            ownsSession = AndroidCreativeComicSessionOperations.mutex.tryLock()
            if (!ownsSession || !current()) return false
            closedGate = true
            if (!gate.closeAndAwait()) return false
            // The owner remains cancellable until the final durable write is claimed by ExtensionManager.
            val verified = lease.captureAccessToken(context) as? AndroidCreativeComicSiteStorage.ReadResult.Value
                ?: return false
            if (verified.value != captured.value || !verified.isCurrent()) return false
            val after = AndroidCreativeComicReturnStorage.encode(captured.value, proof.accountId, proof.expiresAtMillis)
            return withContext(NonCancellable + Dispatchers.IO) {
                extensions.replaceCreativeComicAfterReturn(
                    source,
                    captured.value,
                    canCommit = {
                        caller.isActive && current() && proof.expiresAtMillis > System.currentTimeMillis() &&
                            captured.isCurrent() && verified.isCurrent() && unchangedCookies() &&
                            lease.hasNoCookies(contract.urls) &&
                            state.compareAndSet(State.Open, State.Applying)
                    },
                    persist = {
                        try {
                            store.compareAndSet(AndroidCreativeComicReturnStorage.KEY, before, after)
                        } catch (error: Exception) {
                            when (store.read(AndroidCreativeComicReturnStorage.KEY)) {
                                after -> true
                                before -> false
                                else -> throw error
                            }
                        }
                    },
                ).let { applied ->
                    state.compareAndSet(State.Applying, if (applied) State.Applied else State.Open)
                    applied && withTimeoutOrNull(5_000) {
                        Injekt.get<SourceManager>().querySources.first { entries ->
                            entries.any { it !== source && extensions.pinCreativeComicPublication(it) != null }
                        }
                    } != null
                }
            }
        } catch (cancelled: CancellationException) {
            cancel()
            throw cancelled
        } catch (_: Exception) {
            return false
        } finally {
            if (closedGate) {
                when (state.get()) {
                    State.Applying -> Unit
                    State.Applied -> gate.reopen()
                    else -> gate.resumeUnchanged()
                }
            }
            if (ownsSession) AndroidCreativeComicSessionOperations.mutex.unlock()
            operation.unlock()
        }
    }

    private fun current(): Boolean = state.get() == State.Open && lease.isCurrent()

    val requiresRestart: Boolean get() = state.get() == State.Applying || state.get() == State.Applied

    private fun unchangedCookies(): Boolean = snapshot(network, contract)?.toSet() == originalCookies.toSet()

    companion object {
        data class Entry(
            val relevant: Boolean,
            val session: AndroidCreativeComicBrowserReturn? = null,
            val preparationFailed: Boolean = false,
        )

        suspend fun open(context: Context, sourceId: Long?, url: String): Entry {
            val source = sourceId?.let { Injekt.get<SourceManager>().get(it) } ?: return Entry(false)
            val extensions = Injekt.get<ExtensionManager>()
            val target = url.toHttpUrlOrNull()
            if (!CreativeComicAndroidClient.isSiteUrl(target) || target == null ||
                target.username.isNotEmpty() || target.password.isNotEmpty() ||
                extensions.pinCreativeComicPublication(source) == null
            ) {
                return Entry(false)
            }
            return try {
                val contract = Injekt.get<AndroidCreativeComicReturnContracts>().find(source) ?: return Entry(true)
                val network = Injekt.get<NetworkHelper>()
                val base = snapshot(network, contract) ?: return Entry(relevant = true, preparationFailed = true)
                val store = Injekt.get<SyncSecureStore>()
                val before = withContext(Dispatchers.IO) { store.read(AndroidCreativeComicReturnStorage.KEY) }
                val lease = AndroidCreativeComicCandidate.open(source)
                    ?: return Entry(relevant = true, preparationFailed = true)
                Entry(
                    true,
                    AndroidCreativeComicBrowserReturn(
                        context.applicationContext, source, lease, contract, base, before, store, network, extensions,
                    ),
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                Entry(relevant = true, preparationFailed = true)
            }
        }

        private fun snapshot(
            network: NetworkHelper,
            contract: AndroidCreativeComicReturnContract,
        ): List<SessionCookie>? {
            val scope = CookieScope("ccc-browser-return", contract.urls.mapTo(linkedSetOf()) { it.host })
            val exported = network.cookieJar.exportSession(scope, contract.urls) as? AndroidCookieExportResult.Exported
                ?: return null
            return exported.snapshot.cookies.takeIf { cookies -> cookies.all { it.key in contract.nonAccountCookies } }
        }
    }
}
