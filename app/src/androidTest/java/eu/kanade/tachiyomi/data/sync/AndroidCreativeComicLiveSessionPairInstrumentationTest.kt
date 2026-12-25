package eu.kanade.tachiyomi.data.sync

import android.content.Context
import android.os.Process
import android.webkit.CookieManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import eu.kanade.domain.extension.interactor.TrustExtension
import eu.kanade.tachiyomi.extension.ExtensionManager
import eu.kanade.tachiyomi.extension.util.CreativeComicAndroidClient
import eu.kanade.tachiyomi.extension.util.ExtensionLoader
import eu.kanade.tachiyomi.network.AndroidCookieSessionStatus
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import mihon.data.sync.runtime.SyncPanelAction
import mihon.data.sync.runtime.SyncPanelController
import mihon.data.sync.runtime.SyncRuntime
import mihon.data.sync.runtime.SyncSetupStep
import mihon.data.sync.session.AuthScopeDeliveryState
import mihon.data.sync.session.AuthSourceSessionExchangePort
import mihon.data.sync.session.CreativeComicAccessContract
import mihon.data.sync.session.CreativeComicAccountProof
import mihon.data.sync.session.CreativeComicVerifiedAccess
import mihon.domain.sync.auth.GitHubAccessToken
import mihon.domain.sync.auth.GitHubAuthEndpoints
import mihon.domain.sync.runtime.SyncRunStatus
import mihon.domain.sync.runtime.SyncTrigger
import mihon.domain.sync.security.SyncSecureStore
import okhttp3.CookieJar
import okhttp3.OkHttpClient
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import tachiyomi.domain.source.service.SourceManager
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.net.InetSocketAddress
import java.net.Proxy
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.coroutines.resume

@RunWith(AndroidJUnit4::class)
class AndroidCreativeComicLiveSessionPairInstrumentationTest {
    @Test
    fun receiveWindowsAccessWithBlankAndroidStorage() = runBlocking<Unit> {
        withProfile("receive", install = true) { profile, proofs ->
            check(!AndroidCreativeComicReturnStorage.read().first)
            val original = profile.source()
            profile.saveNeighbor()
            join(profile.runtime)
            syncUntil(profile.runtime) { AndroidCreativeComicReturnStorage.read().second != null }
            profile.replacement(original)
            profile.verifyOriginalImage(proofs.firstToken, proofs)
            profile.checkNeighbor()
            check(
                profile.context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                    .putInt("originalPid", Process.myPid()).commit(),
            )
        }
    }

    @Test
    fun reopenReceivedAccessBeforePublisherRefresh() = runBlocking<Unit> {
        withProfile("reopen", install = false) { profile, proofs ->
            val originalPid = profile.context.getSharedPreferences(
                PREFS,
                Context.MODE_PRIVATE,
            ).getInt("originalPid", -1)
            check(originalPid > 0 && originalPid != Process.myPid())
            profile.verifyOriginalImage(proofs.firstToken, proofs)
            profile.checkNeighbor()
        }
    }

    @Test
    fun publishFreshWebsiteAccessFromAndroid() = runBlocking<Unit> {
        withProfile("publish", install = false) { profile, proofs ->
            val previous = checkNotNull(AndroidCreativeComicReturnStorage.read().second)
            check(proofs.matches(proofs.firstToken, "token", previous))
            val input = readPrivateAccess(profile.context)
            val verified = profile.verify(input.access, proofs)
            check(verified.accountId == input.account && input.access != previous)
            val manager = Injekt.get<ExtensionManager>()
            val store = Injekt.get<SyncSecureStore>()
            val original = profile.source()
            val pinned = checkNotNull(manager.pinCreativeComicPublication(original))
            // The private fixture supplies the real browser result at the same encrypted return boundary.
            AndroidCreativeComicSessionOperations.mutex.withLock {
                val gate = CreativeComicAndroidClient.requestGate
                check(gate.closeAndAwait())
                val before = checkNotNull(store.read(AndroidCreativeComicReturnStorage.KEY))
                val record = AndroidCreativeComicReturnStorage.encodeManaged(
                    CreativeComicVerifiedAccess(input.access, verified.accountId, verified.expiresAtMillis),
                )
                check(
                    manager.replaceCreativeComicAfterReturn(
                        original,
                        input.access,
                        canCommit = { pinned() && verified.expiresAtMillis > System.currentTimeMillis() },
                        persist = { store.compareAndSet(AndroidCreativeComicReturnStorage.KEY, before, record) },
                    ),
                )
                check(gate.reopen())
            }
            profile.replacement(original)
            val newProof = proofs.sign("token", input.access)
            profile.verifyOriginalImage(newProof, proofs)
            profile.runtime.resumeIfNeeded()
            syncUntil(profile.runtime) {
                profile.port.scopeStates.value[CreativeComicAccessContract.SOURCE_ID]?.deliveryState ==
                    AuthScopeDeliveryState.READY
            }
            File(profile.context.filesDir, "ccc-android-token-proof.bin").writeBytes(newProof)
        }
    }

    @Test
    fun applyWindowsRevocationAndPreserveUnrelatedData() = runBlocking<Unit> {
        withProfile("revoke", install = false) { profile, _ ->
            val original = profile.source()
            check(AndroidCreativeComicReturnStorage.read().second != null)
            profile.runtime.resumeIfNeeded()
            syncUntil(profile.runtime) { AndroidCreativeComicReturnStorage.read() == (true to null) }
            val replacement = profile.replacement(original)
            check(replacement.javaClass.getDeclaredField("g").getBoolean(replacement))
            check(replacement.javaClass.getDeclaredField("f").get(replacement) == null)
            profile.checkNeighbor()
        }
    }

    private suspend fun withProfile(
        phase: String,
        install: Boolean,
        action: suspend (Profile, Proofs) -> Unit,
    ) {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("cccPair") == "1")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val api = "http://127.0.0.1:${checkNotNull(args.getString("cccGitPort")).toInt()}"
        check(context.packageName == "app.mihon.desktop.fork.dev")
        stopStockSyncForLiveSourcePair(context)
        val network = Injekt.get<NetworkHelper>()
        withTimeout(15_000) {
            while (network.sessions.status != AndroidCookieSessionStatus.Ready ||
                CreativeComicAndroidClient.clearAdmissionStatus != CreativeComicAndroidClient.ClearAdmissionStatus.Ready
            ) {
                delay(25)
            }
        }
        val gitClient = network.client
        val restoreRoutes = routeSource(network)
        val proofs = Proofs(readPrivateProofs(context))
        try {
            val manager = Injekt.get<ExtensionManager>()
            val sources = Injekt.get<SourceManager>()
            withTimeout(15_000) {
                manager.isInitialized.first { it }
                sources.isInitialized.first { it }
            }
            if (install) {
                val apk = File(checkNotNull(context.externalCacheDir), APK_NAME)
                check(apk.length() == 65_455L && sha256(apk.readBytes()) == APK_SHA256)
                check(
                    ExtensionLoader.getExtensionPackageInfoFromPkgName(context, CreativeComicAccessContract.PACKAGE) ==
                        null,
                )
                Injekt.get<TrustExtension>().trust(
                    CreativeComicAccessContract.PACKAGE,
                    CreativeComicAccessContract.VERSION_CODE,
                    CreativeComicAccessContract.SIGNER,
                )
                check(ExtensionLoader.installPrivateExtensionFile(context, apk))
            }
            val port = Injekt.get<AuthSourceSessionExchangePort>()
            val runtime = SyncRuntime(
                handler = Injekt.get(),
                bootstrap = Injekt.get(),
                creatorIndexWriter = Injekt.get(),
                creatorRepository = Injekt.get(),
                sourceAvailable = { sources.get(it) != null },
                secureStore = Injekt.get(),
                preferenceStore = Injekt.get(),
                productionClient = gitClient,
                endpoints = GitHubAuthEndpoints("$api/device", "$api/token", api),
                sourceSessionExchange = port,
            )
            runtime.preferences.startup.set(false)
            val restoreRuntime = bindLiveSourcePairRuntime(context, runtime)
            try {
                action(Profile(context, runtime, port, network, sources, manager), proofs)
                println("CCC_PAIR_ANDROID phase=$phase passed=true")
            } finally {
                runtime.stopPanel()
                restoreRuntime()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            error(
                "CCC pair failed during $phase (${failure.javaClass.simpleName}) at ${failure.stackTrace.firstOrNull()}",
            )
        } finally {
            proofs.close()
            restoreRoutes()
            File(context.filesDir, PRIVATE_ACCESS).delete()
        }
    }

    private class Profile(
        val context: Context,
        val runtime: SyncRuntime,
        val port: AuthSourceSessionExchangePort,
        val network: NetworkHelper,
        val sources: SourceManager,
        val manager: ExtensionManager,
    ) {
        suspend fun source(): HttpSource = withTimeout(15_000) {
            sources.querySources.first { list -> list.any { it.id == CreativeComicAccessContract.SOURCE_ID } }
                .single { it.id == CreativeComicAccessContract.SOURCE_ID }.let { it as HttpSource }
                .also { check(manager.pinCreativeComicPublication(it) != null) }
        }

        suspend fun replacement(original: HttpSource): HttpSource = withTimeout(15_000) {
            sources.querySources.first { list ->
                list.any { it.id == CreativeComicAccessContract.SOURCE_ID && it !== original }
            }
            source().also { check(it !== original) }
        }

        suspend fun verify(token: String, proofs: Proofs): CreativeComicAccountProof.Result.Verified {
            val account =
                CreativeComicAccountProof().verify(
                    network.clientForSource(CreativeComicAccessContract.SOURCE_ID),
                    token,
                )
                    as? CreativeComicAccountProof.Result.Verified ?: error("CCC member proof was rejected")
            check(proofs.matches(proofs.account, "account", account.accountId))
            return account
        }

        suspend fun verifyOriginalImage(expectedToken: ByteArray, proofs: Proofs) = withContext(Dispatchers.IO) {
            val token = checkNotNull(AndroidCreativeComicReturnStorage.read().second)
            check(proofs.matches(expectedToken, "token", token))
            verify(token, proofs)
            val source = source()
            check(source.javaClass.getDeclaredField("g").getBoolean(source))
            check(source.javaClass.getDeclaredField("f").get(source) == token)
            val manga = SManga.create().apply { url = "137" }
            val chapter = source.getMangaUpdate(manga, emptyList(), fetchDetails = true, fetchChapters = true)
                .chapters.single { it.url == "591" }
            val page = source.getPageList(chapter).first()
            if (page.imageUrl.isNullOrBlank()) page.imageUrl = source.getImageUrl(page)
            source.getImage(page).use { response ->
                check(response.isSuccessful && response.body.contentType()?.type == "image")
                check(response.body.source().readByteArray(16).isNotEmpty())
            }
        }

        suspend fun saveNeighbor() = withContext(Dispatchers.Main.immediate) {
            val manager = CookieManager.getInstance()
            val saved = suspendCancellableCoroutine { continuation ->
                manager.setCookie(NEIGHBOR_URL, "ccc_neighbor=kept; Path=/local; Secure; Max-Age=3600") {
                    if (continuation.isActive) continuation.resume(it)
                }
            }
            check(saved)
            manager.flush()
            checkNeighbor()
        }

        suspend fun checkNeighbor() = withContext(Dispatchers.Main.immediate) {
            check(CookieManager.getInstance().getCookie(NEIGHBOR_URL).orEmpty().contains("ccc_neighbor=kept"))
        }
    }

    private class PrivateAccess(val access: String, val account: String) {
        override fun toString() = "PrivateAccess(<redacted>)"
    }

    private class Proofs(private val all: ByteArray) : AutoCloseable {
        private val key = all.copyOfRange(0, 32)
        val account = all.copyOfRange(32, 64)
        val firstToken = all.copyOfRange(64, 96)

        fun sign(kind: String, value: String): ByteArray =
            Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }
                .doFinal("$kind:$value".encodeToByteArray())

        fun matches(expected: ByteArray, kind: String, value: String) = MessageDigest.isEqual(
            expected,
            sign(kind, value),
        )

        override fun close() {
            all.fill(0)
            key.fill(0)
            account.fill(0)
            firstToken.fill(0)
        }
    }

    private fun readPrivateProofs(context: Context): ByteArray {
        val file = File(context.filesDir, "ccc-account-proof.bin")
        check(file.length() == 96L)
        return file.readBytes().also { check(file.delete()) }
    }

    private fun readPrivateAccess(context: Context): PrivateAccess {
        val file = File(context.filesDir, PRIVATE_ACCESS)
        check(file.length() in 1..16_384)
        val bytes = file.readBytes()
        check(file.delete())
        return try {
            val json = JSONObject(bytes.toString(Charsets.UTF_8))
            check(json.getInt("version") == 1)
            PrivateAccess(json.getString("accessToken"), json.getString("accountId"))
        } finally {
            bytes.fill(0)
        }
    }

    private suspend fun join(runtime: SyncRuntime) {
        runtime.credentials.replace(null, GitHubAccessToken("synthetic-token", null, "bearer", emptySet(), null, null))
        val panel = runtime.panel as SyncPanelController
        panel.dispatch(SyncPanelAction.Open)
        panel.dispatch(SyncPanelAction.BeginSetup)
        withTimeout(15_000) { panel.state.first { it.setupStep == SyncSetupStep.UNLOCK && !it.setupBusy } }
        panel.dispatch(SyncPanelAction.SubmitPassword("ccc-fixture-password"))
        withTimeout(20_000) { panel.state.first { it.setupStep == SyncSetupStep.COMPLETE } }
        check(runtime.connection()?.spaceId == "ccc-real-account-fixture")
    }

    private suspend fun syncUntil(runtime: SyncRuntime, done: suspend () -> Boolean) {
        repeat(3) {
            check(runtime.coordinator.synchronize(SyncTrigger.MANUAL).status == SyncRunStatus.SUCCESS)
            if (done()) return
        }
        check(done()) { "CCC sync did not complete" }
    }

    private fun routeSource(network: NetworkHelper): () -> Unit {
        val proxy = Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", 10808))
        val clients = listOf("client", "nonCloudflareClient", "cloudflareClient").associate { name ->
            val field = NetworkHelper::class.java.getDeclaredField(name).apply { isAccessible = true }
            field to field.get(network) as OkHttpClient
        }
        clients.forEach { (field, client) ->
            field.set(network, client.newBuilder().proxy(proxy).cookieJar(CookieJar.NO_COOKIES).cache(null).build())
        }
        return { clients.forEach { (field, client) -> field.set(network, client) } }
    }

    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it) }

    private companion object {
        const val APK_NAME = "tachiyomi-zh.creativecomic-v1.6.4.apk"
        const val APK_SHA256 = "5e37b7e20b846e561de47dc9e0aaefd49949b3a4aefb9e84d4d589e88ced636e"
        const val PREFS = "ccc-live-pair"
        const val PRIVATE_ACCESS = "ccc-pair-private-access.json"
        const val NEIGHBOR_URL = "https://www.creative-comic.tw/local/index"
    }
}
