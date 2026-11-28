package mihon.desktop.sync

import android.content.Context
import android.content.SharedPreferences
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mihon.data.sync.crypto.SyncSpaceCrypto
import mihon.data.sync.runtime.SyncPanelAction
import mihon.data.sync.runtime.SyncPanelController
import mihon.data.sync.runtime.SyncRuntime
import mihon.data.sync.runtime.SyncSetupStep
import mihon.data.sync.session.AuthSourceSessionExchangePort
import mihon.data.sync.transport.GitHubSyncTransport
import mihon.desktop.di.initDesktopDIForTest
import mihon.desktop.extension.DesktopExtensionManager
import mihon.desktop.extension.IsolatedDesktopPreferenceStore
import mihon.desktop.extension.Sb07RealExtensionFixture
import mihon.desktop.platform.CredentialBackend
import mihon.desktop.platform.DesktopNetworkHelper
import mihon.desktop.platform.DesktopTestProfile
import mihon.desktop.platform.IsolatedDesktopPreferences
import mihon.desktop.settings.DesktopAppPreferences
import mihon.desktop.settings.GlobalNetworkMode
import mihon.desktop.settings.PluginNetworkMode
import mihon.desktop.ui.extension.SourcePreferenceBindingRuntime
import mihon.desktop.ui.extension.SourcePreferencesState
import mihon.desktop.ui.extension.resolveSourcePreferencesState
import mihon.domain.extension.model.ExtensionArtifact
import mihon.domain.extension.model.ExtensionSourceDescriptor
import mihon.domain.extension.model.RepositoryIdentity
import mihon.domain.extension.service.ExtensionInstallState
import mihon.domain.sync.auth.GitHubAccessToken
import mihon.domain.sync.auth.GitHubAuthEndpoints
import mihon.domain.sync.runtime.SyncRunStatus
import mihon.domain.sync.runtime.SyncTrigger
import mihon.domain.sync.session.ZaimanhuaAccessTokenContract
import mihon.domain.sync.transport.SyncInitializationResult
import okhttp3.Request
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.Isolated
import tachiyomi.domain.source.service.SourceManager
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.prefs.Preferences
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

@Isolated
@Tag("real-source-account")
class ZaimanhuaLiveSessionPairTest {
    @Test
    fun `exchange original Zaimanhua token sessions through both production runtimes`(@TempDir root: File) =
        runBlocking<Unit> {
            val exchange = System.getenv("MIHON_ZAIMANHUA_EXCHANGE_DIR")?.let(::File)
            assumeTrue(exchange?.isDirectory == true)
            Sb07RealExtensionFixture.isolatePreferences()
            val exchangeDir = checkNotNull(exchange)
            val jar = Sb07RealExtensionFixture.artifact("zaimanhua")
            val key = ByteArray(32).also(SecureRandom()::nextBytes)
            var phase = "bootstrap"
            try {
                clearIsolatedSourceNode()
                SourceSessionCrossDeviceFixture(jar).use { fixture ->
                    val api = "http://127.0.0.1:${fixture.git.server.port}"
                    lateinit var account: ByteArray
                    lateinit var initialToken: ByteArray
                    withProfile(root.resolve("sender"), fixture, api, jar) { runtime, manager, source ->
                        val material = SyncSpaceCrypto.create(SPACE_ID, 1, SPACE_PASSWORD)
                        check(
                            GitHubSyncTransport(
                                Injekt.get<DesktopNetworkHelper>().client,
                                { "synthetic-token" },
                                api,
                                spaceMaterial = material,
                            ).initialize(fixture.repository, SPACE_ID, 1) is SyncInitializationResult.Initialized,
                        )
                        join(runtime)
                        phase = "original-windows-login"
                        assertEmptyCredentials()
                        check(accountId(source) == null)
                        signInThroughOriginalSettings(manager, source)
                        readDirectory(source)
                        account = proof(key, "account", checkNotNull(accountId(source)))
                        initialToken = proof(key, "token", currentToken())
                        sync(runtime)
                    }
                    exchangeDir.resolve("account-proof.bin").writeBytes(key + account + initialToken)
                    exchangeDir.resolve("windows-ready.properties")
                        .writeText("gitPort=${fixture.git.server.port}\n", Charsets.UTF_8)
                    phase = "android-receives-and-reauthenticates"
                    withTimeout(240_000) {
                        while (!exchangeDir.resolve("android-published").isFile) {
                            check(!exchangeDir.resolve("android-failure").isFile)
                            delay(200)
                        }
                    }
                    val refreshedToken = exchangeDir.resolve("android-token-proof.bin").readBytes()
                    check(refreshedToken.size == 32 && !MessageDigest.isEqual(initialToken, refreshedToken))
                    // Windows' original preference node is process-wide. The sender is closed before this cleanup.
                    // Only this test process's isolated source node is reset; its sender database and epochs remain.
                    clearIsolatedSourceNode()
                    phase = "empty-windows-receives-new-android-token"
                    val receiver = root.resolve("receiver")
                    withProfile(receiver, fixture, api, jar) { runtime, _, source ->
                        assertEmptyCredentials()
                        check(accountId(source) == null)
                        join(runtime)
                        sync(runtime)
                        assertPasswordless()
                        check(MessageDigest.isEqual(proof(key, "token", currentToken()), refreshedToken))
                        check(MessageDigest.isEqual(proof(key, "account", checkNotNull(accountId(source))), account))
                        readDirectory(source)
                    }
                    phase = "reopen-windows-receiver"
                    withProfile(receiver, fixture, api, jar, install = false) { _, _, source ->
                        assertPasswordless()
                        check(MessageDigest.isEqual(proof(key, "token", currentToken()), refreshedToken))
                        check(MessageDigest.isEqual(proof(key, "account", checkNotNull(accountId(source))), account))
                        readDirectory(source)
                    }
                    println(
                        "ZAIMANHUA_PAIR originalWindowsLogin=true cleanAndroidReceived=true " +
                            "originalAndroidLogin=true newTokenReceived=true " +
                            "cleanWindowsPasswordless=true reopenedWindowsDirectory=true",
                    )
                }
            } catch (error: Exception) {
                println("ZAIMANHUA_PAIR failedPhase=$phase exceptionType=${error.javaClass.simpleName}")
                for (frame in error.stackTrace.take(5)) {
                    println("ZAIMANHUA_PAIR failureFrame=${frame.className}.${frame.methodName}:${frame.lineNumber}")
                }
                error("Zaimanhua paired verification failed during $phase")
            } finally {
                key.fill(0)
                exchangeDir.resolve("account-proof.bin").delete()
                exchangeDir.resolve("android-token-proof.bin").delete()
                clearIsolatedSourceNode()
            }
        }

    private suspend fun signInThroughOriginalSettings(manager: DesktopExtensionManager, source: HttpSource) {
        val credentials = Sb07RealExtensionFixture.readWindowsTestCredential("Mihon-Test-Zaimanhua")
        val settings = resolveSourcePreferencesState(source) as SourcePreferencesState.Content
        SourcePreferenceBindingRuntime({ manager.getSource(SOURCE_ID) === source }, source = source).use { binding ->
            val username = settings.items.single { it.key == "USERNAME" }
            val password = settings.items.single { it.key == "PASSWORD" }
            check(binding.execute(username, credentials.username).feedback == null)
            check(binding.execute(password, credentials.password).feedback == null)
        }
    }

    private suspend fun withProfile(
        directory: File,
        fixture: SourceSessionCrossDeviceFixture,
        api: String,
        jar: File,
        install: Boolean = true,
        block: suspend (SyncRuntime, DesktopExtensionManager, HttpSource) -> Unit,
    ) {
        val previous = Injekt
        IsolatedDesktopPreferenceStore.create().use { preferences ->
            val routing = DesktopAppPreferences(preferences.store)
            routing.globalNetworkMode.set(GlobalNetworkMode.DIRECT)
            routing.pluginNetworkMode(PACKAGE).set(PluginNetworkMode.MANUAL)
            routing.pluginProxyUrl(PACKAGE).set("socks5://127.0.0.1:10808")
            val credentials = MemoryCredentials()
            val profile = initDesktopDIForTest(
                directory,
                preferences.store,
                credentialBackendFactory = { credentials },
                builtInSources = emptyList(),
            )
            try {
                val manager = Injekt.get<DesktopExtensionManager>()
                manager.awaitInitialized()
                if (install) {
                    check(
                        manager.installExtension(artifact(fixture, jar)) is ExtensionInstallState.Installed,
                    )
                }
                val source = manager.getSource(SOURCE_ID) as HttpSource
                check(manager.sourceSessionTrust(source).trusted)
                val runtime = SyncRuntime(
                    handler = Injekt.get(),
                    bootstrap = Injekt.get(),
                    creatorIndexWriter = Injekt.get(),
                    creatorRepository = Injekt.get(),
                    sourceAvailable = { Injekt.get<SourceManager>().get(it) != null },
                    secureStore = Injekt.get(),
                    preferenceStore = preferences.store,
                    productionClient = Injekt.get<DesktopNetworkHelper>().client,
                    endpoints = GitHubAuthEndpoints("$api/device", "$api/token", api),
                    sourceSessionExchange = Injekt.get<AuthSourceSessionExchangePort>(),
                )
                runtime.preferences.startup.set(false)
                try {
                    block(runtime, manager, source)
                } finally {
                    runtime.stopPanel()
                }
            } finally {
                profile.closeAndJoin()
                Injekt = previous
                credentials.clear()
            }
        }
    }

    private fun artifact(fixture: SourceSessionCrossDeviceFixture, jar: File) = ExtensionArtifact(
        name = "再漫画",
        packageName = PACKAGE,
        versionCode = ZaimanhuaAccessTokenContract.VERSION_CODE,
        versionName = "1.6.2",
        language = "zh",
        isNsfw = false,
        sources = listOf(ExtensionSourceDescriptor(SOURCE_ID, "zh", "再漫画", "https://www.zaimanhua.com")),
        repository = RepositoryIdentity("https://fixture.invalid/repo", "Fixture", ZaimanhuaAccessTokenContract.SIGNER),
        downloadUrl = "http://127.0.0.1:${fixture.site.port}/source-fixture.jar",
        iconUrl = "",
        declaredSha256 = MessageDigest.getInstance("SHA-256").digest(jar.readBytes())
            .joinToString("") { "%02x".format(it) },
    )

    private suspend fun join(runtime: SyncRuntime) {
        runtime.credentials.replace(null, GitHubAccessToken("synthetic-token", null, "bearer", emptySet(), null, null))
        val panel = runtime.panel as SyncPanelController
        panel.dispatch(SyncPanelAction.Open)
        panel.dispatch(SyncPanelAction.BeginSetup)
        withTimeout(15_000) { panel.state.first { it.setupStep == SyncSetupStep.UNLOCK && !it.setupBusy } }
        panel.dispatch(SyncPanelAction.SubmitPassword(SPACE_PASSWORD))
        withTimeout(20_000) { panel.state.first { it.setupStep == SyncSetupStep.COMPLETE } }
        check(runtime.connection()?.spaceId == SPACE_ID)
    }

    private suspend fun sync(runtime: SyncRuntime) {
        val status = runtime.coordinator.synchronize(SyncTrigger.MANUAL).status
        check(status == SyncRunStatus.SUCCESS) { "Sync status: $status" }
    }

    private fun preferences(): SharedPreferences =
        Context().getSharedPreferences("source_$SOURCE_ID", Context.MODE_PRIVATE)

    private fun currentToken(): String = checkNotNull(preferences().getString("TOKEN", null)).also {
        check(it.isNotBlank())
    }

    private fun assertEmptyCredentials() {
        check(listOf("TOKEN", "USERNAME", "PASSWORD").all { preferences().getString(it, null).isNullOrEmpty() })
    }

    private fun assertPasswordless() {
        check(listOf("USERNAME", "PASSWORD").all { preferences().getString(it, null).isNullOrEmpty() })
    }

    private fun clearIsolatedSourceNode() {
        check(DesktopTestProfile.root != null)
        check(
            System.getProperty("java.util.prefs.PreferencesFactory") ==
                "mihon.desktop.platform.IsolatedDesktopPreferencesFactory",
        )
        val root = Preferences.userRoot()
        check(root is IsolatedDesktopPreferences)
        val node = root.node("mihon/source_$SOURCE_ID")
        check(node is IsolatedDesktopPreferences && node.absolutePath() == "/mihon/source_$SOURCE_ID")
        node.clear()
        node.flush()
        assertEmptyCredentials()
    }

    private fun accountId(source: HttpSource): String? {
        val token = preferences().getString("TOKEN", null)
        val request = Request.Builder().url("https://account-api.zaimanhua.com/v1/userInfo/get")
            .headers(source.headers)
            .apply { if (!token.isNullOrBlank()) header("Authorization", "Bearer $token") }
            .build()
        return source.client.newCall(request).execute().use { response ->
            check(response.isSuccessful)
            val result = Json.parseToJsonElement(response.body.string()).jsonObject
            if (result["errno"]?.jsonPrimitive?.content != "0") return@use null
            result["data"]?.jsonObject?.get("userInfo")?.jsonObject?.get("uid")?.jsonPrimitive?.content
        }
    }

    private suspend fun readDirectory(source: HttpSource) {
        check(source.getPopularManga(1).mangas.isNotEmpty())
    }

    private fun proof(key: ByteArray, kind: String, value: String) =
        Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }
            .doFinal("$kind:$value".encodeToByteArray())

    private class MemoryCredentials : CredentialBackend {
        private val values = mutableMapOf<String, CharArray>()

        @Synchronized
        override fun save(account: String, secret: CharArray) {
            values.put(account, secret.copyOf())?.fill(' ')
        }

        @Synchronized
        override fun load(account: String) = values[account]?.copyOf()

        @Synchronized
        override fun delete(account: String) {
            values.remove(account)?.fill(' ')
        }

        @Synchronized
        fun clear() {
            values.values.forEach { it.fill(' ') }
            values.clear()
        }
    }

    private companion object {
        const val PACKAGE = ZaimanhuaAccessTokenContract.PACKAGE
        const val SOURCE_ID = ZaimanhuaAccessTokenContract.SOURCE_ID
        const val SPACE_ID = "zaimanhua-real-account-fixture"
        const val SPACE_PASSWORD = "zaimanhua-fixture-password"
    }
}
