package mihon.desktop.sync

import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mihon.data.sync.crypto.SyncSpaceCrypto
import mihon.data.sync.runtime.SyncPanelAction
import mihon.data.sync.runtime.SyncPanelController
import mihon.data.sync.runtime.SyncRuntime
import mihon.data.sync.runtime.SyncSetupStep
import mihon.data.sync.runtime.enqueueSourceLogout
import mihon.data.sync.runtime.prepareSourceLogout
import mihon.data.sync.runtime.sourceLogoutStillAllowed
import mihon.data.sync.session.AuthScopeDeliveryState
import mihon.data.sync.session.AuthSourceSessionExchangePort
import mihon.data.sync.session.SourceLogoutEnqueueResult
import mihon.data.sync.session.SourceSessionPlatformAdapter
import mihon.data.sync.transport.GitHubSyncTransport
import mihon.desktop.di.initDesktopDIForTest
import mihon.desktop.extension.DesktopExtensionManager
import mihon.desktop.extension.IsolatedDesktopPreferenceStore
import mihon.desktop.extension.KomiicWebsiteFixture
import mihon.desktop.extension.Sb07RealExtensionFixture
import mihon.desktop.platform.CredentialBackend
import mihon.desktop.platform.DesktopNetworkHelper
import mihon.desktop.settings.DesktopAppPreferences
import mihon.desktop.settings.GlobalNetworkMode
import mihon.desktop.settings.PluginNetworkMode
import mihon.domain.extension.service.ExtensionInstallState
import mihon.domain.sync.auth.GitHubAccessToken
import mihon.domain.sync.auth.GitHubAuthEndpoints
import mihon.domain.sync.runtime.SyncRunStatus
import mihon.domain.sync.runtime.SyncTrigger
import mihon.domain.sync.transport.SyncInitializationResult
import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.Isolated
import tachiyomi.domain.source.service.SourceManager
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URI
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

@Isolated
@Tag("real-source-account")
class KomiicCrossDeviceAcceptanceTest {
    @Test
    fun `exchange the real Komiic website session in both directions`(@TempDir root: File) = runBlocking<Unit> {
        val exchange = System.getenv("MIHON_KOMIIC_EXCHANGE_DIR")?.let(::File)
        assumeTrue(exchange?.isDirectory == true)
        Sb07RealExtensionFixture.isolatePreferences()
        val exchangeDir = checkNotNull(exchange)
        val apk = Sb07RealExtensionFixture.artifact("komiic", "apk")
        val key = ByteArray(32).also(SecureRandom()::nextBytes)
        var phase = "bootstrap"
        try {
            SourceSessionCrossDeviceFixture(apk).use { fixture ->
                val api = "http://127.0.0.1:${fixture.git.server.port}"
                lateinit var expectedAccount: ByteArray
                lateinit var windowsCookieProof: ByteArray
                withProfile(root.resolve("origin"), fixture, api) { runtime, source ->
                    val material = SyncSpaceCrypto.create(SPACE_ID, 1, SPACE_PASSWORD)
                    val client = Injekt.get<DesktopNetworkHelper>().client
                    check(
                        GitHubSyncTransport(client, { "synthetic-token" }, api, spaceMaterial = material)
                            .initialize(fixture.repository, SPACE_ID, 1) is SyncInitializationResult.Initialized,
                    )
                    phase = "windows-first-login"
                    join(runtime)
                    check(KomiicWebsiteFixture.accountId(source.client) == null)
                    KomiicWebsiteFixture.signIn(source.client)
                    expectedAccount = accountProof(key, source)
                    KomiicWebsiteFixture.readImage(source, source.client)
                    windowsCookieProof = cookieProof(key, source)
                    sync(runtime)
                }
                val initial = wireSession(fixture).copyOf()
                exchangeDir.resolve("account-proof.bin").writeBytes(key + expectedAccount + windowsCookieProof)
                exchangeDir.resolve("windows-ready.properties").writeText("gitPort=${fixture.git.server.port}\n")
                phase = "android-receive-and-publish"
                awaitAndroid(exchangeDir, "android-published")
                check(!initial.contentEquals(wireSession(fixture)))
                val rotated = exchangeDir.resolve("android-cookie-proof.bin").readBytes()
                check(rotated.size == 32 && !MessageDigest.isEqual(rotated, windowsCookieProof))
                phase = "fresh-windows-receives-android"
                val receiver = root.resolve("receiver")
                withProfile(receiver, fixture, api) { runtime, source ->
                    check(KomiicWebsiteFixture.accountId(source.client) == null)
                    join(runtime)
                    sync(runtime)
                    check(MessageDigest.isEqual(cookieProof(key, source), rotated))
                    check(MessageDigest.isEqual(accountProof(key, source), expectedAccount))
                    KomiicWebsiteFixture.readImage(source, source.client)
                }
                phase = "reopen-windows-receiver"
                withProfile(receiver, fixture, api, install = false) { _, source ->
                    check(MessageDigest.isEqual(cookieProof(key, source), rotated))
                    check(MessageDigest.isEqual(accountProof(key, source), expectedAccount))
                    KomiicWebsiteFixture.readImage(source, source.client)
                }
                println(
                    "KOMIIC_PAIR windowsSent=true androidRotatedSessionReceived=true " +
                        "cleanWindowsAccount=true reopenedWindowsImage=true",
                )
                if (System.getenv("MIHON_KOMIIC_REVOKE") == "1") {
                    phase = "windows-confirmed-website-logout"
                    withProfile(root.resolve("revoker"), fixture, api) { runtime, source ->
                        join(runtime)
                        sync(runtime)
                        check(MessageDigest.isEqual(cookieProof(key, source), rotated))
                        signOutAcrossDevices(runtime, source)
                    }
                    exchangeDir.resolve("windows-revoked").createNewFile()
                    phase = "android-receives-revoke"
                    awaitAndroid(exchangeDir, "android-revoked")
                    println(
                        "KOMIIC_PAIR windowsWebsiteLogout=true androidRevoked=true neighboringCookiesPreserved=true",
                    )
                }
            }
        } catch (error: Exception) {
            println("KOMIIC_PAIR failedPhase=$phase exceptionType=${error.javaClass.simpleName}")
            for (frame in error.stackTrace.take(4)) {
                println("KOMIIC_PAIR failureFrame=${frame.className}.${frame.methodName}:${frame.lineNumber}")
            }
            error("Komiic two-peer verification failed during $phase")
        } finally {
            key.fill(0)
            exchangeDir.resolve("account-proof.bin").delete()
            exchangeDir.resolve("android-cookie-proof.bin").delete()
        }
    }

    private suspend fun awaitAndroid(directory: File, signal: String) {
        withTimeout(180_000) {
            while (!directory.resolve(signal).isFile) {
                check(!directory.resolve("android-failure").isFile)
                delay(200)
            }
        }
    }

    private suspend fun signOutAcrossDevices(runtime: SyncRuntime, source: HttpSource) {
        val neighborUrl = "https://komiic.com/local/index".toHttpUrl()
        val jar = Injekt.get<DesktopNetworkHelper>().cookieJar
        val neighbor = Cookie.Builder().name(ACCESS_COOKIE).value("windows-local-fixture")
            .hostOnlyDomain(neighborUrl.host).path("/local").secure()
            .expiresAt(System.currentTimeMillis() + 3_600_000).build()
        jar.saveFromResponse(neighborUrl, listOf(neighbor))
        val connection = checkNotNull(runtime.connection())
        val port = checkNotNull(runtime.authSourceSessionPort)
        val candidate = port.candidates(connection.spaceId, connection.generation)
            .single { it.scope.source.sourceId == SOURCE_ID }
        val adapter = Injekt.get<SourceSessionPlatformAdapter>() as DesktopSourceSessionPlatformAdapter
        val ticket = checkNotNull(runtime.prepareSourceLogout(candidate, currentCoroutineContext().job))
        val result = adapter.executeLogout(candidate, ticket) { runtime.sourceLogoutStillAllowed(candidate, ticket) }
        check(result is DesktopSourceLogoutResult.Verified) { "Website logout: ${result.javaClass.simpleName}" }
        check(runtime.enqueueSourceLogout(candidate, result.proof) is SourceLogoutEnqueueResult.Queued)
        sync(runtime)
        check(port.scopeStates.value[SOURCE_ID]?.deliveryState == AuthScopeDeliveryState.REVOKED)
        check(KomiicWebsiteFixture.accountId(source.client) == null)
        check(jar.get(neighborUrl).single { it.name == ACCESS_COOKIE }.value == neighbor.value)
    }

    private suspend fun withProfile(
        directory: File,
        fixture: SourceSessionCrossDeviceFixture,
        api: String,
        install: Boolean = true,
        block: suspend (SyncRuntime, HttpSource) -> Unit,
    ) {
        val previous = Injekt
        IsolatedDesktopPreferenceStore.create().use { preferences ->
            val routing = DesktopAppPreferences(preferences.store)
            routing.globalNetworkMode.set(GlobalNetworkMode.DIRECT)
            routing.pluginNetworkMode(PACKAGE).set(PluginNetworkMode.MANUAL)
            routing.pluginProxyUrl(PACKAGE).set("socks5://127.0.0.1:10808")
            val backend = MemoryCredentials()
            val profile = initDesktopDIForTest(
                appDir = directory,
                preferenceStore = preferences.store,
                credentialBackendFactory = { backend },
                builtInSources = emptyList(),
            )
            try {
                val manager = Injekt.get<DesktopExtensionManager>()
                manager.awaitInitialized()
                if (install) {
                    val artifact = KomiicWebsiteFixture.artifact("komiic.com").copy(
                        downloadUrl = "http://127.0.0.1:${fixture.site.port}/source-fixture.jar",
                    )
                    check(manager.installExtension(artifact) is ExtensionInstallState.Installed)
                }
                val source = manager.getSource(SOURCE_ID) as HttpSource
                check(manager.sourceSessionTrust(source).trusted)
                val helper = Injekt.get<DesktopNetworkHelper>()
                check(source.client.cookieJar === helper.clientForSource(SOURCE_ID).cookieJar)
                val proxy = source.client.proxy
                    ?: source.client.proxySelector.select(URI("https://komiic.com/")).single()
                check(proxy.type() == Proxy.Type.SOCKS && (proxy.address() as? InetSocketAddress)?.port == 10808)
                val runtime = SyncRuntime(
                    handler = Injekt.get(),
                    bootstrap = Injekt.get(),
                    creatorIndexWriter = Injekt.get(),
                    creatorRepository = Injekt.get(),
                    sourceAvailable = { Injekt.get<SourceManager>().get(it) != null },
                    secureStore = Injekt.get(),
                    preferenceStore = preferences.store,
                    productionClient = helper.client,
                    endpoints = GitHubAuthEndpoints("$api/device", "$api/token", api),
                    sourceSessionExchange = Injekt.get<AuthSourceSessionExchangePort>(),
                )
                runtime.preferences.startup.set(false)
                try {
                    block(runtime, source)
                } finally {
                    runtime.stopPanel()
                }
            } finally {
                profile.closeAndJoin()
                Injekt = previous
                backend.clear()
            }
        }
    }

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

    private fun wireSession(fixture: SourceSessionCrossDeviceFixture): ByteArray =
        fixture.git.files(fixture.repository.branch).entries
            .single { it.key.startsWith(".mihon-sync/auth-v1/scopes/") }.value

    private fun cookieProof(key: ByteArray, source: HttpSource): ByteArray {
        val cookie = source.client.cookieJar.loadForRequest("https://komiic.com/".toHttpUrl())
            .single { it.name == ACCESS_COOKIE }
        return proof(key, "cookie", cookie.value)
    }

    private suspend fun accountProof(key: ByteArray, source: HttpSource): ByteArray =
        proof(key, "account", checkNotNull(KomiicWebsiteFixture.accountId(source.client)))

    private fun proof(key: ByteArray, kind: String, value: String): ByteArray =
        Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }
            .doFinal("$kind:$value".encodeToByteArray())

    private class MemoryCredentials : CredentialBackend {
        private val secrets = mutableMapOf<String, CharArray>()

        @Synchronized
        override fun save(account: String, secret: CharArray) {
            secrets.put(account, secret.copyOf())?.fill(' ')
        }

        @Synchronized
        override fun load(account: String): CharArray? = secrets[account]?.copyOf()

        @Synchronized
        override fun delete(account: String) {
            secrets.remove(account)?.fill(' ')
        }

        @Synchronized
        fun clear() {
            secrets.values.forEach { it.fill(' ') }
            secrets.clear()
        }
    }

    private companion object {
        const val PACKAGE = "eu.kanade.tachiyomi.extension.zh.komiic"
        const val SOURCE_ID = 792_932_060_924_485_302L
        const val ACCESS_COOKIE = "komiic-access-token"
        const val SPACE_ID = "komiic-real-account-fixture"
        const val SPACE_PASSWORD = "komiic-fixture-password"
    }
}
