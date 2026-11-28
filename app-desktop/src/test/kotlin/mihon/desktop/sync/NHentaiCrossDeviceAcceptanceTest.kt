package mihon.desktop.sync

import eu.kanade.tachiyomi.source.online.HttpSource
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
import mihon.data.sync.session.AuthSessionStore
import mihon.data.sync.session.AuthSourceSessionExchangePort
import mihon.data.sync.session.CopyMangaWebsiteSessionHttp
import mihon.data.sync.transport.GitHubSyncTransport
import mihon.desktop.di.initDesktopDIForTest
import mihon.desktop.extension.DesktopExtensionManager
import mihon.desktop.extension.IsolatedDesktopPreferenceStore
import mihon.desktop.extension.Sb07LoopbackTransport
import mihon.desktop.extension.Sb07RealExtensionFixture
import mihon.desktop.platform.CredentialBackend
import mihon.desktop.platform.DesktopNetworkHelper
import mihon.domain.extension.model.ExtensionArtifact
import mihon.domain.extension.model.ExtensionSourceDescriptor
import mihon.domain.extension.model.RepositoryIdentity
import mihon.domain.extension.service.ExtensionInstallState
import mihon.domain.sync.auth.GitHubAccessToken
import mihon.domain.sync.auth.GitHubAuthEndpoints
import mihon.domain.sync.runtime.SyncRunStatus
import mihon.domain.sync.runtime.SyncTrigger
import mihon.domain.sync.transport.SyncInitializationResult
import mihon.domain.sync.session.CopyMangaWebsiteSession
import mihon.domain.sync.session.SourceSessionCookieContracts
import mihon.domain.sync.session.SourceSessionLogoutContracts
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
import java.util.concurrent.ConcurrentHashMap

@Isolated
@Tag("real-source-account")
class NHentaiCrossDeviceAcceptanceTest {
    @Test
    fun `exchange and revoke the signed four-language browser session`(@TempDir root: File) = runBlocking<Unit> {
        exchangeAndRevoke(root, NHENTAI)
    }

    @Test
    fun `exchange and revoke the signed zerobyw remembered login`(@TempDir root: File) = runBlocking<Unit> {
        exchangeAndRevoke(root, ZEROBYW)
    }

    @Test
    fun `exchange and revoke the signed CopyManga website session`(@TempDir root: File) = runBlocking<Unit> {
        exchangeAndRevoke(root, COPY_MANGA)
    }

    private suspend fun exchangeAndRevoke(root: File, source: Fixture) {
        val exchange = System.getenv(source.exchangeEnv)?.let(::File)
        assumeTrue(exchange?.isDirectory == true)
        Sb07RealExtensionFixture.isolatePreferences()
        val signals = checkNotNull(exchange)
        val jar = File(checkNotNull(System.getenv(source.jarEnv)))
        check(jar.length() == source.jarSize)
        try {
            SourceSessionCrossDeviceFixture(jar).use { fixture ->
                val api = "http://127.0.0.1:${fixture.git.server.port}"
                val url = source.origin.toHttpUrl()
                val windowsCookies = source.cookiesFor("windows")
                val androidCookies = source.cookiesFor("android")
                val localName = source.cookieNames.first()
                withWindows(root.resolve("publisher"), fixture, api, source) { runtime, network ->
                    val material = SyncSpaceCrypto.create(source.spaceId, 1, PASSWORD)
                    val transport =
                        GitHubSyncTransport(network.client, { "synthetic-token" }, api, spaceMaterial = material)
                    val result = transport.initialize(fixture.repository, source.spaceId, 1)
                    check(result is SyncInitializationResult.Initialized)
                    join(runtime, source)
                    network.cookieJar.receiveSetCookie(
                        url,
                        windowsCookies.map { (name, value) -> source.setCookie(name, value) },
                    )
                    check(runtime.coordinator.synchronize(SyncTrigger.MANUAL).status == SyncRunStatus.SUCCESS)
                }
                val first = authFiles(fixture)
                check(first.keys.count { it.startsWith(".mihon-sync/auth-v1/scopes/") } == 1)
                checkNoPlaintext(first, windowsCookies)
                signals.resolve("windows-ready.properties").writeText("gitPort=${fixture.git.server.port}\n")
                awaitAndroid(signals, "android-published")
                val updated = authFiles(fixture)
                checkNoPlaintext(updated, androidCookies)
                check(
                    first.keys != updated.keys || first.any { (path, bytes) ->
                        updated[path]?.contentEquals(bytes) != true
                    },
                )
                withWindows(root.resolve("receiver"), fixture, api, source) { runtime, network ->
                    val jar = network.cookieJar
                    check(jar.loadForRequest(url).none { it.name in source.cookieNames })
                    join(runtime, source)
                    check(runtime.coordinator.synchronize(SyncTrigger.MANUAL).status == SyncRunStatus.SUCCESS)
                    val received = jar.loadForRequest(url).filter { it.name in source.cookieNames }
                    check(received.associate { it.name to it.value } == androidCookies)
                    check(received.all {
                        it.secure == (source.domain == null) && it.hostOnly == (source.domain == null) &&
                            it.persistent && it.httpOnly == source.httpOnly
                    })
                    val local = url.newBuilder().encodedPath("/local").build()
                    jar.receiveSetCookie(url, listOf(source.setCookie(localName, "fixture-local", "/local")))
                    val alias = source.aliases.keys.last()
                    if (source == COPY_MANGA) {
                        signals.resolve("windows-received").createNewFile()
                        awaitAndroid(signals, "android-revoked")
                        check(runtime.coordinator.synchronize(SyncTrigger.MANUAL).status == SyncRunStatus.SUCCESS)
                    } else {
                        val panel = runtime.panel as SyncPanelController
                        panel.dispatch(SyncPanelAction.RevokeSourceSessionAcrossDevices(alias))
                    }
                    val port = checkNotNull(runtime.authSourceSessionPort)
                    withTimeout(10_000) {
                        port.scopeStates.first { it[alias]?.deliveryState == AuthScopeDeliveryState.REVOKED }
                    }
                    check(jar.loadForRequest(url).none { it.name in source.cookieNames })
                    check(jar.loadForRequest(local).single { it.name == localName }.value == "fixture-local")
                }
                check(authFiles(fixture).keys.any { it.startsWith(".mihon-sync/auth-v1/scopes/") })
                if (source != COPY_MANGA) {
                    signals.resolve("windows-revoked").createNewFile()
                    awaitAndroid(signals, "android-revoked")
                }
            }
        } finally {
            signals.resolve("windows-finished").createNewFile()
        }
    }

    private fun authFiles(fixture: SourceSessionCrossDeviceFixture) =
        fixture.git.files(fixture.repository.branch).filterKeys { it.startsWith(".mihon-sync/auth-v1/") }

    private fun checkNoPlaintext(files: Map<String, ByteArray>, cookies: Map<String, String>) {
        check(files.values.none { bytes -> cookies.values.any(bytes.decodeToString()::contains) })
    }

    private suspend fun awaitAndroid(signals: File, marker: String) = withTimeout(120_000) {
        while (!signals.resolve(marker).isFile) {
            check(!signals.resolve("android-failed").exists()) { "Android failed before $marker" }
            delay(100)
        }
    }

    private suspend fun withWindows(
        directory: File,
        fixture: SourceSessionCrossDeviceFixture,
        api: String,
        source: Fixture,
        block: suspend (SyncRuntime, DesktopNetworkHelper) -> Unit,
    ) {
        val previous = Injekt
        val secrets = ConcurrentHashMap<String, CharArray>()
        IsolatedDesktopPreferenceStore.create().use { preferences ->
            val profile = initDesktopDIForTest(
                appDir = directory,
                preferenceStore = preferences.store,
                credentialBackendFactory = {
                    object : CredentialBackend {
                        override fun save(account: String, secret: CharArray) {
                            secrets.put(account, secret.copyOf())?.fill(' ')
                        }

                        override fun load(account: String) = secrets[account]?.copyOf()

                        override fun delete(account: String) {
                            secrets.remove(account)?.fill(' ')
                        }
                    }
                },
                builtInSources = emptyList(),
            )
            var siteRoute: Sb07LoopbackTransport? = null
            try {
                val manager = Injekt.get<DesktopExtensionManager>()
                manager.awaitInitialized()
                val site = "http://127.0.0.1:${fixture.site.port}"
                val artifact = ExtensionArtifact(
                    name = source.name,
                    packageName = source.packageName,
                    versionName = source.versionName,
                    versionCode = source.versionCode,
                    language = source.aliases.values.first(),
                    isNsfw = true,
                    sources = source.aliases.map { (id, language) ->
                        ExtensionSourceDescriptor(id, language, source.name, source.origin)
                    },
                    repository = RepositoryIdentity(site, "Isolated signature fixture", source.signer),
                    downloadUrl = "$site/source-fixture.jar",
                    iconUrl = "",
                    declaredSha256 = source.jarSha256,
                )
                val installed = manager.installExtension(artifact)
                check(installed is ExtensionInstallState.Installed) {
                    "Extension install: ${installed.javaClass.simpleName}"
                }
                check(
                    source.aliases.keys.all { id ->
                        manager.sourceSessionTrust(manager.getSource(id) as HttpSource).trusted
                    },
                )
                val network = Injekt.get<DesktopNetworkHelper>()
                val port = if (source == COPY_MANGA) {
                    val route = Sb07LoopbackTransport(setOf("www.copy4000.com")) { request ->
                        val expected = listOf("windows", "android").map {
                            "Token ${COPY_MANGA.cookiesFor(it).getValue("token")}"
                        }
                        if (request.method == "GET" && request.path == CopyMangaWebsiteSession.IDENTITY_PATH &&
                            request.headers["Cookie"] == null && request.headers["Authorization"] in expected
                        ) {
                            Sb07LoopbackTransport.Response(
                                body = """{"code":200,"results":{"user_id":"42"}}""",
                            )
                        } else {
                            Sb07LoopbackTransport.Response(401)
                        }
                    }
                    siteRoute = route
                    val websiteClient = route.client(network.client)
                    val adapter = DesktopSourceSessionPlatformAdapter(
                        network.cookieJar,
                        { Injekt.get<SourceManager>().getOnlineSources() },
                        manager::sourceSessionTrust,
                        contracts = SourceSessionCookieContracts.production(),
                        registrationRevision = manager::sourceSessionCatalogRevision,
                        logoutContracts = SourceSessionLogoutContracts.production(),
                        copyMangaWebsite = CopyMangaWebsiteSessionHttp { websiteClient },
                    )
                    AuthSourceSessionExchangePort(Injekt.get<AuthSessionStore>(), adapter)
                } else {
                    Injekt.get<AuthSourceSessionExchangePort>()
                }
                val candidates = port.candidates(source.spaceId, 1).filter {
                    it.scope.source.sourceId in source.aliases
                }
                check(candidates.size == source.aliases.size && candidates.all { it.adapterSupported })
                check(candidates.map(port::canonicalScopeKey).toSet().size == 1)
                val runtime = SyncRuntime(
                    handler = Injekt.get(),
                    bootstrap = Injekt.get(),
                    creatorIndexWriter = Injekt.get(),
                    creatorRepository = Injekt.get(),
                    sourceAvailable = { Injekt.get<SourceManager>().get(it) != null },
                    secureStore = Injekt.get(),
                    preferenceStore = preferences.store,
                    productionClient = network.client,
                    endpoints = GitHubAuthEndpoints("$api/device", "$api/token", api),
                    sourceSessionExchange = port,
                )
                runtime.preferences.startup.set(false)
                try {
                    block(runtime, network)
                } finally {
                    runtime.stopPanel()
                }
            } finally {
                siteRoute?.close()
                profile.closeAndJoin()
                Injekt = previous
                secrets.values.forEach { it.fill(' ') }
            }
        }
    }

    private suspend fun join(runtime: SyncRuntime, source: Fixture) {
        runtime.credentials.replace(
            null,
            GitHubAccessToken("synthetic-token", null, "bearer", emptySet(), null, null),
        )
        val panel = runtime.panel as SyncPanelController
        panel.dispatch(SyncPanelAction.Open)
        panel.dispatch(SyncPanelAction.BeginSetup)
        withTimeout(15_000) {
            panel.state.first { it.setupStep == SyncSetupStep.UNLOCK && !it.setupBusy }
        }
        panel.dispatch(SyncPanelAction.SubmitPassword(PASSWORD))
        withTimeout(20_000) { panel.state.first { it.setupStep == SyncSetupStep.COMPLETE } }
        check(runtime.connection()?.spaceId == source.spaceId)
    }

    private data class Fixture(
        val name: String,
        val exchangeEnv: String,
        val jarEnv: String,
        val jarSize: Long,
        val jarSha256: String,
        val packageName: String,
        val versionName: String,
        val versionCode: Long,
        val signer: String,
        val origin: String,
        val spaceId: String,
        val aliases: Map<Long, String>,
        val cookieNames: List<String>,
        val httpOnly: Boolean,
        val domain: String? = null,
    ) {
        fun cookiesFor(actor: String) = cookieNames.withIndex().associate { (index, name) ->
            name to "fixture-$actor-$index"
        }

        fun setCookie(name: String, value: String, path: String = "/"): String {
            val httpOnlyAttribute = if (httpOnly) "; HttpOnly" else ""
            val attributes = domain?.let { "Domain=$it" } ?: "Secure$httpOnlyAttribute"
            return "$name=$value; $attributes; Path=$path; SameSite=Lax; Max-Age=3600"
        }
    }

    private companion object {
        const val PASSWORD = "nhentai-browser-fixture-password"
        val COPY_MANGA = Fixture(
            name = "CopyManga",
            exchangeEnv = "MIHON_COPY_MANGA_EXCHANGE_DIR",
            jarEnv = "MIHON_COPY_MANGA_APK",
            jarSize = 461211L,
            jarSha256 = "b05df0a61a305cf7025c99a277767d192a253437c34f7b0f69a58527c67cf298",
            packageName = CopyMangaWebsiteSession.source.ownerPackage,
            versionName = "1.6.87",
            versionCode = 87L,
            signer = CopyMangaWebsiteSession.source.signerSha256,
            origin = "https://www.copy4000.com",
            spaceId = "copymanga-browser-session-fixture",
            aliases = mapOf(CopyMangaWebsiteSession.source.sourceId to "zh"),
            cookieNames = listOf("token"),
            httpOnly = false,
            domain = "copy4000.com",
        )
        val NHENTAI = Fixture(
            name = "NHentai",
            exchangeEnv = "MIHON_NHENTAI_EXCHANGE_DIR",
            jarEnv = "MIHON_NHENTAI_JAR",
            jarSize = 126_101L,
            jarSha256 = "2360a7477e7a4fcfdf42a9984bd99a29d454c5a281c0d8e404dbab296081bc5a",
            packageName = "eu.kanade.tachiyomi.extension.all.nhentai",
            versionName = "1.6.1",
            versionCode = 106001L,
            signer = "a5e2027162d4b7294d54fd069af923eee4078cc097765d3a0d84a747d3a8356e",
            origin = "https://nhentai.net",
            spaceId = "nhentai-browser-session-fixture",
            aliases = linkedMapOf(
                7_309_872_737_163_460_316L to "all",
                3_122_156_392_225_024_195L to "en",
                4_726_175_775_739_752_699L to "ja",
                2_203_215_402_871_965_477L to "zh",
            ),
            cookieNames = listOf("access_token"),
            httpOnly = false,
        )
        val ZEROBYW = Fixture(
            name = "Zerobyw",
            exchangeEnv = "MIHON_ZEROBYW_EXCHANGE_DIR",
            jarEnv = "MIHON_ZEROBYW_JAR",
            jarSize = 118_517L,
            jarSha256 = "870e8c03e3f8b4609d1212ee46e46a07c2266cbfbe5e4c474c48c5821407760d",
            packageName = "eu.kanade.tachiyomi.extension.zh.zerobyw",
            versionName = "1.6.2",
            versionCode = 106002L,
            signer = "9add655a78e96c4ec7a53ef89dccb557cb5d767489fac5e785d671a5a75d4da2",
            origin = "https://www.zerobyw33.com",
            spaceId = "zerobyw-browser-session-fixture",
            aliases = mapOf(8_743_284_448_117_690_086L to "zh"),
            cookieNames = listOf("W6vj_2132_auth", "W6vj_2132_saltkey"),
            httpOnly = true,
        )
    }
}
