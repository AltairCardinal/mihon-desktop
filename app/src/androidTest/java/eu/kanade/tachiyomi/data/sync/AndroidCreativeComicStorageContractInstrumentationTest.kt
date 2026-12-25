package eu.kanade.tachiyomi.data.sync

import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.core.content.ContextCompat
import androidx.core.content.pm.PackageInfoCompat
import androidx.test.platform.app.InstrumentationRegistry
import androidx.webkit.ProfileStore
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import cafe.adriel.voyager.navigator.Navigator
import eu.kanade.domain.extension.interactor.TrustExtension
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.presentation.theme.TachiyomiPreviewTheme
import eu.kanade.presentation.util.Screen
import eu.kanade.presentation.webview.WebViewScreenContent
import eu.kanade.tachiyomi.extension.ExtensionManager
import eu.kanade.tachiyomi.extension.util.CreativeComicAndroidClient
import eu.kanade.tachiyomi.extension.util.CreativeComicAndroidClient.ClearAdmissionStatus
import eu.kanade.tachiyomi.extension.util.ExtensionInstallReceiver
import eu.kanade.tachiyomi.extension.util.ExtensionLoader
import eu.kanade.tachiyomi.network.AndroidCookieImportResult
import eu.kanade.tachiyomi.network.AndroidCookieSessionStatus
import eu.kanade.tachiyomi.network.CookiePartitionKnowledge
import eu.kanade.tachiyomi.network.CookieScope
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.network.SessionCookie
import eu.kanade.tachiyomi.network.SessionCookieSameSite
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.online.HttpSource
import eu.kanade.tachiyomi.ui.webview.WebViewScreen
import eu.kanade.tachiyomi.ui.webview.clearSourceBrowserCookies
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import mihon.data.sync.session.CreativeComicAccountProof
import mihon.domain.sync.security.SyncSecureStore
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.Cookie
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.i18n.MR
import tachiyomi.i18n.session.SourceSessionMR
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.coroutines.resume

class AndroidCreativeComicStorageContractInstrumentationTest {
    internal data class AccountFixture(
        val tokenA: String,
        val tokenB: String,
        val requests: List<RecordedRequest>,
        val accountRequests: List<RecordedRequest>,
    )
    internal lateinit var accountFixture: AccountFixture
        private set

    @Test
    fun pinnedCccReadsNativeWebStorageAndCachesTokenPerSourceInstance() = runBlocking<Unit> {
        awaitClearAdmission(ClearAdmissionStatus.Ready)
        exerciseSignedFixture(pendingClear = null)
    }

    @Test
    fun installationEventDuringClearCommitRestoresTheConfirmedIntent() = runBlocking<Unit> {
        awaitClearAdmission(ClearAdmissionStatus.Ready)
        exerciseSignedFixture(pendingClear = null) { original, _ ->
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            val extensions = Injekt.get<ExtensionManager>()
            val sources = Injekt.get<SourceManager>()
            val store = Injekt.get<SyncSecureStore>()
            val page = ORIGIN.toHttpUrl()
            assertTrue(CreativeComicAndroidClient.recordConfirmedClear(store, page))
            val record = checkNotNull(store.read(CLEAR_RECORD_KEY))
            var injected = false
            val observedStore = object : SyncSecureStore by store {
                override suspend fun compareAndSet(key: String, expected: String?, value: String?): Boolean {
                    val applied = store.compareAndSet(key, expected, value)
                    if (applied && key == CLEAR_RECORD_KEY && expected == record && value == null) {
                        assertEquals(null, store.read(key))
                        val published = checkNotNull(sources.get(SOURCE_ID))
                        assertNotSame(original, published)
                        assertTrue(extensions.sourceSessionTrust(published).trusted)
                        ExtensionInstallReceiver.notifyReplaced(context, PACKAGE)
                        withTimeout(10_000) {
                            while (extensions.sourceSessionTrust(published).trusted) delay(10)
                        }
                        injected = true
                    }
                    return applied
                }
            }
            val pending = CreativeComicAndroidClient.ConfirmedClear(page, observedStore, record)
            try {
                extensions.replaceCreativeComicAfterClear(finish = pending::finish) { isCurrent, _ -> isCurrent() }
                assertTrue("The real extension broadcast must supersede the published source during commit", injected)
                assertEquals(record, store.read(CLEAR_RECORD_KEY))
                assertEquals(ClearAdmissionStatus.Pending, CreativeComicAndroidClient.clearAdmissionStatus)
                assertFalse(CreativeComicAndroidClient.allowsBrowserUrl(page))
            } finally {
                // The isolated fixture owns this record only.
                store.compareAndSet(CLEAR_RECORD_KEY, record, null)
            }
            false
        }
    }

    @Test
    fun persistInterruptedLocalClearForTheNextProcess() = runBlocking<Unit> {
        val secureStore = Injekt.get<SyncSecureStore>()
        assertTrue(secureStore.compareAndSet(CLEAR_RECORD_KEY, null, CLEAR_RECORD))
        assertEquals(CLEAR_RECORD, secureStore.read(CLEAR_RECORD_KEY))
        Log.i("CccStorageContract", "clear-preparation-pid=${android.os.Process.myPid()}")
    }

    @Test
    fun coldStartBlocksThePinnedSourceDuringInterruptedLocalClear() = runBlocking<Unit> {
        assertEquals(CLEAR_RECORD, Injekt.get<SyncSecureStore>().read(CLEAR_RECORD_KEY))
        Log.i("CccStorageContract", "clear-recovery-pid=${android.os.Process.myPid()}")
        awaitClearAdmission(ClearAdmissionStatus.Pending)
        exerciseSignedFixture(pendingClear = CLEAR_RECORD)
    }

    @Test
    fun persistSiteStorageClearForTheNextProcess() = runBlocking<Unit> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        MockWebServer().use { proxy ->
            proxy.start(InetAddress.getByName("127.0.0.1"), 0)
            try {
                setWebProxy(context, proxy.port)
                evaluateStorage(
                    context,
                    ORIGIN,
                    expression = """
                        (() => {
                            for (const key of ['accessToken', 'refreshToken', 'userId', 'isTaskSign']) {
                                localStorage.setItem(key, 'cold-clear-fixture');
                            }
                            localStorage.setItem('neighbor', 'persisted-neighbor');
                            return localStorage.getItem('accessToken') === 'cold-clear-fixture';
                        })()
                    """.trimIndent(),
                )
                evaluateStorage(
                    context,
                    ADJACENT_ORIGIN,
                    expression = """
                        (() => {
                            localStorage.setItem('accessToken', 'persisted-adjacent');
                            return localStorage.getItem('accessToken') === 'persisted-adjacent';
                        })()
                    """.trimIndent(),
                )
                val store = Injekt.get<SyncSecureStore>()
                assertTrue(store.compareAndSet(COOKIE_RECORD_KEY, null, BROKEN_COOKIE_RECORD))
                assertTrue(store.compareAndSet(CLEAR_RECORD_KEY, null, SITE_STORAGE_WORK))
                assertEquals(SITE_STORAGE_WORK, store.read(CLEAR_RECORD_KEY))
                Log.i("CccStorageContract", "site-clear-preparation-pid=${android.os.Process.myPid()}")
            } finally {
                setWebProxy(context, null)
            }
        }
    }

    @Test
    fun coldStartClearsTheDeclaredSiteKeysAndKeepsTheRemainingWorkPending() = runBlocking<Unit> {
        Log.i("CccStorageContract", "site-clear-recovery-pid=${android.os.Process.myPid()}")
        val network = Injekt.get<NetworkHelper>()
        val store = Injekt.get<SyncSecureStore>()
        if (store.read(COOKIE_RECORD_KEY) == BROKEN_COOKIE_RECORD) {
            withTimeout(10_000) {
                while (network.sessions.status != AndroidCookieSessionStatus.RepairRequired) delay(10)
            }
            assertEquals(ClearAdmissionStatus.AwaitingRead, CreativeComicAndroidClient.clearAdmissionStatus)
            assertFalse(network.sessions.canOpenBrowser(ORIGIN.toHttpUrl().host))
            assertTrue(store.compareAndSet(COOKIE_RECORD_KEY, BROKEN_COOKIE_RECORD, cookieRollbackFixture()))
            assertEquals(AndroidCookieImportResult.Restored, network.sessions.recover())
        }
        awaitClearAdmission(ClearAdmissionStatus.Pending)
        withTimeout(10_000) { while (network.sessions.status != AndroidCookieSessionStatus.Ready) delay(10) }
        assertEquals(null, store.read(COOKIE_RECORD_KEY))
        assertEquals(
            "The cold site deletion must be verified before reopening",
            SITE_STORAGE_DONE,
            store.read(CLEAR_RECORD_KEY),
        )
        assertTrue(
            network.cookieJar.loadForRequest(ORIGIN.toHttpUrl()).any {
                it.name == "fixture-cold-cookie" && it.value == "restored"
            },
        )
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        MockWebServer().use { proxy ->
            proxy.start(InetAddress.getByName("127.0.0.1"), 0)
            try {
                setWebProxy(context, proxy.port)
                evaluateStorage(
                    context,
                    ORIGIN,
                    expression = """
                        ['accessToken', 'refreshToken', 'userId', 'isTaskSign']
                            .every(key => localStorage.getItem(key) === null)
                    """.trimIndent(),
                )
                evaluateStorage(context, ORIGIN, expression = hasValue("neighbor", "persisted-neighbor"))
                evaluateStorage(context, ADJACENT_ORIGIN, expression = hasValue("accessToken", "persisted-adjacent"))
            } finally {
                setWebProxy(context, null)
            }
        }
    }

    private fun cookieRollbackFixture(): String {
        val cookie = SessionCookie(
            name = "fixture-cold-cookie",
            value = "restored",
            canonicalDomain = ORIGIN.toHttpUrl().host,
            hostOnly = true,
            path = "/",
            expiresAt = (System.currentTimeMillis() / 1_000 + 3_600) * 1_000,
            secure = true,
            httpOnly = true,
            sameSite = SessionCookieSameSite.LAX,
            partitionKnowledge = CookiePartitionKnowledge.UNPARTITIONED,
        )
        return buildJsonObject {
            put("scope", Json.encodeToJsonElement(CookieScope("site-cold-fixture", setOf(cookie.canonicalDomain))))
            put("keys", Json.encodeToJsonElement(setOf(cookie.key)))
            put("old", Json.encodeToJsonElement(listOf(cookie)))
            put("next", Json.encodeToJsonElement(emptyList<SessionCookie>()))
        }.toString()
    }

    @Test
    fun repopulateSiteKeyAfterCheckpointForTheNextProcess() = runBlocking<Unit> {
        awaitClearAdmission(ClearAdmissionStatus.Pending)
        assertEquals(SITE_STORAGE_DONE, Injekt.get<SyncSecureStore>().read(CLEAR_RECORD_KEY))
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        MockWebServer().use { proxy ->
            proxy.start(InetAddress.getByName("127.0.0.1"), 0)
            try {
                setWebProxy(context, proxy.port)
                seedToken(context, "reappeared-after-checkpoint")
                Log.i("CccStorageContract", "site-clear-residue-pid=${android.os.Process.myPid()}")
            } finally {
                setWebProxy(context, null)
            }
        }
    }

    private suspend fun awaitClearAdmission(expected: ClearAdmissionStatus) {
        withTimeout(10_000) {
            while (true) {
                when (CreativeComicAndroidClient.clearAdmissionStatus) {
                    ClearAdmissionStatus.AwaitingRead, ClearAdmissionStatus.Reading -> delay(10)
                    else -> break
                }
            }
        }
        assertEquals(expected, CreativeComicAndroidClient.clearAdmissionStatus)
    }

    internal suspend fun exerciseSignedFixture(
        pendingClear: String?,
        menu: (suspend (HttpSource, NetworkHelper) -> Boolean)? = null,
    ) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val network = Injekt.get<NetworkHelper>()
        withTimeout(10_000) { while (network.sessions.status != AndroidCookieSessionStatus.Ready) delay(10) }
        val cacheDir = checkNotNull(context.externalCacheDir)
        val apk = File(cacheDir, "tachiyomi-zh.creativecomic-v1.6.4.apk")
        assertEquals(65_455L, apk.length())
        assertEquals(APK_SHA256, sha256(apk.readBytes()))
        @Suppress("DEPRECATION")
        val identity = checkNotNull(
            context.packageManager.getPackageArchiveInfo(apk.absolutePath, PackageManager.GET_SIGNING_CERTIFICATES),
        )
        assertEquals(PACKAGE, identity.packageName)
        assertEquals(VERSION, PackageInfoCompat.getLongVersionCode(identity))
        assertEquals(SIGNER, sha256(checkNotNull(identity.signingInfo).apkContentsSigners.single().toByteArray()))
        check(ExtensionLoader.getExtensionPackageInfoFromPkgName(context, PACKAGE) == null)

        val api = "https://api.creative-comic.tw/".toHttpUrl()
        val requests = CopyOnWriteArrayList<RecordedRequest>()
        val accountRequests = CopyOnWriteArrayList<RecordedRequest>()
        val drainRequests = CopyOnWriteArrayList<RecordedRequest>()
        val tokenA = token("alpha", 7200)
        val tokenB = token("beta", 7200)
        accountFixture = AccountFixture(tokenA, tokenB, requests, accountRequests)
        val encodedKeys = mapOf(
            tokenA to encryptedPageKey(tokenA, "alpha-key"),
            tokenB to encryptedPageKey(tokenB, "beta-key"),
        )
        val dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.target == "/fixture-drain") {
                    drainRequests.add(request)
                    return MockResponse(code = 200, body = "drain-body")
                }
                if (request.target == "/member") {
                    accountRequests.add(request)
                    return when (request.headers["Authorization"]) {
                        "Bearer $tokenA" -> MockResponse(code = 200, body = """{"data":{"id":"account-a"}}""")
                        "Bearer $tokenB" -> MockResponse(code = 200, body = """{"data":{"id":"account-b"}}""")
                        else -> MockResponse(code = 401)
                    }
                }
                requests.add(request)
                return when (request.target.substringBefore('?')) {
                    "/book" -> MockResponse(code = 200, body = """{"data":{"total":0,"data":[]}}""")
                    "/book/chapter/image/fixture-page" -> {
                        val key = encodedKeys[request.headers["Authorization"]?.removePrefix("Bearer ")]
                        if (key == null) {
                            MockResponse(code = 401)
                        } else {
                            MockResponse(code = 200, body = """{"data":{"key":"$key"}}""")
                        }
                    }
                    else -> MockResponse(code = 404)
                }
            }
        }
        val prefs = Injekt.get<SourcePreferences>().trustedExtensions()
        val oldTrust = prefs.get()
        val trustWasSet = prefs.isSet()
        val sources = Injekt.get<SourceManager>()
        val extensions = Injekt.get<ExtensionManager>()
        fun installedExtension() = extensions.installedExtensionsFlow.value.singleOrNull { it.pkgName == PACKAGE }
        val alternateProfile = "ccc-storage-fixture-${UUID.randomUUID()}"
        var installedByTest = false
        var preserveMenuInstallation = false
        suspend fun install(): HttpSource {
            Injekt.get<TrustExtension>().trust(PACKAGE, VERSION, SIGNER)
            installedByTest = ExtensionLoader.installPrivateExtensionFile(context, apk)
            assertTrue(installedByTest)
            return withTimeoutOrNull(15_000) {
                var source = sources.get(SOURCE_ID) as? HttpSource
                while (source == null) {
                    delay(20)
                    source = sources.get(SOURCE_ID) as? HttpSource
                }
                assertEquals("keiyoushi.source.Generated", source.javaClass.name)
                assertEquals(ORIGIN, source.baseUrl.trimEnd('/') + "/")
                source
            } ?: error("CCC did not register its pinned source")
        }
        suspend fun uninstall(source: HttpSource) {
            val extension = checkNotNull(installedExtension())
            check(extension.sources.any { it === source })
            extensions.uninstallExtension(extension)
            check(
                withTimeoutOrNull(15_000) {
                    while (sources.get(SOURCE_ID) === source || installedExtension() != null) delay(20)
                    true
                } == true,
            ) { "CCC source remained registered after uninstall" }
            installedByTest = false
        }

        AndroidSignedSourceLoopback(cacheDir, network, setOf(api.host), dispatcher).use { loopback ->
            MockWebServer().use { webProxy ->
                webProxy.dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        val host = if (request.method == "CONNECT") {
                            request.target.substringBeforeLast(':')
                        } else {
                            request.url.host
                        }
                        Log.i("CccStorageContract", "WebView proxy rejected ${request.method} request for $host")
                        return MockResponse(code = 403)
                    }
                }
                webProxy.start(InetAddress.getByName("127.0.0.1"), 0)
                try {
                    setWebProxy(context, webProxy.port)
                    loopback.installRoutes()
                    val cookie = checkNotNull(Cookie.parse(api, "sid=fixture; Max-Age=3600; Secure; HttpOnly; Path=/"))
                    seedCookie(api.toString(), cookie)
                    seedToken(context, tokenA)
                    seedToken(context, tokenB, alternateProfile)
                    evaluateStorage(context, ORIGIN, alternateProfile, hasValue("accessToken", tokenB))
                    val original = install()
                    if (menu != null) {
                        original.getPopularManga(1)
                        preserveMenuInstallation = menu(original, network)
                        return
                    }
                    if (pendingClear != null) {
                        val failure = runCatching { original.getPopularManga(1) }.exceptionOrNull()
                        assertEquals("A durable clear must block CCC before its directory request", 0, requests.size)
                        assertTrue(failure is IOException)
                        val request = Request.Builder().url(checkNotNull(api.resolve("/fixture-drain"))).build()
                        network.nonCloudflareClient.newCall(request).execute().use { assertEquals(200, it.code) }
                        assertEquals(1, drainRequests.size)
                        assertEquals(pendingClear, Injekt.get<SyncSecureStore>().read(CLEAR_RECORD_KEY))
                        return
                    }
                    assertTrue(original.getPopularManga(1).mangas.isEmpty())
                    assertEquals("alpha-key", original.getImageUrl(Page(0, "fixture-page")).substringAfter('#'))
                    seedToken(context, tokenB)
                    original.getPopularManga(1)
                    assertEquals("alpha-key", original.getImageUrl(Page(0, "fixture-page")).substringAfter('#'))
                    assertEquals(List(4) { "Bearer $tokenA" }, requests.map { it.headers["Authorization"] })
                    uninstall(original)

                    val changed = install()
                    val retiredClient = changed.client
                    assertNotSame(original, changed)
                    changed.getPopularManga(1)
                    assertEquals("beta-key", changed.getImageUrl(Page(0, "fixture-page")).substringAfter('#'))
                    assertEquals(List(2) { "Bearer $tokenB" }, requests.takeLast(2).map { it.headers["Authorization"] })
                    assertEquals(List(6) { "sid=fixture" }, requests.map { it.headers["Cookie"] })
                    val proof = CreativeComicAccountProof()
                    val accounts = listOf(tokenA, tokenB).map { token ->
                        proof.verify(network.nonCloudflareClient, token) as CreativeComicAccountProof.Result.Verified
                    }
                    assertEquals(listOf("account-a", "account-b"), accounts.map { it.accountId })
                    assertEquals(
                        listOf(tokenA, tokenB).map {
                            "Bearer $it"
                        },
                        accountRequests.map { it.headers["Authorization"] },
                    )
                    assertEquals(listOf(null, null), accountRequests.map { it.headers["Cookie"] })
                    verifyRequestDrain(api, retiredClient, network.nonCloudflareClient, drainRequests)

                    val site = ORIGIN.toHttpUrl()
                    val siteCookie = checkNotNull(Cookie.parse(site, "site=fixture; Max-Age=3600; Secure; Path=/"))
                    seedCookie(site.toString(), siteCookie)
                    assertTrue(network.cookieJar.loadForRequest(site).any { it.name == siteCookie.name })
                    clearSourceBrowserCookies(network, site)
                    assertTrue(network.cookieJar.loadForRequest(site).none { it.name == siteCookie.name })
                    evaluateStorage(context, ORIGIN, expression = hasValue("accessToken", tokenB))

                    // Exercise the native deletion primitive in the exact origin used by the original APK.
                    val extraKeys = listOf("refreshToken", "userId", "isTaskSign")
                    val keys = listOf("accessToken") + extraKeys
                    val quotedKeys = keys.joinToString(",", "[", "]", transform = JSONObject::quote)
                    val seedKeys = extraKeys.joinToString("") {
                        "localStorage.setItem(${JSONObject.quote(it)}, 'default-fixture');"
                    }
                    evaluateStorage(
                        context,
                        ORIGIN,
                        expression = "(() => { $seedKeys" +
                            "localStorage.setItem('neighbor', 'x'.repeat(106496));" +
                            "return ${hasValue("accessToken", tokenB)}; })()",
                    )
                    evaluateStorage(
                        context,
                        ADJACENT_ORIGIN,
                        expression = "(() => {" +
                            "localStorage.setItem('accessToken', 'adjacent-fixture');" +
                            "return ${hasValue("accessToken", "adjacent-fixture")}; })()",
                    )
                    val allAbsent = "$quotedKeys.every(key => localStorage.getItem(key) === null)"
                    evaluateStorage(
                        context,
                        ORIGIN,
                        expression = "(() => { $quotedKeys.forEach(key => localStorage.removeItem(key));" +
                            "return $allAbsent; })()",
                    )
                    evaluateStorage(
                        context,
                        ORIGIN,
                        expression = "$allAbsent && localStorage.getItem('neighbor') === 'x'.repeat(106496)",
                    )
                    evaluateStorage(context, ADJACENT_ORIGIN, expression = hasValue("accessToken", "adjacent-fixture"))
                    evaluateStorage(context, ORIGIN, alternateProfile, hasValue("accessToken", tokenB))

                    // The old instance remains capable of using the cached bearer and derived image key.
                    changed.getPopularManga(1)
                    assertEquals("beta-key", changed.getImageUrl(Page(0, "fixture-page")).substringAfter('#'))
                    assertEquals(List(4) { "Bearer $tokenB" }, requests.drop(4).map { it.headers["Authorization"] })
                    uninstall(changed)
                    val anonymous = install()
                    anonymous.getPopularManga(1)
                    assertEquals(9, requests.size)
                    assertEquals(null, requests.last().headers["Authorization"])
                    val retiredSourceFailure = runCatching { changed.getPopularManga(1) }.exceptionOrNull()
                    val retiredClientFailure = runCatching {
                        retiredClient.newCall(Request.Builder().url(api.resolve("/book")!!).build()).execute().close()
                    }.exceptionOrNull()
                    assertEquals("A retired source and its cached client must send no requests", 9, requests.size)
                    assertTrue(retiredSourceFailure is IOException)
                    assertTrue(retiredClientFailure is IOException)
                    uninstall(anonymous)

                    val expiredToken = token("expired", -60)
                    seedToken(context, expiredToken)
                    assertEquals(
                        CreativeComicAccountProof.Result.Rejected,
                        proof.verify(network.nonCloudflareClient, expiredToken),
                    )
                    assertEquals(2, accountRequests.size)
                    val expired = install()
                    val failure = runCatching { expired.getPopularManga(1) }.exceptionOrNull()
                    assertEquals("token过期，请到WebView重新登录", failure?.message)
                    assertEquals(9, requests.size)
                    assertTrue(loopback.deniedRoutes.none { it.startsWith("socket:") || it == "dns:${api.host}" })
                } finally {
                    if (installedByTest && !preserveMenuInstallation) {
                        val extension = installedExtension()
                        if (extension != null) {
                            extensions.uninstallExtension(extension)
                        } else {
                            ExtensionLoader.uninstallPrivateExtension(context, PACKAGE)
                        }
                    }
                    if (!preserveMenuInstallation) {
                        if (trustWasSet) prefs.set(oldTrust) else prefs.delete()
                    }
                    setWebProxy(context, null)
                }
            }
        }
    }

    private suspend fun verifyRequestDrain(
        api: HttpUrl,
        sourceClient: OkHttpClient,
        controlClient: OkHttpClient,
        arrivals: List<RecordedRequest>,
    ) {
        val gate = CreativeComicAndroidClient.requestGate
        val request = Request.Builder().url(checkNotNull(api.resolve("/fixture-drain"))).build()
        try {
            sourceClient.newCall(request).execute().use { open ->
                assertEquals(200, open.code)
                assertEquals(1, arrivals.size)
                assertFalse("Response headers cannot release the request lease", gate.closeAndAwait(0))
                assertFalse(gate.reopen())
                val denied = runCatching { sourceClient.newCall(request).execute().close() }.exceptionOrNull()
                assertTrue(denied is IOException)
                assertEquals(1, arrivals.size)
                controlClient.newCall(request).execute().use { assertEquals(200, it.code) }
                assertEquals(2, arrivals.size)
            }
            assertTrue("Closing the response body must release the lease", gate.closeAndAwait(1_000))
            assertTrue(gate.reopen())

            sourceClient.newCall(request).execute().use { open ->
                assertEquals("drain-body", open.body.source().readUtf8())
                assertTrue("Reading to EOF must release the lease", gate.closeAndAwait(1_000))
                assertEquals(3, arrivals.size)
            }
        } finally {
            gate.reopen()
        }
    }

    internal suspend fun seedCookie(url: String, cookie: Cookie) = withContext(Dispatchers.Main) {
        val accepted = withTimeout(10_000) {
            suspendCancellableCoroutine { completion ->
                CookieManager.getInstance().setCookie(url, cookie.toString()) {
                    if (completion.isActive) completion.resume(it)
                }
            }
        }
        assertTrue(accepted)
    }

    private suspend fun seedToken(context: Context, value: String, profile: String? = null) =
        evaluateStorage(
            context,
            ORIGIN,
            profile,
            "(() => { localStorage.setItem('accessToken', ${JSONObject.quote(value)});" +
                "return ${hasValue("accessToken", value)}; })()",
        )

    private fun hasValue(key: String, value: String): String =
        "localStorage.getItem(${JSONObject.quote(key)}) === ${JSONObject.quote(value)}"

    internal suspend fun evaluateStorage(
        context: Context,
        origin: String,
        profile: String? = null,
        expression: String,
    ) = withContext(Dispatchers.Main) {
        val view = WebView(context)
        try {
            if (profile != null) {
                assertTrue(WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE))
                val expected = ProfileStore.getInstance().getOrCreateProfile(profile)
                WebViewCompat.setProfile(view, expected.name)
                assertEquals(expected.name, WebViewCompat.getProfile(view).name)
            }
            view.settings.javaScriptEnabled = true
            view.settings.domStorageEnabled = true
            view.settings.blockNetworkLoads = true
            val marker = UUID.randomUUID().toString()
            withTimeout(10_000) {
                suspendCancellableCoroutine { done ->
                    view.webViewClient = object : WebViewClient() {
                        override fun onPageFinished(view: WebView, url: String) {
                            if (url == origin && done.isActive) done.resume(Unit)
                        }
                    }
                    view.loadDataWithBaseURL(
                        origin,
                        "<meta id='fixture' content='$marker'>",
                        "text/html",
                        "UTF-8",
                        null,
                    )
                }
                val result = suspendCancellableCoroutine { done ->
                    val expectedOrigin = JSONObject.quote(origin.trimEnd('/'))
                    view.evaluateJavascript(
                        "(location.origin === $expectedOrigin && " +
                            "document.getElementById('fixture')?.content === '$marker' && ($expression))",
                    ) { if (done.isActive) done.resume(it) }
                }
                assertEquals("true", result)
            }
        } finally {
            view.destroy()
        }
    }

    internal suspend fun setWebProxy(context: Context, port: Int?) = withTimeout(10_000) {
        check(WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE))
        suspendCancellableCoroutine { done ->
            val executor = ContextCompat.getMainExecutor(context)
            val complete = Runnable { if (done.isActive) done.resume(Unit) }
            val controller = ProxyController.getInstance()
            if (port == null) {
                controller.clearProxyOverride(executor, complete)
            } else {
                controller.setProxyOverride(
                    ProxyConfig.Builder().addProxyRule("http://127.0.0.1:$port").build(),
                    executor,
                    complete,
                )
            }
        }
    }

    private fun token(account: String, secondsFromNow: Long): String {
        val expiry = System.currentTimeMillis() / 1000 + secondsFromNow
        val claims = """{"sub":"$account","exp":$expiry}"""
        return "fixture.${Base64.getUrlEncoder().withoutPadding().encodeToString(claims.encodeToByteArray())}.synthetic"
    }

    private fun encryptedPageKey(token: String, value: String): String {
        val key = MessageDigest.getInstance("SHA-512").digest(token.encodeToByteArray()).copyOfRange(0, 32)
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(key.copyOfRange(15, 31)))
        return Base64.getEncoder().encodeToString(cipher.doFinal(value.encodeToByteArray()))
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private companion object {
        const val PACKAGE = "eu.kanade.tachiyomi.extension.zh.creativecomic"
        const val VERSION = 106004L
        const val SOURCE_ID = 8_346_821_279_138_091_413L
        const val APK_SHA256 = "5e37b7e20b846e561de47dc9e0aaefd49949b3a4aefb9e84d4d589e88ced636e"
        const val SIGNER = "9add655a78e96c4ec7a53ef89dccb557cb5d767489fac5e785d671a5a75d4da2"
        const val BROKEN_COOKIE_RECORD = "invalid-cookie-recovery-fixture"
        const val COOKIE_RECORD_KEY = "source-session.android.pending.v1"
        const val CLEAR_RECORD_KEY = "source-session.android.ccc-clear.v1"
        const val CLEAR_RECORD = "prepared-test-clear"
        const val SITE_STORAGE_WORK = "site-storage:145dee6a-384b-4b0b-a8da-43d2243fa2c3"
        const val SITE_STORAGE_DONE = "site-storage-cleared:145dee6a-384b-4b0b-a8da-43d2243fa2c3"
        const val ORIGIN = "https://www.creative-comic.tw/"
        const val ADJACENT_ORIGIN = "https://www.creative-comic.tw:4443/"
    }
}

class AndroidCreativeComicClearMenuInstrumentationTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun pinnedCccWebsiteEntryExplainsItsReturnBoundary() = runBlocking<Unit> {
        compose.waitUntil(10_000) { CreativeComicAndroidClient.clearAdmissionStatus == ClearAdmissionStatus.Ready }
        AndroidCreativeComicStorageContractInstrumentationTest().exerciseSignedFixture(null) { source, _ ->
            compose.setContent {
                TachiyomiPreviewTheme {
                    Navigator(WebViewScreen("https://www.creative-comic.tw/", "CCC", source.id))
                }
            }
            try {
                compose.onNodeWithText(
                    compose.activity.getString(SourceSessionMR.strings.desktop_source_browser_return.resourceId),
                ).assertIsDisplayed()
            } finally {
                compose.runOnIdle { compose.activity.setContentView(android.widget.FrameLayout(compose.activity)) }
            }
            false
        }
    }

    @Test
    fun cccMenuRequiresConfirmationAndCancellationPreservesTheWholeLocalSession() = runBlocking<Unit> {
        compose.waitUntil(10_000) { CreativeComicAndroidClient.clearAdmissionStatus == ClearAdmissionStatus.Ready }
        val fixture = AndroidCreativeComicStorageContractInstrumentationTest()
        fixture.exerciseSignedFixture(pendingClear = null) { source, network ->
            val context = compose.activity
            val site = "https://www.creative-comic.tw/".toHttpUrl()
            val cookie = checkNotNull(Cookie.parse(site, "menu-cookie=synthetic; Max-Age=3600; Secure; Path=/"))
            fixture.seedCookie(site.toString(), cookie)
            fixture.seedCookie(
                site.toString(),
                checkNotNull(Cookie.parse(site, "menu-cookie=neighbor-path; Max-Age=3600; Secure; Path=/neighbor")),
            )
            fixture.seedCookie(
                site.toString(),
                checkNotNull(
                    Cookie.parse(
                        site,
                        "menu-cookie=parent-domain; Domain=creative-comic.tw; " +
                            "Max-Age=3600; Secure; Path=/",
                    ),
                ),
            )
            fixture.evaluateStorage(
                context,
                site.toString(),
                expression = "(() => { for (const key of $KEYS) localStorage.setItem(key, 'menu-account');" +
                    "localStorage.setItem('menu-neighbor','preserve'); return true; })()",
            )
            val sources = Injekt.get<SourceManager>()
            val extensions = Injekt.get<ExtensionManager>()
            val installed = extensions.installedExtensionsFlow.value.single {
                it.sources.any { candidate ->
                    candidate ===
                        source
                }
            }
            val originalLoad = installed.sourceSessionLoadId
            val beforeCookie = network.cookieJar.loadForRequest(site)
            assertTrue("Fixture must contain the root host-only Cookie", beforeCookie.any { it.value == "synthetic" })
            assertTrue(
                "Fixture must contain the parent-domain Cookie",
                beforeCookie.any {
                    it.value == "parent-domain"
                },
            )
            assertTrue(
                "The parent-domain Cookie must also apply to the API host",
                network.cookieJar.loadForRequest("https://api.creative-comic.tw/".toHttpUrl())
                    .any { it.value == "parent-domain" },
            )
            assertTrue(
                "Fixture must contain the sibling-path Cookie",
                network.cookieJar.loadForRequest(checkNotNull(site.resolve("/neighbor")))
                    .any { it.value == "neighbor-path" },
            )
            withContext(Dispatchers.IO) { CookieManager.getInstance().flush() }
            compose.setContent {
                TachiyomiPreviewTheme {
                    Navigator(listOf(MenuHome(), WebViewScreen(site.toString(), "CCC", source.id)))
                }
            }
            try {
                openClearMenu()
                compose.onNode(isDialog()).assertIsDisplayed()
                assertEquals(beforeCookie, network.cookieJar.loadForRequest(site))
                fixture.evaluateStorage(
                    context,
                    site.toString(),
                    expression = "$KEYS.every(key => localStorage.getItem(key) === 'menu-account')",
                )
                assertTrue(sources.get(source.id) === source)
                compose.onNodeWithText(context.getString(MR.strings.action_cancel.resourceId)).performClick()
                compose.onNode(isDialog()).assertDoesNotExist()
                assertEquals(beforeCookie, network.cookieJar.loadForRequest(site))
                fixture.evaluateStorage(
                    context,
                    site.toString(),
                    expression = "$KEYS.every(key => localStorage.getItem(key) === 'menu-account')",
                )
                assertTrue(sources.get(source.id) === source)
                assertEquals(null, Injekt.get<SyncSecureStore>().read(CLEAR_KEY))

                openClearMenu()
                compose.onNode(isDialog()).assertIsDisplayed()
                compose.onNode(
                    hasText(context.getString(SourceSessionMR.strings.sync_source_sessions_local_clear.resourceId)) and
                        hasClickAction() and hasAnyAncestor(isDialog()),
                ).performClick()
                withTimeout(10_000) { while (Injekt.get<SyncSecureStore>().read(CLEAR_KEY) == null) delay(20) }
                compose.waitUntil(10_000) {
                    compose.onAllNodes(
                        hasText(HOME) or
                            hasText(
                                context.getString(SourceSessionMR.strings.source_session_recovery_pending.resourceId),
                            ),
                    )
                        .fetchSemanticsNodes().isNotEmpty()
                }
                assertEquals(beforeCookie, network.cookieJar.loadForRequest(site))
                fixture.evaluateStorage(
                    context,
                    site.toString(),
                    expression = "$KEYS.every(key => localStorage.getItem(key) === 'menu-account')",
                )
                assertTrue(runCatching { source.getPopularManga(1) }.exceptionOrNull() is IOException)
                context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                    .putInt("preparedPid", android.os.Process.myPid())
                    .putString("preparedLoad", originalLoad).commit()
                Log.i("CccStorageContract", "menu-clear-preparation-pid=${android.os.Process.myPid()}")
                true
            } finally {
                compose.runOnUiThread { context.setContentView(android.widget.FrameLayout(context)) }
            }
        }
    }

    @Test
    fun coldStartFinishesTheMenuClearWithoutDeletingTheNeighborPath() = runBlocking<Unit> {
        val context = compose.activity
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        assertTrue(prefs.getInt("preparedPid", -1) != android.os.Process.myPid())
        val fixture = AndroidCreativeComicStorageContractInstrumentationTest()
        val network = Injekt.get<NetworkHelper>()
        withTimeout(15_000) {
            while (CreativeComicAndroidClient.clearAdmissionStatus in listOf(
                    ClearAdmissionStatus.AwaitingRead,
                    ClearAdmissionStatus.Reading,
                ) || network.sessions.status != AndroidCookieSessionStatus.Ready
            ) {
                delay(20)
            }
        }
        assertEquals(ClearAdmissionStatus.Ready, CreativeComicAndroidClient.clearAdmissionStatus)
        assertEquals(null, Injekt.get<SyncSecureStore>().read(CLEAR_KEY))
        val site = "https://www.creative-comic.tw/".toHttpUrl()
        assertTrue(network.cookieJar.loadForRequest(site).none { it.name == "menu-cookie" && it.value == "synthetic" })
        assertTrue(
            network.cookieJar.loadForRequest(site).any { it.name == "menu-cookie" && it.value == "parent-domain" },
        )
        assertTrue(
            network.cookieJar.loadForRequest("https://api.creative-comic.tw/".toHttpUrl())
                .any { it.name == "menu-cookie" && it.value == "parent-domain" },
        )
        assertTrue(
            network.cookieJar.loadForRequest(checkNotNull(site.resolve("/neighbor")))
                .any { it.name == "menu-cookie" && it.value == "neighbor-path" },
        )
        MockWebServer().use { proxy ->
            proxy.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest) = MockResponse(code = 403)
            }
            proxy.start(InetAddress.getByName("127.0.0.1"), 0)
            try {
                fixture.setWebProxy(context, proxy.port)
                fixture.evaluateStorage(
                    context,
                    site.toString(),
                    expression = "$KEYS.every(key => localStorage.getItem(key) === null) && " +
                        "localStorage.getItem('menu-neighbor') === 'preserve'",
                )
            } finally {
                fixture.setWebProxy(context, null)
            }
        }
        val manager = Injekt.get<ExtensionManager>()
        withTimeout(15_000) {
            while (manager.installedExtensionsFlow.value.none {
                    it.pkgName ==
                        "eu.kanade.tachiyomi.extension.zh.creativecomic"
                }
            ) {
                delay(20)
            }
        }
        val installed = manager.installedExtensionsFlow.value.single {
            it.pkgName ==
                "eu.kanade.tachiyomi.extension.zh.creativecomic"
        }
        assertTrue(installed.sourceSessionLoadId != prefs.getString("preparedLoad", null))
        assertTrue(installed.sources.single().javaClass.name == "keiyoushi.source.Generated")
        assertTrue(Injekt.get<SourceManager>().get(installed.sources.single().id) === installed.sources.single())
        Log.i("CccStorageContract", "menu-clear-recovery-pid=${android.os.Process.myPid()}")
    }

    @Test
    fun cccWebsiteOpenedWithoutSourceMetadataStillRequiresConfirmation() = runBlocking<Unit> {
        val fixture = AndroidCreativeComicStorageContractInstrumentationTest()
        val context = compose.activity
        val network = Injekt.get<NetworkHelper>()
        withTimeout(10_000) { while (network.sessions.status != AndroidCookieSessionStatus.Ready) delay(10) }
        val site = "https://www.creative-comic.tw/".toHttpUrl()
        MockWebServer().use { proxy ->
            proxy.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest) = MockResponse(code = 403)
            }
            proxy.start(InetAddress.getByName("127.0.0.1"), 0)
            try {
                fixture.setWebProxy(context, proxy.port)
                val cookie = checkNotNull(Cookie.parse(site, "unassociated=preserve; Path=/; Secure"))
                fixture.seedCookie(site.toString(), cookie)
                compose.setContent {
                    TachiyomiPreviewTheme { Navigator(WebViewScreen(site.toString(), "CCC Website")) }
                }
                openClearMenu()
                compose.onNode(isDialog()).assertIsDisplayed()
                compose.onNodeWithText(context.getString(MR.strings.action_cancel.resourceId)).performClick()
                assertTrue(
                    network.cookieJar.loadForRequest(site).any {
                        it.name == cookie.name &&
                            it.value == cookie.value
                    },
                )
                assertEquals(null, Injekt.get<SyncSecureStore>().read(CLEAR_KEY))
            } finally {
                fixture.setWebProxy(context, null)
            }
        }
    }

    @Test
    fun ordinaryUrlKeepsTheExistingDirectCookieClearBehavior() = runBlocking<Unit> {
        val fixture = AndroidCreativeComicStorageContractInstrumentationTest()
        val context = compose.activity
        val network = Injekt.get<NetworkHelper>()
        withTimeout(10_000) { while (network.sessions.status != AndroidCookieSessionStatus.Ready) delay(10) }
        val site = "https://ordinary.example/".toHttpUrl()
        MockWebServer().use { proxy ->
            proxy.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest) = MockResponse(code = 403)
            }
            proxy.start(InetAddress.getByName("127.0.0.1"), 0)
            try {
                fixture.setWebProxy(context, proxy.port)
                fixture.seedCookie(
                    site.toString(),
                    checkNotNull(Cookie.parse(site, "ordinary=keep-before-clear; Path=/; Secure")),
                )
                compose.setContent {
                    TachiyomiPreviewTheme { Navigator(WebViewScreen(site.toString(), "Ordinary")) }
                }
                openClearMenu()
                compose.onNode(isDialog()).assertDoesNotExist()
                withTimeout(10_000) { while (network.cookieJar.loadForRequest(site).isNotEmpty()) delay(20) }
                assertEquals(null, Injekt.get<SyncSecureStore>().read(CLEAR_KEY))
            } finally {
                fixture.setWebProxy(context, null)
            }
        }
    }

    private fun openClearMenu() {
        compose.onNodeWithContentDescription(
            compose.activity.getString(MR.strings.action_menu_overflow_description.resourceId),
        ).performClick()
        compose.onNodeWithText(compose.activity.getString(MR.strings.pref_clear_cookies.resourceId)).performClick()
    }

    private class MenuHome : Screen() {
        @Composable
        override fun Content() = Text(HOME)
    }

    private companion object {
        const val HOME = "CCC clear fixture home"
        const val KEYS = "['accessToken','refreshToken','userId','isTaskSign']"
        const val CLEAR_KEY = "source-session.android.ccc-clear.v1"
        const val PREFS = "s3-ccc-menu-fixture"
    }
}

class AndroidCreativeComicPendingBrowserInstrumentationTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun pendingClearStopsTheProductionBrowserEntryBeforeCreatingWebView() {
        compose.waitUntil(10_000) {
            CreativeComicAndroidClient.clearAdmissionStatus == ClearAdmissionStatus.Pending &&
                Injekt.get<NetworkHelper>().sessions.status == AndroidCookieSessionStatus.Ready
        }
        val adjacentOrigin = "https://www.creative-comic.tw:4443/".toHttpUrl()
        assertTrue(CreativeComicAndroidClient.allowsBrowserUrl(adjacentOrigin))
        compose.setContent {
            TachiyomiPreviewTheme {
                WebViewScreenContent(
                    onNavigateUp = {},
                    initialTitle = "CCC",
                    url = "https://www.creative-comic.tw/",
                    onShare = {},
                    onOpenInBrowser = {},
                    onClearCookies = {},
                    nativeWebViewFactory = { error("Pending CCC source created a native browser") },
                )
            }
        }
        compose.onNodeWithText(
            compose.activity.getString(SourceSessionMR.strings.source_session_recovery_pending.resourceId),
        )
            .assertIsDisplayed()
    }
}
