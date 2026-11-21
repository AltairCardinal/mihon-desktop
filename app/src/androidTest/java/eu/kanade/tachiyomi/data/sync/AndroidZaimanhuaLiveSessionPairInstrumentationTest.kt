package eu.kanade.tachiyomi.data.sync

import android.content.Context
import android.content.Intent
import android.os.Process
import android.view.View
import android.widget.FrameLayout
import androidx.preference.EditTextPreference
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import eu.kanade.domain.extension.interactor.TrustExtension
import eu.kanade.tachiyomi.extension.ExtensionManager
import eu.kanade.tachiyomi.extension.util.ExtensionLoader
import eu.kanade.tachiyomi.network.AndroidCookieSessionStatus
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.source.ConfigurableSource
import eu.kanade.tachiyomi.source.online.HttpSource
import eu.kanade.tachiyomi.source.sourcePreferences
import eu.kanade.tachiyomi.ui.browse.extension.details.SourcePreferencesFragment
import eu.kanade.tachiyomi.ui.main.MainActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import mihon.data.sync.runtime.SyncPanelAction
import mihon.data.sync.runtime.SyncPanelController
import mihon.data.sync.runtime.SyncRuntime
import mihon.data.sync.runtime.SyncSetupStep
import mihon.data.sync.session.AuthSourceSessionExchangePort
import mihon.domain.sync.auth.GitHubAccessToken
import mihon.domain.sync.auth.GitHubAuthEndpoints
import mihon.domain.sync.runtime.SyncRunStatus
import mihon.domain.sync.runtime.SyncTrigger
import mihon.domain.sync.session.ZaimanhuaAccessTokenContract
import okhttp3.OkHttpClient
import okhttp3.Request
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

class AndroidZaimanhuaLiveSessionPairInstrumentationTest {
    @Test
    fun receiveWindowsTokenWithoutAnyLocalCredentials() = runBlocking<Unit> {
        withProfile(install = true) { context, runtime, source ->
            val preferences = (source as ConfigurableSource).sourcePreferences()
            check(listOf("TOKEN", "USERNAME", "PASSWORD").all { preferences.getString(it, null).isNullOrEmpty() })
            check(accountId(source) == null)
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
            sync(runtime)
            verifyReceivedSession(context, source)
            check(
                context.getSharedPreferences("zaimanhua-pair", Context.MODE_PRIVATE).edit()
                    .putInt("receiverPid", Process.myPid()).commit(),
            )
            println(
                "ZAIMANHUA_PAIR_ANDROID cleanReceived=true passwordEmpty=true tokenMatched=true accountMatched=true",
            )
        }
    }

    @Test
    fun reopenTheReceivedSessionAndPublishANewOriginalLogin() = runBlocking<Unit> {
        withProfile(install = false) { context, runtime, source ->
            val previousPid = context.getSharedPreferences("zaimanhua-pair", Context.MODE_PRIVATE)
                .getInt("receiverPid", -1)
            check(previousPid > 0 && previousPid != Process.myPid())
            runtime.resumeIfNeeded()
            val key = verifyReceivedSession(context, source, retainKey = true)
            try {
                val previousToken = currentToken(source)
                val previousAccount = checkNotNull(accountId(source))
                val input = File(context.filesDir, "zaimanhua-live-credential.json")
                val credentials = JSONObject(input.readText(Charsets.UTF_8))
                check(input.delete())
                signInThroughOriginalSettings(context, source, credentials)
                readDirectory(source)
                val token = currentToken(source)
                check(token != previousToken)
                check(accountId(source) == previousAccount)
                val result = proof(key, "token", token)
                File(context.filesDir, "zaimanhua-android-token-proof.bin").writeBytes(result)
                sync(runtime)
                println("ZAIMANHUA_PAIR_ANDROID reopened=true originalLogin=true tokenRotated=true accountMatched=true")
            } finally {
                key.fill(0)
            }
        }
    }

    private suspend fun verifyReceivedSession(
        context: Context,
        source: HttpSource,
        retainKey: Boolean = false,
    ): ByteArray {
        val file = File(context.filesDir, "zaimanhua-account-proof.bin")
        val expected = file.readBytes()
        check(file.delete() && expected.size == 96)
        val key = expected.copyOfRange(0, 32)
        var keepKey = false
        try {
            val preferences = (source as ConfigurableSource).sourcePreferences()
            check(listOf("USERNAME", "PASSWORD").all { preferences.getString(it, null).isNullOrEmpty() })
            check(MessageDigest.isEqual(proof(key, "token", currentToken(source)), expected.copyOfRange(64, 96)))
            check(
                MessageDigest.isEqual(
                    proof(key, "account", checkNotNull(accountId(source))),
                    expected.copyOfRange(32, 64),
                ),
            )
            readDirectory(source)
            keepKey = retainKey
            return if (retainKey) key else ByteArray(0)
        } finally {
            expected.fill(0)
            if (!keepKey) key.fill(0)
        }
    }

    private fun signInThroughOriginalSettings(context: Context, source: HttpSource, credentials: JSONObject) {
        ActivityScenario.launch<MainActivity>(Intent(context, MainActivity::class.java)).use { scenario ->
            scenario.onActivity { activity ->
                val container = FrameLayout(activity).apply { id = View.generateViewId() }
                activity.addContentView(
                    container,
                    FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT,
                    ),
                )
                val fragment = SourcePreferencesFragment.getInstance(source.id)
                activity.supportFragmentManager.beginTransaction().replace(container.id, fragment).commitNow()
                val username = checkNotNull(fragment.preferenceScreen.findPreference<EditTextPreference>("USERNAME"))
                val password = checkNotNull(fragment.preferenceScreen.findPreference<EditTextPreference>("PASSWORD"))
                check(username.callChangeListener(credentials.getString("username")))
                username.text = credentials.getString("username")
                check(password.callChangeListener(credentials.getString("password")))
                password.text = credentials.getString("password")
            }
        }
    }

    private suspend fun withProfile(
        install: Boolean,
        action: suspend (Context, SyncRuntime, HttpSource) -> Unit,
    ) {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("zaimanhuaPair") == "1")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName == "app.mihon.desktop.fork.dev")
        stopStockSyncForLiveSourcePair(context)
        val api = "http://127.0.0.1:${checkNotNull(args.getString("zaimanhuaGitPort")).toInt()}"
        val network = Injekt.get<NetworkHelper>()
        withTimeout(15_000) { while (network.sessions.status != AndroidCookieSessionStatus.Ready) delay(25) }
        val gitClient = network.client
        val restore = routeClients(network)
        var phase = "original-signed-plugin"
        try {
            val manager = Injekt.get<ExtensionManager>()
            val sources = Injekt.get<SourceManager>()
            withTimeout(15_000) {
                manager.isInitialized.first { it }
                sources.isInitialized.first { it }
            }
            if (install) {
                val apk = File(checkNotNull(context.externalCacheDir), APK_NAME)
                check(apk.length() == 63_311L && sha256(apk.readBytes()) == APK_SHA256)
                check(ExtensionLoader.getExtensionPackageInfoFromPkgName(context, PACKAGE) == null)
                Injekt.get<TrustExtension>().trust(PACKAGE, ZaimanhuaAccessTokenContract.VERSION_CODE, SIGNER)
                check(ExtensionLoader.installPrivateExtensionFile(context, apk))
            }
            val source = withTimeout(15_000) {
                var current = sources.get(SOURCE_ID) as? HttpSource
                while (current == null) {
                    delay(25)
                    current = sources.get(SOURCE_ID) as? HttpSource
                }
                current
            }
            check(manager.sourceSessionTrust(source).trusted)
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
                sourceSessionExchange = Injekt.get<AuthSourceSessionExchangePort>(),
            )
            runtime.preferences.startup.set(false)
            val restoreRuntime = bindLiveSourcePairRuntime(context, runtime)
            try {
                phase = if (install) "clean-receiver" else "reopen-and-native-login"
                action(context, runtime, source)
            } finally {
                runtime.stopPanel()
                restoreRuntime()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            val frame = error.stackTrace.firstOrNull()
            error("Zaimanhua pair failed during $phase (${error.javaClass.simpleName}) at $frame")
        } finally {
            restore()
            File(context.filesDir, "zaimanhua-live-credential.json").delete()
            File(context.filesDir, "zaimanhua-account-proof.bin").delete()
        }
    }

    private fun routeClients(network: NetworkHelper): () -> Unit {
        val fields = listOf("client", "nonCloudflareClient", "cloudflareClient").associate { name ->
            val field = NetworkHelper::class.java.getDeclaredField(name).apply { isAccessible = true }
            field to (field.get(network) as OkHttpClient)
        }
        val proxy = Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", 10808))
        fields.forEach { (field, client) ->
            field.set(
                network,
                client.newBuilder().proxy(proxy).cache(null)
                    .callTimeout(java.time.Duration.ofSeconds(30)).build(),
            )
        }
        return { fields.forEach { (field, client) -> field.set(network, client) } }
    }

    private suspend fun sync(runtime: SyncRuntime) {
        val status = runtime.coordinator.synchronize(SyncTrigger.MANUAL).status
        check(status == SyncRunStatus.SUCCESS) { "Android sync status: $status" }
    }

    private fun currentToken(source: HttpSource): String =
        checkNotNull((source as ConfigurableSource).sourcePreferences().getString("TOKEN", null)).also {
            check(it.isNotBlank())
        }

    private suspend fun accountId(source: HttpSource): String? = withContext(Dispatchers.IO) {
        val token = (source as ConfigurableSource).sourcePreferences().getString("TOKEN", null)
        source.client.newCall(
            Request.Builder().url("https://account-api.zaimanhua.com/v1/userInfo/get")
                .headers(source.headers)
                .apply { if (!token.isNullOrBlank()) header("Authorization", "Bearer $token") }
                .build(),
        ).execute().use { response ->
            check(response.isSuccessful)
            val result = JSONObject(response.body.string())
            if (result.optInt("errno", -1) != 0) return@use null
            result.optJSONObject("data")?.optJSONObject("userInfo")?.optString("uid")?.takeIf(String::isNotBlank)
        }
    }

    private suspend fun readDirectory(source: HttpSource) {
        withContext(Dispatchers.IO) { check(source.getPopularManga(1).mangas.isNotEmpty()) }
    }

    private fun proof(key: ByteArray, kind: String, value: String): ByteArray =
        Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }
            .doFinal("$kind:$value".encodeToByteArray())

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it) }

    private companion object {
        const val PACKAGE = ZaimanhuaAccessTokenContract.PACKAGE
        const val SOURCE_ID = ZaimanhuaAccessTokenContract.SOURCE_ID
        const val SIGNER = ZaimanhuaAccessTokenContract.SIGNER
        const val APK_NAME = "tachiyomi-zh.zaimanhua-v1.6.2.apk"
        const val APK_SHA256 = "dacd9547f06cc2f93669c8a3615ab918f422ed5b1329dbbecad480dde4e0a9b3"
        const val SPACE_ID = "zaimanhua-real-account-fixture"
        const val SPACE_PASSWORD = "zaimanhua-fixture-password"
    }
}
