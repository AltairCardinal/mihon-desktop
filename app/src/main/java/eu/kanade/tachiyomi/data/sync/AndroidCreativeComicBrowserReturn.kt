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
import eu.kanade.tachiyomi.source.online.HttpSource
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
import mihon.data.sync.session.CreativeComicAccessContract
import mihon.data.sync.session.CreativeComicAccountProof
import mihon.domain.sync.security.SyncSecureStore
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import tachiyomi.domain.source.service.SourceManager
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.util.concurrent.atomic.AtomicReference

/** A token-only contract must identify every retained Cookie as unrelated to account authentication. */
internal class AndroidCreativeComicReturnContract(
    val urls: Set<HttpUrl>,
    val nonAccountCookies: Set<CookieKey>,
    private val acceptsCookie: (SessionCookie) -> Boolean = { it.key in nonAccountCookies },
) {
    fun accepts(cookie: SessionCookie): Boolean = cookie.key in nonAccountCookies && acceptsCookie(cookie)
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

/** Only the pinned real-site build may discard the six independently observed statistics Cookies. */
internal fun interface AndroidCreativeComicReturnContracts {
    fun find(source: Source): AndroidCreativeComicReturnContract?

    companion object {
        fun production(): AndroidCreativeComicReturnContracts {
            val contract = AndroidCreativeComicReturnContract(
                setOf(
                    "https://www.creative-comic.tw/".toHttpUrl(),
                    "https://www.creative-comic.tw/zh/".toHttpUrl(),
                    "https://api.creative-comic.tw/".toHttpUrl(),
                    "https://api.creative-comic.tw/book".toHttpUrl(),
                    "https://api.creative-comic.tw/book/chapter".toHttpUrl(),
                ),
                setOf(
                    CookieKey("_ga", "creative-comic.tw", "/"),
                    CookieKey("_ga_MM3XQ691MT", "creative-comic.tw", "/"),
                    CookieKey("_fbp", "creative-comic.tw", "/"),
                    CookieKey("_gcl_au", "creative-comic.tw", "/"),
                    CookieKey("__lt__cid", CreativeComicAccessContract.HOST, "/"),
                    CookieKey("__lt__sid", CreativeComicAccessContract.HOST, "/"),
                ),
                CreativeComicAccessContract::isStatisticsCookie,
            )
            return AndroidCreativeComicReturnContracts { source ->
                val manager = Injekt.get<ExtensionManager>()
                val trust = manager.sourceSessionTrust(source)
                contract.takeIf {
                    manager.pinCreativeComicPublication(source) != null && trust.trusted &&
                        trust.versionCode == CreativeComicAccessContract.VERSION_CODE &&
                        trust.identity.sourceId == CreativeComicAccessContract.SOURCE_ID &&
                        trust.identity.ownerPackage == CreativeComicAccessContract.PACKAGE &&
                        trust.identity.signerSha256 == CreativeComicAccessContract.SIGNER
                }
            }
        }
    }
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
        val changes = AndroidCreativeComicAccessAuthority.localChanges
        val authorization = changes.captureScopeAuthorization()
        val gate = CreativeComicAndroidClient.requestGate
        var closedGate = false
        var ownsSession = false
        try {
            if (!current() || !withContext(Dispatchers.Main.immediate) { lease.freeze() } ||
                !unchangedCookies() || !lease.hasOnlyNonAccountCookies(contract)
            ) {
                return false
            }
            val captured = lease.captureAccessToken(context) as? AndroidCreativeComicSiteStorage.ReadResult.Value
                ?: return false
            val proof = CreativeComicAccountProof().verify(
                (source as? HttpSource)?.client ?: return false,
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
                            lease.hasOnlyNonAccountCookies(contract) &&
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
                    onReplaced = { previous, current ->
                        changes.recordScopesAfterCatalogReplacement(
                            setOf(mihon.data.sync.session.CreativeComicAccessContract.SCOPE_KEY),
                            authorization,
                            previous,
                            current,
                        )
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
            return exported.snapshot.cookies.takeIf { cookies -> cookies.all(contract::accepts) }
        }
    }
}
