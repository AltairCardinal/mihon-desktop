package mihon.desktop.sync

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.window.launchApplication
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mihon.data.sync.crypto.SyncSpaceCrypto
import mihon.data.sync.runtime.SyncPanelAction
import mihon.data.sync.runtime.SyncPanelController
import mihon.data.sync.runtime.SyncRuntime
import mihon.data.sync.runtime.SyncSetupStep
import mihon.data.sync.session.AuthScopeDeliveryState
import mihon.data.sync.session.AuthSourceSessionExchangePort
import mihon.data.sync.session.CreativeComicAccessContract
import mihon.data.sync.session.CreativeComicAccountProof
import mihon.data.sync.transport.GitHubSyncTransport
import mihon.desktop.DesktopUiDependencies
import mihon.desktop.LocalDesktopUiDependencies
import mihon.desktop.di.initDesktopDIForTest
import mihon.desktop.extension.CreativeComicBrowserStorage
import mihon.desktop.extension.DesktopExtensionManager
import mihon.desktop.extension.IsolatedDesktopPreferenceStore
import mihon.desktop.extension.Sb07RealExtensionFixture
import mihon.desktop.extension.resolveSourceImageResponse
import mihon.desktop.platform.CredentialBackend
import mihon.desktop.platform.DesktopNetworkHelper
import mihon.desktop.platform.browser.DesktopSourceBrowserController
import mihon.desktop.platform.browser.DesktopSourceBrowserSession
import mihon.desktop.reader.SourcePageFetcher
import mihon.desktop.settings.DesktopAppPreferences
import mihon.desktop.settings.GlobalNetworkMode
import mihon.desktop.settings.PluginNetworkMode
import mihon.desktop.ui.browse.SourceBrowserEntryPort
import mihon.desktop.ui.browser.DesktopSourceBrowserRuntimeHost
import mihon.domain.extension.model.ExtensionArtifact
import mihon.domain.extension.model.ExtensionSourceDescriptor
import mihon.domain.extension.model.RepositoryIdentity
import mihon.domain.extension.service.ExtensionInstallState
import mihon.domain.sync.auth.GitHubAccessToken
import mihon.domain.sync.auth.GitHubAuthEndpoints
import mihon.domain.sync.runtime.SyncRunStatus
import mihon.domain.sync.runtime.SyncTrigger
import mihon.domain.sync.security.SyncSecureStore
import mihon.domain.sync.transport.SyncInitializationResult
import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.Isolated
import tachiyomi.domain.source.service.SourceManager
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

@Isolated
@Tag("real-source-account")
@EnabledOnOs(OS.WINDOWS)
class CreativeComicLiveSessionPairTest {
    @Test
    @Tag("native-window")
    @Tag("source-browser-visible-fixture")
    fun `native website login returns through production sync to empty Android`(
        @TempDir root: File,
    ) = runBlocking<Unit> {
        val handoff = System.getenv("MIHON_CCC_NATIVE_EXCHANGE_DIR")?.let(::File)
        assumeTrue(handoff?.isDirectory == true)
        checkNotNull(handoff)
        Sb07RealExtensionFixture.isolatePreferences()
        val jar = Sb07RealExtensionFixture.artifact("creativecomic")
        val key = ByteArray(32).also(SecureRandom()::nextBytes)
        var phase = "windows-native-login"
        try {
            SourceSessionCrossDeviceFixture(jar).use { fixture ->
                val api = "http://127.0.0.1:${fixture.git.server.port}"
                MemoryCredentials().use { credentials ->
                    withProfile(
                        root.resolve("native-sender"),
                        credentials,
                        fixture,
                        api,
                        jar,
                        nativeBrowser = true,
                    ) { profile ->
                        val material = SyncSpaceCrypto.create(SPACE, 1, PASSWORD)
                        check(
                            GitHubSyncTransport(profile.network.client, {
                                FIXTURE_TOKEN
                            }, api, spaceMaterial = material)
                                .initialize(fixture.repository, SPACE, 1) is SyncInitializationResult.Initialized,
                        )
                        join(profile.runtime)
                        val original = profile.source()
                        check(profile.token() == null && fixture.sessionWires().isEmpty())
                        awaitNativeReturn(original, handoff)
                        check(profile.source() !== original)
                        val token = checkNotNull(profile.token())
                        val verified =
                            CreativeComicAccountProof().verify(profile.network.clientForSource(original.id), token)
                                as? CreativeComicAccountProof.Result.Verified ?: error("CCC account proof failed")
                        val first = proof(key, "token", token)
                        val uid = proof(key, "account", verified.accountId)
                        profile.proveAndRead(key, first, uid)
                        phase = "windows-publish"
                        syncUntil(profile.runtime) { fixture.sessionWires().isNotEmpty() }
                        check(fixture.sessionWires().single().size > 0)
                        handoff.resolve("account-proof.bin").writeBytes(key + uid + first)
                        handoff.resolve("windows-ready.properties").writeText("gitPort=${fixture.git.server.port}\n")
                        phase = "android-receive-and-reopen"
                        await(handoff, "android-received")
                        await(handoff, "android-reopened")
                        println(
                            "CCC_NATIVE_PAIR windowsNativeReturned=true windowsPublished=true androidBlankReceived=true androidReopened=true",
                        )
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            println("CCC_NATIVE_PAIR interruptedPhase=$phase")
            handoff.resolve("windows-failed").createNewFile()
            throw cancelled
        } catch (error: Exception) {
            println("CCC_NATIVE_PAIR failedPhase=$phase exceptionType=${error.javaClass.simpleName}")
            error.stackTrace.firstOrNull()?.let { println("CCC_NATIVE_PAIR frame=${it.className}:${it.lineNumber}") }
            handoff.resolve("windows-failed").createNewFile()
            error("CCC native pair failed during $phase")
        } finally {
            key.fill(0)
            handoff.resolve("account-proof.bin").delete()
        }
    }

    private suspend fun awaitNativeReturn(source: HttpSource, handoff: File) = coroutineScope {
        val controller = Injekt.get<DesktopSourceBrowserController>()
        val ui = DesktopUiDependencies.fromInjekt()
        val browser = launchApplication {
            CompositionLocalProvider(LocalDesktopUiDependencies provides ui) {
                DesktopSourceBrowserRuntimeHost(controller, Injekt.get(), ui.securityPreferences, ui.appPreferences)
            }
        }
        try {
            Injekt.get<SourceBrowserEntryPort>().open(source.id, source, "$WEBSITE/zh/login").getOrThrow()
            val session = checkNotNull(controller.activeSession.value)
            val ready = withTimeout(45_000) {
                session.state.first { it.phase != DesktopSourceBrowserSession.Phase.Opening }
            }
            println("CCC_NATIVE_PAIR browserPhase=${ready.phase} openReason=${ready.openReason}")
            check(ready.phase == DesktopSourceBrowserSession.Phase.Ready) { "Native CCC browser failed: $ready" }
            handoff.resolve("windows-native-browser-ready").writeText("pid=${ProcessHandle.current().pid()}\n")
            val returned = withTimeout(900_000) {
                session.state.first {
                    it.phase == DesktopSourceBrowserSession.Phase.Closed ||
                        it.phase == DesktopSourceBrowserSession.Phase.Failed ||
                        it.phase == DesktopSourceBrowserSession.Phase.CleanupPending
                }
            }
            println("CCC_NATIVE_PAIR browserPhase=${returned.phase} feedback=${controller.feedback.value}")
            check(returned.phase == DesktopSourceBrowserSession.Phase.Closed && controller.feedback.value == null) {
                "Native CCC return failed: ${returned.phase} / ${controller.feedback.value}"
            }
        } finally {
            controller.closeAndJoin()
            browser.cancel()
        }
    }

    @Test
    fun `short lived signed CCC session returns through both production peers`(
        @TempDir root: File,
    ) = runBlocking<Unit> {
        val exchange = System.getenv("MIHON_CCC_EXCHANGE_DIR")?.let(::File)
        assumeTrue(exchange?.isDirectory == true)
        val handoff = checkNotNull(exchange)
        val token = checkNotNull(System.getenv("MIHON_CCC_LIVE_ACCESS_TOKEN"))
        val account = checkNotNull(System.getenv("MIHON_CCC_LIVE_ACCOUNT"))
        Sb07RealExtensionFixture.isolatePreferences()
        val jar = Sb07RealExtensionFixture.artifact("creativecomic")
        val key = ByteArray(32).also(SecureRandom()::nextBytes)
        val first = proof(key, "token", token)
        val uid = proof(key, "account", account)
        var phase = "windows-publish"
        try {
            SourceSessionCrossDeviceFixture(jar).use { fixture ->
                val api = "http://127.0.0.1:${fixture.git.server.port}"
                MemoryCredentials().use { credentials ->
                    withProfile(root.resolve("sender"), credentials, fixture, api, jar, seed = token) { profile ->
                        val material = SyncSpaceCrypto.create(SPACE, 1, PASSWORD)
                        check(
                            GitHubSyncTransport(profile.network.client, {
                                FIXTURE_TOKEN
                            }, api, spaceMaterial = material)
                                .initialize(fixture.repository, SPACE, 1) is SyncInitializationResult.Initialized,
                        )
                        join(profile.runtime)
                        profile.proveAndRead(key, first, uid)
                        syncUntil(profile.runtime) { fixture.sessionWires().isNotEmpty() }
                    }
                }
                val initialWire = fixture.sessionWires().single().copyOf()
                handoff.resolve("account-proof.bin").writeBytes(key + uid + first)
                handoff.resolve("windows-ready.properties").writeText("gitPort=${fixture.git.server.port}\n")
                phase = "android-receive-and-publish"
                await(handoff, "android-published")
                check(fixture.sessionWires().any { !it.contentEquals(initialWire) })
                val second = handoff.resolve("android-token-proof.bin").readBytes()
                check(second.size == 32 && !MessageDigest.isEqual(first, second))
                phase = "empty-windows-receives-android"
                MemoryCredentials().use { credentials ->
                    val receiver = root.resolve("receiver")
                    withProfile(receiver, credentials, fixture, api, jar) { profile ->
                        check(profile.token() == null)
                        val original = profile.source()
                        val neighbor = profile.saveNeighbor()
                        join(profile.runtime)
                        syncUntil(profile.runtime) { profile.token() != null }
                        check(profile.source() !== original)
                        profile.proveAndRead(key, second, uid)
                        profile.checkNeighbor(neighbor)
                    }
                    phase = "reopened-windows-receives-and-revokes"
                    withProfile(receiver, credentials, fixture, api, jar, install = false) { profile ->
                        profile.proveAndRead(key, second, uid)
                        val neighbor = profile.saveNeighbor()
                        join(profile.runtime)
                        val original = profile.source()
                        (profile.runtime.panel as SyncPanelController)
                            .dispatch(
                                SyncPanelAction.RevokeSourceSessionAcrossDevices(CreativeComicAccessContract.SOURCE_ID),
                            )
                        withTimeout(20_000) {
                            profile.port.scopeStates.first {
                                it[CreativeComicAccessContract.SOURCE_ID]?.deliveryState ==
                                    AuthScopeDeliveryState.REVOKED
                            }
                        }
                        check(profile.token() == null && profile.source() !== original)
                        profile.checkNeighbor(neighbor)
                    }
                }
                handoff.resolve("windows-revoked").createNewFile()
                phase = "android-receives-revoke"
                await(handoff, "android-revoked")
                println(
                    "CCC_PAIR windowsPublished=true androidPublished=true bothOriginalImages=true revokeApplied=true",
                )
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            println("CCC_PAIR failedPhase=$phase exceptionType=${error.javaClass.simpleName}")
            for (frame in error.stackTrace.take(5)) {
                println("CCC_PAIR failureFrame=${frame.className}.${frame.methodName}:${frame.lineNumber}")
            }
            error("CCC paired verification failed during $phase")
        } finally {
            key.fill(0)
            handoff.resolve("account-proof.bin").delete()
            handoff.resolve("android-token-proof.bin").delete()
        }
    }

    private suspend fun withProfile(
        directory: File,
        credentials: MemoryCredentials,
        fixture: SourceSessionCrossDeviceFixture,
        api: String,
        jar: File,
        install: Boolean = true,
        seed: String? = null,
        nativeBrowser: Boolean = false,
        action: suspend (Profile) -> Unit,
    ) {
        val previous = Injekt
        IsolatedDesktopPreferenceStore.create().use { preferences ->
            val routing = DesktopAppPreferences(preferences.store)
            routing.globalNetworkMode.set(GlobalNetworkMode.DIRECT)
            routing.pluginNetworkMode(CreativeComicAccessContract.PACKAGE).set(PluginNetworkMode.MANUAL)
            val proxyScheme = if (nativeBrowser) "http" else "socks5"
            routing.pluginProxyUrl(CreativeComicAccessContract.PACKAGE).set("$proxyScheme://127.0.0.1:10808")
            val profile = initDesktopDIForTest(
                directory,
                preferences.store,
                credentialBackendFactory = { credentials },
                builtInSources = emptyList(),
            )
            try {
                val store = Injekt.get<SyncSecureStore>()
                if (seed != null) check(store.compareAndSet(CreativeComicBrowserStorage.RECORD_KEY, null, seed))
                val manager = Injekt.get<DesktopExtensionManager>()
                manager.awaitInitialized()
                if (install) check(manager.installExtension(artifact(fixture, jar)) is ExtensionInstallState.Installed)
                val network = Injekt.get<DesktopNetworkHelper>()
                val port = Injekt.get<AuthSourceSessionExchangePort>()
                val runtime = SyncRuntime(
                    handler = Injekt.get(),
                    bootstrap = Injekt.get(),
                    creatorIndexWriter = Injekt.get(),
                    creatorRepository = Injekt.get(),
                    sourceAvailable = { Injekt.get<SourceManager>().get(it) != null },
                    secureStore = store,
                    preferenceStore = preferences.store,
                    productionClient = network.client,
                    endpoints = GitHubAuthEndpoints("$api/device", "$api/token", api),
                    sourceSessionExchange = port,
                )
                runtime.preferences.startup.set(false)
                try {
                    action(Profile(runtime, port, manager, store, network))
                } finally {
                    runtime.stopPanel()
                }
            } finally {
                profile.closeAndJoin()
                Injekt = previous
            }
        }
    }

    private class Profile(
        val runtime: SyncRuntime,
        val port: AuthSourceSessionExchangePort,
        val manager: DesktopExtensionManager,
        val store: SyncSecureStore,
        val network: DesktopNetworkHelper,
    ) {
        fun source() = (manager.getSource(CreativeComicAccessContract.SOURCE_ID) as HttpSource).also {
            check(manager.sourceSessionTrust(it).trusted)
        }

        suspend fun token() = store.read(CreativeComicBrowserStorage.RECORD_KEY)

        suspend fun proveAndRead(key: ByteArray, expectedToken: ByteArray, uid: ByteArray) {
            val token = checkNotNull(token())
            val source = source()
            val verified = CreativeComicAccountProof().verify(network.clientForSource(source.id), token)
                as? CreativeComicAccountProof.Result.Verified ?: error("CCC account proof failed")
            check(MessageDigest.isEqual(expectedToken, proof(key, "token", token)))
            check(MessageDigest.isEqual(uid, proof(key, "account", verified.accountId)))
            val manga = SManga.create().apply { url = "137" }
            val chapter = source.getMangaUpdate(manga, emptyList(), fetchDetails = true, fetchChapters = true)
                .chapters.single { it.url == "591" }
            val page = source.getPageList(chapter).first()
            if (page.imageUrl.isNullOrBlank()) {
                page.imageUrl =
                    SourcePageFetcher(source, source.client).resolveImageUrl(page)
            }
            checkNotNull(resolveSourceImageResponse(source, page)).use { response ->
                check(response.isSuccessful && response.body.contentType()?.type == "image")
                check(response.body.source().readByteArray(16).size == 16)
            }
        }

        fun saveNeighbor(): Cookie {
            val cookie = Cookie.Builder().name("ccc-neighbor").value("kept-local")
                .hostOnlyDomain(neighborUrl.host).path("/local").secure()
                .expiresAt(System.currentTimeMillis() + 3_600_000).build()
            network.cookieJar.saveFromResponse(neighborUrl, listOf(cookie))
            return cookie
        }

        fun checkNeighbor(expected: Cookie) {
            check(network.cookieJar.loadForRequest(neighborUrl).contains(expected))
        }
    }

    private suspend fun join(runtime: SyncRuntime) {
        if (runtime.connection()?.spaceId == SPACE) return
        runtime.credentials.replace(null, GitHubAccessToken(FIXTURE_TOKEN, null, "bearer", emptySet(), null, null))
        val panel = runtime.panel as SyncPanelController
        panel.dispatch(SyncPanelAction.Open)
        panel.dispatch(SyncPanelAction.BeginSetup)
        withTimeout(15_000) { panel.state.first { it.setupStep == SyncSetupStep.UNLOCK && !it.setupBusy } }
        panel.dispatch(SyncPanelAction.SubmitPassword(PASSWORD))
        withTimeout(20_000) { panel.state.first { it.setupStep == SyncSetupStep.COMPLETE } }
        check(runtime.connection()?.spaceId == SPACE)
    }

    private suspend fun syncUntil(runtime: SyncRuntime, done: suspend () -> Boolean) {
        repeat(3) {
            check(runtime.coordinator.synchronize(SyncTrigger.MANUAL).status == SyncRunStatus.SUCCESS)
            if (done()) return
        }
        check(done()) { "CCC sync did not complete" }
    }

    private suspend fun await(directory: File, signal: String) = withTimeout(240_000) {
        while (!directory.resolve(signal).isFile) {
            check(!directory.resolve("android-failure").isFile)
            delay(250)
        }
    }

    private fun SourceSessionCrossDeviceFixture.sessionWires() = git.files(repository.branch).entries
        .filter { it.key.startsWith(".mihon-sync/auth-v1/scopes/") }.map { it.value }

    private fun artifact(fixture: SourceSessionCrossDeviceFixture, jar: File) = ExtensionArtifact(
        name = "CCC",
        packageName = CreativeComicAccessContract.PACKAGE,
        versionCode = CreativeComicAccessContract.VERSION_CODE,
        versionName = "1.6.4",
        language = "zh",
        isNsfw = false,
        sources = listOf(ExtensionSourceDescriptor(CreativeComicAccessContract.SOURCE_ID, "zh", "CCC", WEBSITE)),
        repository = RepositoryIdentity("https://fixture.invalid/repo", "CCC", CreativeComicAccessContract.SIGNER),
        downloadUrl = "http://127.0.0.1:${fixture.site.port}/source-fixture.jar",
        iconUrl = "",
        declaredSha256 = MessageDigest.getInstance("SHA-256").digest(jar.readBytes())
            .joinToString("") { "%02x".format(it) },
    )

    private class MemoryCredentials : CredentialBackend, AutoCloseable {
        private val values = mutableMapOf<String, CharArray>()

        @Synchronized
        override fun save(account: String, secret: CharArray) {
            values.put(account, secret.copyOf())?.fill(' ')
        }

        @Synchronized
        override fun load(account: String): CharArray? = values[account]?.copyOf()

        @Synchronized
        override fun delete(account: String) {
            values.remove(account)?.fill(' ')
        }

        @Synchronized
        override fun close() {
            values.values.forEach { it.fill(' ') }
            values.clear()
        }
    }

    private companion object {
        const val WEBSITE = "https://www.creative-comic.tw"
        const val SPACE = "ccc-real-account-fixture"
        const val PASSWORD = "ccc-fixture-password"
        const val FIXTURE_TOKEN = "synthetic-token"
        val neighborUrl = "$WEBSITE/local/index".toHttpUrl()

        fun proof(key: ByteArray, kind: String, value: String): ByteArray =
            Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }
                .doFinal("$kind:$value".encodeToByteArray())
    }
}
