package eu.kanade.tachiyomi.data.sync

import android.content.Context
import android.webkit.CookieManager
import androidx.test.platform.app.InstrumentationRegistry
import eu.kanade.domain.extension.interactor.TrustExtension
import eu.kanade.tachiyomi.extension.ExtensionManager
import eu.kanade.tachiyomi.extension.util.ExtensionLoader
import eu.kanade.tachiyomi.network.AndroidCookieSessionStatus
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.network.SessionCookie
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import mihon.data.sync.runtime.SyncPanelAction
import mihon.data.sync.runtime.SyncPanelController
import mihon.data.sync.runtime.SyncRuntime
import mihon.data.sync.runtime.SyncSetupStep
import mihon.data.sync.runtime.enqueueSourceLogout
import mihon.data.sync.runtime.prepareSourceLogout
import mihon.data.sync.runtime.sourceLogoutStillAllowed
import mihon.data.sync.session.AuthSourceSessionExchangePort
import mihon.data.sync.session.SourceLogoutEnqueueResult
import mihon.data.sync.session.SourceSessionPlatformAdapter
import mihon.domain.sync.auth.GitHubAccessToken
import mihon.domain.sync.auth.GitHubAuthEndpoints
import mihon.domain.sync.runtime.SyncRunStatus
import mihon.domain.sync.runtime.SyncTrigger
import mihon.domain.sync.session.CopyMangaWebsiteSession
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.RecordedRequest
import org.junit.Assume.assumeTrue
import org.junit.Test
import tachiyomi.domain.source.service.SourceManager
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.security.MessageDigest
import kotlin.coroutines.resume

class AndroidNHentaiCrossDeviceAcceptanceTest {
    @Test
    fun receiveWindowsInAnEmptyProfileThenPublishAndroid(): Unit = runBlocking {
        withAndroid(install = true) { runtime, source ->
            source.anonymousCookie?.let { name ->
                source.setCookie(name, "fixture-guest")
                check(nativeCookies(source.origin)[name] == "fixture-guest")
            }
            check(capture(source).isEmpty())
            runtime.credentials.replace(
                null,
                GitHubAccessToken("synthetic-token", null, "bearer", emptySet(), null, null),
            )
            val panel = runtime.panel as SyncPanelController
            panel.dispatch(SyncPanelAction.Open)
            panel.dispatch(SyncPanelAction.BeginSetup)
            withTimeout(15_000) { panel.state.first { it.setupStep == SyncSetupStep.UNLOCK && !it.setupBusy } }
            panel.dispatch(SyncPanelAction.SubmitPassword(PASSWORD))
            withTimeout(20_000) { panel.state.first { it.setupStep == SyncSetupStep.COMPLETE } }
            check(runtime.connection()?.spaceId == source.spaceId)
            check(runtime.coordinator.synchronize(SyncTrigger.MANUAL).status == SyncRunStatus.SUCCESS)
            checkCapture(source, "windows")
            source.cookiesFor("android").forEach { (name, value) -> source.setCookie(name, value) }
            source.setCookie(source.cookieNames.first(), "fixture-local", "/local")
            source.setCookie(source.unmanagedCookie, "fixture-remainder")
            checkCapture(source, "android")
            check(runtime.coordinator.synchronize(SyncTrigger.MANUAL).status == SyncRunStatus.SUCCESS)
        }
    }

    @Test
    fun receiveExplicitWindowsRevokeAndPreserveOtherCookies(): Unit = runBlocking {
        withAndroid(install = false) { runtime, source ->
            check(runtime.connection()?.spaceId == source.spaceId)
            runtime.resumeIfNeeded()
            checkCapture(source, "android")
            check(runtime.coordinator.synchronize(SyncTrigger.MANUAL).status == SyncRunStatus.SUCCESS)
            check(capture(source).isEmpty())
            check(nativeCookies(source.origin).keys.none { it in source.cookieNames })
            val cookies = nativeCookies("${source.origin}/local")
            check(cookies[source.cookieNames.first()] == "fixture-local")
            check(cookies[source.unmanagedCookie] == "fixture-remainder")
        }
    }

    @Test
    fun revokeCopyMangaFromAndroid(): Unit = runBlocking {
        withAndroid(install = false) { runtime, source ->
            check(source == COPY_MANGA)
            runtime.resumeIfNeeded()
            checkCapture(source, "android")
            val adapter = Injekt.get<SourceSessionPlatformAdapter>() as AndroidSourceSessionPlatformAdapter
            val candidate = adapter.candidates(source.spaceId, 1).single {
                it.scope.source.sourceId == source.captureId
            }
            val ticket = checkNotNull(runtime.prepareSourceLogout(candidate, currentCoroutineContext().job))
            val result = adapter.executeLogout(candidate, ticket) {
                runtime.sourceLogoutStillAllowed(candidate, ticket)
            }
            check(result is AndroidSourceLogoutResult.Verified)
            check(runtime.enqueueSourceLogout(candidate, result.proof) is SourceLogoutEnqueueResult.Queued)
            check(runtime.coordinator.synchronize(SyncTrigger.MANUAL).status == SyncRunStatus.SUCCESS)
            check(capture(source).isEmpty())
            check(nativeCookies(source.origin)[source.unmanagedCookie] == "fixture-remainder")
        }
    }

    private fun nativeCookies(url: String) = CookieManager.getInstance().getCookie(url).orEmpty()
        .split("; ").filter { '=' in it }.associate { it.substringBefore('=') to it.substringAfter('=') }

    private suspend fun checkCapture(source: Fixture, actor: String) {
        val cookies = capture(source)
        check(cookies.associate { it.name to it.value } == source.cookiesFor(actor))
        check(
            cookies.all {
                it.secure == (source.domain == null) && it.hostOnly == (source.domain == null) &&
                    it.expiresAt != null && it.httpOnly == source.httpOnly
            },
        )
    }

    private suspend fun capture(source: Fixture): List<SessionCookie> {
        val adapter = Injekt.get<SourceSessionPlatformAdapter>()
        val candidates = adapter.candidates(source.spaceId, 1).filter { it.scope.source.sourceId in source.aliases }
        check(candidates.size == source.aliases.size && candidates.all { it.adapterSupported })
        check(candidates.map(adapter::canonicalScopeKey).toSet().size == 1)
        val candidate = candidates.single { it.scope.source.sourceId == source.captureId }
        return checkNotNull(adapter.capture(candidate)).cookies
    }

    private suspend fun withAndroid(install: Boolean, block: suspend (SyncRuntime, Fixture) -> Unit) {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("nhentaiPair") == "1")
        val source = when (val name = args.getString("cookiePairSource", "nhentai")) {
            "nhentai" -> NHENTAI
            "zerobyw" -> ZEROBYW
            "copymanga" -> COPY_MANGA
            else -> error("Unknown browser cookie fixture: $name")
        }
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName == "app.mihon.desktop.fork.dev")
        stopStockSyncForLiveSourcePair(context)
        val portNumber = checkNotNull(args.getString("nhentaiGitPort")).toInt()
        require(portNumber in 1024..65535)
        val api = "http://127.0.0.1:$portNumber"
        val network = Injekt.get<NetworkHelper>()
        withTimeout(15_000) { while (network.sessions.status != AndroidCookieSessionStatus.Ready) delay(25) }
        val manager = Injekt.get<ExtensionManager>()
        val sources = Injekt.get<SourceManager>()
        withTimeout(15_000) {
            manager.isInitialized.first { it }
            sources.isInitialized.first { it }
        }
        if (install) installSignedExtension(context, source)
        withTimeout(15_000) {
            while (true) {
                val installed = manager.installedExtensionsFlow.value.singleOrNull { it.pkgName == source.packageName }
                    ?.sources.orEmpty()
                if (installed.map { it.id }.toSet() == source.aliases &&
                    installed.all { sources.get(it.id) === it && manager.sourceSessionTrust(it).trusted }
                ) {
                    break
                }
                delay(25)
            }
        }
        val runtime = SyncRuntime(
            handler = Injekt.get(),
            bootstrap = Injekt.get(),
            creatorIndexWriter = Injekt.get(),
            creatorRepository = Injekt.get(),
            sourceAvailable = { sources.get(it) != null },
            secureStore = Injekt.get(),
            preferenceStore = Injekt.get(),
            productionClient = network.client,
            endpoints = GitHubAuthEndpoints("$api/device", "$api/token", api),
            sourceSessionExchange = Injekt.get<AuthSourceSessionExchangePort>(),
        )
        val restore = bindLiveSourcePairRuntime(context, runtime)
        val route = if (source == COPY_MANGA) {
            AndroidSignedSourceLoopback(
                checkNotNull(context.externalCacheDir),
                network,
                setOf("www.copy4000.com"),
                CopyMangaWebsiteFixture,
            )
        } else {
            null
        }
        try {
            route?.installRoutes()
            runtime.preferences.startup.set(false)
            block(runtime, source)
            check(route?.deniedRoutes.isNullOrEmpty())
        } finally {
            route?.close()
            runtime.stopPanel()
            restore()
        }
    }

    private fun installSignedExtension(context: Context, source: Fixture) {
        val apk = File(checkNotNull(context.externalCacheDir), source.apkName)
        check(apk.length() == source.apkSize)
        val digest = MessageDigest.getInstance("SHA-256").digest(apk.readBytes()).joinToString("") { "%02x".format(it) }
        check(digest == source.apkSha256)
        check(ExtensionLoader.getExtensionPackageInfoFromPkgName(context, source.packageName) == null)
        Injekt.get<TrustExtension>().trust(source.packageName, source.versionCode, source.signer)
        check(ExtensionLoader.installPrivateExtensionFile(context, apk))
    }

    private data class Fixture(
        val apkName: String,
        val apkSize: Long,
        val apkSha256: String,
        val packageName: String,
        val versionCode: Long,
        val signer: String,
        val origin: String,
        val spaceId: String,
        val aliases: Set<Long>,
        val captureId: Long,
        val cookieNames: List<String>,
        val httpOnly: Boolean,
        val unmanagedCookie: String,
        val anonymousCookie: String? = null,
        val domain: String? = null,
    ) {
        fun cookiesFor(actor: String) = cookieNames.withIndex().associate { (index, name) ->
            name to "fixture-$actor-$index"
        }

        suspend fun setCookie(name: String, value: String, path: String = "/") = withContext(Dispatchers.Main) {
            val httpOnlyAttribute = if (httpOnly) "; HttpOnly" else ""
            suspendCancellableCoroutine<Unit> { continuation ->
                val native = CookieManager.getInstance()
                val attributes = domain?.let { "Domain=$it" } ?: "Secure$httpOnlyAttribute"
                val line = "$name=$value; $attributes; Path=$path; SameSite=Lax; Max-Age=3600"
                native.setCookie(origin, line) {
                    check(it)
                    native.flush()
                    if (continuation.isActive) continuation.resume(Unit)
                }
            }
        }
    }

    private object CopyMangaWebsiteFixture : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse {
            val expected = listOf("windows", "android").map { "Token ${COPY_MANGA.cookiesFor(it).getValue("token")}" }
            if (request.headers["Cookie"] != null || request.headers["Authorization"] !in expected) {
                return MockResponse.Builder().code(401).build()
            }
            return when (request.method to request.url.encodedPath) {
                "GET" to CopyMangaWebsiteSession.IDENTITY_PATH -> MockResponse.Builder()
                    .body("""{"code":200,"results":{"user_id":"42"}}""").build()
                "POST" to CopyMangaWebsiteSession.LOGOUT_PATH -> MockResponse.Builder()
                    .addHeader("Set-Cookie", "token=0; Domain=.copy4000.com; Path=/; Max-Age=0").build()
                else -> MockResponse.Builder().code(404).build()
            }
        }
    }

    private companion object {
        const val PASSWORD = "nhentai-browser-fixture-password"
        val COPY_MANGA = Fixture(
            apkName = "tachiyomi-zh.copymanga-v1.6.87.apk",
            apkSize = 461211L,
            apkSha256 = "b05df0a61a305cf7025c99a277767d192a253437c34f7b0f69a58527c67cf298",
            packageName = CopyMangaWebsiteSession.source.ownerPackage,
            versionCode = 87L,
            signer = CopyMangaWebsiteSession.source.signerSha256,
            origin = "https://www.copy4000.com",
            spaceId = "copymanga-browser-session-fixture",
            aliases = setOf(CopyMangaWebsiteSession.source.sourceId),
            captureId = CopyMangaWebsiteSession.source.sourceId,
            cookieNames = listOf("token"),
            httpOnly = false,
            unmanagedCookie = "sessionid",
            domain = "copy4000.com",
        )
        val NHENTAI = Fixture(
            apkName = "tachiyomi-all.nhentai-v1.6.1.apk",
            apkSize = 59_571L,
            apkSha256 = "bdb25b67940c6732353d26072c4b3526cc57369b9e94a22478862d0c7cdd5dbf",
            packageName = "eu.kanade.tachiyomi.extension.all.nhentai",
            versionCode = 106001L,
            signer = "a5e2027162d4b7294d54fd069af923eee4078cc097765d3a0d84a747d3a8356e",
            origin = "https://nhentai.net",
            spaceId = "nhentai-browser-session-fixture",
            aliases = setOf(
                7_309_872_737_163_460_316L,
                3_122_156_392_225_024_195L,
                4_726_175_775_739_752_699L,
                2_203_215_402_871_965_477L,
            ),
            captureId = 3_122_156_392_225_024_195L,
            cookieNames = listOf("access_token"),
            httpOnly = false,
            unmanagedCookie = "refresh_token",
        )
        val ZEROBYW = Fixture(
            apkName = "tachiyomi-zh.zerobyw-v1.6.2.apk",
            apkSize = 80_731L,
            apkSha256 = "9734ea8bd07b8c76a70fbd29ba888fa0ccf7d2b672b8f8089e5ca043040b06e3",
            packageName = "eu.kanade.tachiyomi.extension.zh.zerobyw",
            versionCode = 106002L,
            signer = "9add655a78e96c4ec7a53ef89dccb557cb5d767489fac5e785d671a5a75d4da2",
            origin = "https://www.zerobyw33.com",
            spaceId = "zerobyw-browser-session-fixture",
            aliases = setOf(8_743_284_448_117_690_086L),
            captureId = 8_743_284_448_117_690_086L,
            cookieNames = listOf("W6vj_2132_auth", "W6vj_2132_saltkey"),
            httpOnly = true,
            unmanagedCookie = "browser_preference",
            anonymousCookie = "W6vj_2132_saltkey",
        )
    }
}
