package eu.kanade.tachiyomi.data.sync

import android.content.Context
import android.os.Process
import android.util.Log
import android.webkit.CookieManager
import androidx.test.platform.app.InstrumentationRegistry
import eu.kanade.domain.extension.interactor.TrustExtension
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.extension.ExtensionManager
import eu.kanade.tachiyomi.extension.util.ExtensionLoader
import eu.kanade.tachiyomi.network.AndroidCookieExportResult
import eu.kanade.tachiyomi.network.AndroidCookieSessionStatus
import eu.kanade.tachiyomi.network.CookieScope
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import mihon.data.sync.runtime.SyncDiagnosticJournal
import mihon.data.sync.runtime.SyncJournalEventKind
import mihon.data.sync.runtime.SyncPanelAction
import mihon.data.sync.runtime.SyncPanelController
import mihon.data.sync.runtime.SyncRuntime
import mihon.data.sync.runtime.SyncSetupStep
import mihon.data.sync.session.AuthSourceSessionExchangePort
import mihon.domain.sync.auth.GitHubAccessToken
import mihon.domain.sync.auth.GitHubAuthEndpoints
import mihon.domain.sync.runtime.SyncRunResult
import mihon.domain.sync.runtime.SyncRunStatus
import mihon.domain.sync.runtime.SyncTrigger
import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okio.Path.Companion.toPath
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import tachiyomi.domain.source.service.SourceManager
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.net.InetSocketAddress
import java.net.Proxy
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

class AndroidKomiicLiveInstrumentationTest {
    @Test
    fun receiveWindowsKomiicInAnEmptyProfile() = runBlocking<Unit> {
        withPairedProfile(install = true) { context, runtime, source ->
            check(liveKomiicAccount(source.client) == null)
            runtime.preferences.startup.set(false)
            runtime.credentials.replace(
                null,
                GitHubAccessToken("synthetic-token", null, "bearer", emptySet(), null, null),
            )
            val panel = runtime.panel as SyncPanelController
            panel.dispatch(SyncPanelAction.Open)
            panel.dispatch(SyncPanelAction.BeginSetup)
            withTimeout(15_000) { panel.state.first { it.setupStep == SyncSetupStep.UNLOCK && !it.setupBusy } }
            panel.dispatch(SyncPanelAction.SubmitPassword(SPACE_PASSWORD))
            withTimeout(20_000) { panel.state.first { it.setupStep == SyncSetupStep.COMPLETE } }
            check(runtime.connection()?.spaceId == SPACE_ID)
            val receipts = context.getSharedPreferences("komiic-pair", Context.MODE_PRIVATE)
            check(receipts.edit().putInt("previousPid", Process.myPid()).commit())
        }
    }

    @Test
    fun readAfterRestartAndPublishARefreshedKomiicSession() = runBlocking<Unit> {
        withPairedProfile(install = false) { context, runtime, source ->
            val previous = context.getSharedPreferences("komiic-pair", Context.MODE_PRIVATE).getInt("previousPid", -1)
            check(previous > 0 && previous != Process.myPid())
            runtime.resumeIfNeeded()
            val proof = File(context.filesDir, "komiic-account-proof.bin")
            val expected = proof.readBytes()
            check(proof.delete() && expected.size == 96)
            val key = expected.copyOfRange(0, 32)
            try {
                val client = source.client
                val receivedCookie = accessCookie(client)
                check(MessageDigest.isEqual(proof(key, "cookie", receivedCookie), expected.copyOfRange(64, 96)))
                val account = checkNotNull(liveKomiicAccount(client))
                check(MessageDigest.isEqual(proof(key, "account", account), expected.copyOfRange(32, 64)))
                readKomiicImage(source, client)
                val before = accessCookie(client)
                postKomiic(client, "/auth/refresh", JSONObject()).use {
                    check(it.isSuccessful) { "Komiic refresh HTTP ${it.code}" }
                }
                val after = accessCookie(client)
                check(after != before && liveKomiicAccount(client) == account)
                CookieManager.getInstance().flush()
                val result = runtime.coordinator.synchronize(SyncTrigger.MANUAL)
                check(result.status == SyncRunStatus.SUCCESS) { "Android sync status: ${result.status}" }
                File(context.filesDir, "komiic-publish-proof.bin").writeBytes(proof(key, "cookie", after))
                if (InstrumentationRegistry.getArguments().getString("komiicRevoke") == "1") {
                    val jar = Injekt.get<NetworkHelper>().cookieJar
                    val neighborUrl = NEIGHBOR_URL.toHttpUrl()
                    val neighbor = Cookie.Builder().name(ACCESS_COOKIE).value(NEIGHBOR_VALUE)
                        .hostOnlyDomain(neighborUrl.host).path("/local").secure()
                        .expiresAt(System.currentTimeMillis() + 3_600_000).build()
                    jar.saveFromResponse(neighborUrl, listOf(neighbor))
                    CookieManager.getInstance().flush()
                }
            } finally {
                key.fill(0)
                expected.fill(0)
            }
            println("KOMIIC_PAIR_ANDROID clean=true restarted=true accountMatched=true imageReceived=true rotated=true")
        }
    }

    @Test
    fun receiveWebsiteLogoutAndKeepTheNeighboringKomiicCookie() = runBlocking<Unit> {
        withPairedProfile(install = false) { _, runtime, source ->
            val connection = runtime.connection()
            Log.i(
                "KomiicPair",
                "logout before sync: expectedSpace=${connection?.spaceId == SPACE_ID}, " +
                    "enabled=${connection?.enabled == true}",
            )
            val initial = runtime.coordinator.synchronize(SyncTrigger.MANUAL)
            logSync("first", initial)
            if (initial.status == SyncRunStatus.SKIPPED && initial.problem == null) {
                val recovered = runtime.resumeIfNeeded()
                Log.i("KomiicPair", "logout attempted startup recovery: completed=$recovered")
                val retry = runtime.coordinator.synchronize(SyncTrigger.MANUAL)
                logSync("after startup recovery", retry)
                check(retry.status == SyncRunStatus.SUCCESS)
            } else {
                check(initial.status == SyncRunStatus.SUCCESS)
            }
            val root = "https://komiic.com/".toHttpUrl()
            val jar = Injekt.get<NetworkHelper>().cookieJar
            val exported = jar.exportSession(
                CookieScope("komiic-live-revoked", setOf(root.host)),
                setOf(root, NEIGHBOR_URL.toHttpUrl()),
            ) as AndroidCookieExportResult.Exported
            val matching = exported.snapshot.cookies.filter { it.name == ACCESS_COOKIE }
            check(matching.none { it.path == "/" })
            val local = matching.single { it.path == "/local" }
            check(local.hostOnly && local.value == NEIGHBOR_VALUE)
            check(liveKomiicAccount(source.client) == null)
            println("KOMIIC_PAIR_ANDROID remotelyRevoked=true neighborPreserved=true anonymousAgain=true")
        }
    }

    private fun logSync(stage: String, result: SyncRunResult) {
        Log.i(
            "KomiicPair",
            "logout sync $stage: status=${result.status}, problem=${result.problem}, " +
                "network=${result.networkPhase}, http=${result.httpStatus}",
        )
    }

    private fun accessCookie(client: OkHttpClient): String =
        client.cookieJar.loadForRequest("https://komiic.com/".toHttpUrl()).single { it.name == ACCESS_COOKIE }.value

    private fun proof(key: ByteArray, kind: String, value: String): ByteArray =
        Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }
            .doFinal("$kind:$value".encodeToByteArray())

    private suspend fun withPairedProfile(
        install: Boolean,
        block: suspend (Context, SyncRuntime, HttpSource) -> Unit,
    ) {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("komiicPair") == "1")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName == "app.mihon.desktop.fork.dev")
        stopStockSyncForLiveSourcePair(context)
        val api = "http://127.0.0.1:${checkNotNull(args.getString("komiicGitPort")).toInt()}"
        val diagnosticJournal = SyncDiagnosticJournal(
            File(context.cacheDir, "komiic-pair-diagnostics").absolutePath.toPath(),
        )
        val network = Injekt.get<NetworkHelper>()
        withTimeout(15_000) { while (network.sessions.status != AndroidCookieSessionStatus.Ready) delay(25) }
        val gitClient = network.client
        val restore = routeExtensionClients(network)
        var phase = "signed-plugin"
        try {
            val manager = Injekt.get<ExtensionManager>()
            val sources = Injekt.get<SourceManager>()
            if (install) {
                withTimeout(15_000) {
                    manager.isInitialized.first { it }
                    sources.isInitialized.first { it }
                }
                installSignedKomiic(context)
            }
            val source = awaitKomiic(sources)
            check(manager.sourceSessionTrust(source).trusted)
            phase = "runtime"
            val port = Injekt.get<AuthSourceSessionExchangePort>()
            val candidate = port.candidates(SPACE_ID, 1).single { it.scope.source.sourceId == SOURCE_ID }
            check(candidate.adapterSupported && candidate.cookieContract != null)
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
                diagnosticJournal = diagnosticJournal,
                sourceSessionExchange = port,
            )
            val restoreRuntime = bindLiveSourcePairRuntime(context, runtime)
            try {
                phase = if (install) "receive" else "restart-and-publish"
                block(context, runtime, source)
            } finally {
                runtime.stopPanel()
                restoreRuntime()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            diagnosticJournal.snapshot().events.filter { it.kind == SyncJournalEventKind.EXCEPTION }.takeLast(3)
                .forEach { event ->
                    for (failure in event.exceptions) {
                        Log.i("KomiicPair", "sync failure: stage=${event.stage} type=${failure.type}")
                        failure.frames.take(6).forEach { frame -> Log.i("KomiicPair", "sync frame: $frame") }
                    }
                }
            val frame = error.stackTrace.firstOrNull()
            error("Komiic pair failed during $phase (${error.javaClass.simpleName}) at $frame")
        } finally {
            restore()
        }
    }

    @Test
    fun pinnedKomiicReadsOnlineAccountAndAnImageThroughTheOriginalPlugin() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("komiicLive") == "1")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val privateInput = File(context.filesDir, "komiic-live-credential.json")
        val network = Injekt.get<NetworkHelper>()
        withTimeout(10_000) { while (network.sessions.status != AndroidCookieSessionStatus.Ready) delay(10) }
        val trust = Injekt.get<SourcePreferences>().trustedExtensions()
        val originalTrust = trust.get()
        val wasSet = trust.isSet()
        val restore = routeExtensionClients(network)
        var phase = "dedicated-input"
        var installed = false
        try {
            val credential = JSONObject(privateInput.readText(Charsets.UTF_8))
            check(privateInput.delete()) { "Could not consume dedicated test input" }
            phase = "signed-install"
            installSignedKomiic(context)
            installed = true
            val source = awaitKomiic(Injekt.get())
            val client = source.client
            phase = "anonymous-account"
            check(liveKomiicAccount(client) == null)
            phase = "website-login"
            val auth = JSONObject()
                .put("email", credential.getString("username"))
                .put("password", credential.getString("password"))
            postKomiic(client, "/api/login", auth).use { response ->
                check(response.isSuccessful) { "Komiic login HTTP ${response.code}" }
            }
            phase = "authenticated-account"
            check(liveKomiicAccount(client) != null)
            val origin = source.baseUrl.toHttpUrl()
            val exported = network.cookieJar.exportSession(
                CookieScope("komiic-live", setOf(origin.host)),
                setOf(origin),
            )
            val exact = (exported as AndroidCookieExportResult.Exported).snapshot.cookies.single {
                it.name == ACCESS_COOKIE && it.path == "/"
            }
            check(!exact.hostOnly && exact.secure && exact.canonicalDomain == "komiic.com" && exact.expiresAt != null)
            phase = "original-plugin-image"
            readKomiicImage(source, client)
            println(
                "KOMIIC_ANDROID_LIVE signedOriginal=true accountPresent=true imageReceived=true exactDomainCookie=true",
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            error("Komiic online verification failed during $phase (${error.javaClass.simpleName})")
        } finally {
            if (privateInput.exists()) check(privateInput.delete())
            if (installed) ExtensionLoader.uninstallPrivateExtension(context, PACKAGE)
            if (wasSet) trust.set(originalTrust) else trust.delete()
            restore()
        }
    }

    private fun routeExtensionClients(network: NetworkHelper): () -> Unit {
        val proxy = Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", 10808))
        val fields = listOf("client", "nonCloudflareClient", "cloudflareClient").associate { name ->
            val field = NetworkHelper::class.java.getDeclaredField(name).apply { isAccessible = true }
            field to (field.get(network) as OkHttpClient)
        }
        fields.forEach { (field, client) -> field.set(network, client.newBuilder().proxy(proxy).cache(null).build()) }
        return { fields.forEach { (field, client) -> field.set(network, client) } }
    }

    private suspend fun installSignedKomiic(context: Context) {
        val apk = File(checkNotNull(context.externalCacheDir), "tachiyomi-zh.komiic-v1.6.11.apk")
        check(apk.length() == 59_263L && sha256(apk.readBytes()) == APK_SHA256)
        check(ExtensionLoader.getExtensionPackageInfoFromPkgName(context, PACKAGE) == null)
        Injekt.get<TrustExtension>().trust(PACKAGE, 106011L, SIGNER)
        check(ExtensionLoader.installPrivateExtensionFile(context, apk))
    }

    private suspend fun awaitKomiic(sources: SourceManager): HttpSource = withTimeout(15_000) {
        var found = sources.get(SOURCE_ID) as? HttpSource
        while (found == null) {
            delay(25)
            found = sources.get(SOURCE_ID) as? HttpSource
        }
        check(found.javaClass.name == "keiyoushi.source.Generated")
        check(found.baseUrl.toHttpUrl().host == "komiic.com")
        found
    }

    private suspend fun readKomiicImage(source: HttpSource, client: OkHttpClient) {
        val parameters = JSONObject()
            .put("limit", 8).put("offset", 0).put("orderBy", "DATE_UPDATED").put("asc", false)
        val listing = JSONObject()
            .put("operationName", "recentUpdate")
            .put(
                "query",
                "query recentUpdate(\$pagination: Pagination!){recentUpdate(pagination:\$pagination){id warnings}}",
            )
            .put("variables", JSONObject().put("pagination", parameters))
        val comics = queryKomiic(client, listing).getJSONArray("recentUpdate")
        val allowed = (0 until comics.length()).asSequence().map(comics::getJSONObject).first {
            (it.optJSONArray("warnings")?.length() ?: 0) == 0
        }
        val comicId = allowed.getString("id")
        check(comicId.matches(Regex("[A-Za-z0-9_-]+")))
        val manga = SManga.create().apply { url = "/comic/$comicId" }
        val chapter = source.getMangaUpdate(manga, emptyList(), fetchDetails = false, fetchChapters = true)
            .chapters.first()
        val page = source.getPageList(chapter).first()
        source.getImage(page).use { response ->
            check(response.isSuccessful && response.body.contentType()?.type == "image")
            check(!response.body.source().exhausted())
        }
    }

    private suspend fun liveKomiicAccount(client: OkHttpClient): String? {
        val body = JSONObject(
            """{"operationName":"accountQuery","query":"query accountQuery { account { id } }"}""",
        )
        return queryKomiic(client, body).optJSONObject("account")?.optString("id")
            ?.takeUnless { it.isNullOrBlank() || it == "0" }
    }

    private suspend fun queryKomiic(client: OkHttpClient, payload: JSONObject): JSONObject =
        postKomiic(client, "/api/query", payload).use { response ->
            check(response.isSuccessful) { "Komiic query HTTP ${response.code}" }
            JSONObject(response.body.string()).optJSONObject("data") ?: JSONObject()
        }

    private suspend fun postKomiic(client: OkHttpClient, path: String, json: JSONObject) = withContext(Dispatchers.IO) {
        client.newCall(
            Request.Builder()
                .url("https://komiic.com$path")
                .header("Origin", "https://komiic.com")
                .header("Accept", "application/json")
                .post(json.toString().toRequestBody("application/json".toMediaType()))
                .build(),
        ).execute()
    }

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it) }

    private companion object {
        const val APK_SHA256 = "25e0ec8c24cf80fa8e906ef0ed238020cff3e3511eafc49c1c085bcd2ca8572e"
        const val PACKAGE = "eu.kanade.tachiyomi.extension.zh.komiic"
        const val SIGNER = "9add655a78e96c4ec7a53ef89dccb557cb5d767489fac5e785d671a5a75d4da2"
        const val SOURCE_ID = 792_932_060_924_485_302L
        const val ACCESS_COOKIE = "komiic-access-token"
        const val NEIGHBOR_URL = "https://komiic.com/local/index"
        const val NEIGHBOR_VALUE = "android-local-fixture"
        const val SPACE_ID = "komiic-real-account-fixture"
        const val SPACE_PASSWORD = "komiic-fixture-password"
    }
}
