package eu.kanade.tachiyomi.data.sync

import android.content.Context
import android.webkit.WebView
import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.platform.app.InstrumentationRegistry
import androidx.webkit.Profile
import androidx.webkit.WebViewCompat
import cafe.adriel.voyager.navigator.CurrentScreen
import cafe.adriel.voyager.navigator.Navigator
import eu.kanade.presentation.theme.TachiyomiPreviewTheme
import eu.kanade.presentation.util.Screen
import eu.kanade.presentation.webview.WebViewScreenContent
import eu.kanade.tachiyomi.extension.ExtensionManager
import eu.kanade.tachiyomi.extension.util.CreativeComicAndroidClient
import eu.kanade.tachiyomi.extension.util.ExtensionInstallReceiver
import eu.kanade.tachiyomi.network.CookieKey
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.online.HttpSource
import eu.kanade.tachiyomi.ui.browse.source.browse.BrowseSourceScreen
import eu.kanade.tachiyomi.ui.webview.WebViewScreen
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import mihon.domain.sync.security.SyncSecureStore
import okhttp3.HttpUrl.Companion.toHttpUrl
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
import uy.kohesive.injekt.api.addFactory
import uy.kohesive.injekt.api.get
import java.io.IOException
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume

class AndroidCreativeComicBrowserReturnInstrumentationTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun reloadingAnExpiredManagedTokenKeepsTheFixedPluginsOriginalExpiryCheck() = runBlocking<Unit> {
        compose.waitUntil(10_000) {
            CreativeComicAndroidClient.clearAdmissionStatus == CreativeComicAndroidClient.ClearAdmissionStatus.Ready
        }
        val store = Injekt.get<SyncSecureStore>()
        val before = store.read(AndroidCreativeComicReturnStorage.KEY)
        val raw = AndroidCreativeComicReturnStorage.encode(
            expiredToken(),
            "expired",
            System.currentTimeMillis() - 60_000,
        )
        assertTrue(store.compareAndSet(AndroidCreativeComicReturnStorage.KEY, before, raw))
        val fixture = AndroidCreativeComicStorageContractInstrumentationTest()
        try {
            val failure = runCatching {
                fixture.exerciseSignedFixture(null) { _, _ -> error("Expired token reached the website phase") }
            }.exceptionOrNull()
            assertEquals("token过期，请到WebView重新登录", failure?.message)
            assertTrue(fixture.accountFixture.requests.isEmpty())
            assertTrue(fixture.accountFixture.accountRequests.isEmpty())
        } finally {
            assertTrue(store.compareAndSet(AndroidCreativeComicReturnStorage.KEY, raw, before))
        }
    }

    @Test
    fun returningFromTheNativeWebsiteResumesTheSameBrowseStackWithTheNewAccount() = runBlocking<Unit> {
        compose.waitUntil(10_000) {
            CreativeComicAndroidClient.clearAdmissionStatus == CreativeComicAndroidClient.ClearAdmissionStatus.Ready
        }
        val declaration = Injekt.get<AndroidCreativeComicReturnContracts>()
        val contract = AndroidCreativeComicReturnContract(
            setOf(
                SITE.toHttpUrl(),
                "https://api.creative-comic.tw/book".toHttpUrl(),
                "https://api.creative-comic.tw/book/chapter/image/fixture-page".toHttpUrl(),
            ),
            setOf(CookieKey("sid", "api.creative-comic.tw", "/")),
        )
        Injekt.addFactory<AndroidCreativeComicReturnContracts> { AndroidCreativeComicReturnContracts { contract } }
        val store = Injekt.get<SyncSecureStore>()
        val before = store.read(AndroidCreativeComicReturnStorage.KEY)
        val fixture = AndroidCreativeComicStorageContractInstrumentationTest()
        try {
            fixture.exerciseSignedFixture(null) { original, _ ->
                val values = fixture.accountFixture
                val peer = AtomicReference<WebView?>()
                val browse = BrowseSourceScreen(original.id, null)
                var navigation: Navigator? = null
                compose.setContent {
                    TachiyomiPreviewTheme {
                        Navigator(browse) { navigator ->
                            navigation = navigator
                            val current = navigator.lastItem
                            if (current is WebViewScreen) {
                                current.Content { context -> fixturePage(context, values.tokenB, peer) }
                            } else {
                                CurrentScreen()
                            }
                        }
                    }
                }
                try {
                    compose.waitUntil(15_000) { values.requests.size >= 2 }
                    compose.onNodeWithText(
                        compose.activity.getString(MR.strings.action_open_in_web_view.resourceId),
                    ).performClick()
                    compose.waitUntil(15_000) { peer.get() != null }
                    compose.waitForIdle()
                    withTimeout(15_000) {
                        while (peer.get() == null || evaluate(peer.get()!!, "localStorage.getItem('accessToken')") !=
                            JSONObject.quote(values.tokenB)
                        ) {
                            delay(20)
                        }
                    }
                    val beforeReturn = values.requests.size
                    compose.onNodeWithText(
                        compose.activity.getString(SourceSessionMR.strings.desktop_source_browser_return.resourceId),
                    ).performClick()
                    compose.waitUntil(15_000) {
                        navigation?.lastItem === browse && values.requests.drop(beforeReturn).any {
                            it.headers["Authorization"] == "Bearer ${values.tokenB}"
                        }
                    }
                    assertTrue(navigation?.lastItem === browse)
                    val resumed = values.requests.drop(beforeReturn).filter { it.url.encodedPath == "/book" }
                    assertEquals("The original browse Pager must reload exactly once", 1, resumed.size)
                    assertEquals("Bearer ${values.tokenB}", resumed.single().headers["Authorization"])
                    assertTrue(runCatching { original.getPopularManga(1) }.exceptionOrNull() is IOException)
                } finally {
                    compose.runOnIdle { compose.activity.setContentView(android.widget.FrameLayout(compose.activity)) }
                }
                false
            }
        } finally {
            Injekt.addFactory<AndroidCreativeComicReturnContracts> { declaration }
            val raw = store.read(AndroidCreativeComicReturnStorage.KEY)
            if (raw != before) assertTrue(store.compareAndSet(AndroidCreativeComicReturnStorage.KEY, raw, before))
        }
    }

    @Test
    fun failedCandidatePreparationKeepsTheOriginalAccountAndRetriesInIsolation() =
        failedCandidatePreparation(AndroidCreativeComicReturnStorage.KEY, retry = true)

    @Test
    fun failedCandidateJournalKeepsTheOriginalAccountAndAllowsSystemBack() =
        failedCandidatePreparation("source-session.android.ccc-candidate.v1", retry = false)

    private fun failedCandidatePreparation(failedKey: String, retry: Boolean) = runBlocking<Unit> {
        compose.waitUntil(10_000) {
            CreativeComicAndroidClient.clearAdmissionStatus == CreativeComicAndroidClient.ClearAdmissionStatus.Ready
        }
        val declaration = Injekt.get<AndroidCreativeComicReturnContracts>()
        val store = Injekt.get<SyncSecureStore>()
        val before = store.read(AndroidCreativeComicReturnStorage.KEY)
        val contract = AndroidCreativeComicReturnContract(
            setOf(SITE.toHttpUrl(), "https://api.creative-comic.tw/book".toHttpUrl()),
            setOf(CookieKey("sid", "api.creative-comic.tw", "/")),
        )
        val reads = AtomicInteger()
        val fixture = AndroidCreativeComicStorageContractInstrumentationTest()
        Injekt.addFactory<AndroidCreativeComicReturnContracts> { AndroidCreativeComicReturnContracts { contract } }
        try {
            fixture.exerciseSignedFixture(null) { original, _ ->
                val failingStore = object : SyncSecureStore by store {
                    override suspend fun read(key: String): String? {
                        if (key == failedKey) {
                            reads.incrementAndGet()
                            throw IOException("Synthetic candidate preparation read failure")
                        }
                        return store.read(key)
                    }
                }
                Injekt.addFactory<SyncSecureStore> { failingStore }
                val peer = AtomicReference<WebView?>()
                val home = PreparationHome()
                var navigation: Navigator? = null
                compose.setContent {
                    TachiyomiPreviewTheme {
                        Navigator(home) { navigator ->
                            navigation = navigator
                            val current = navigator.lastItem
                            if (current is WebViewScreen) {
                                current.Content { context -> fixturePage(context, fixture.accountFixture.tokenB, peer) }
                            } else {
                                CurrentScreen()
                            }
                        }
                    }
                }
                try {
                    compose.runOnIdle { navigation!!.push(WebViewScreen(SITE, "CCC preparation fixture", original.id)) }
                    compose.waitUntil(15_000) { reads.get() > 0 }
                    compose.waitUntil(15_000) {
                        peer.get() != null || compose.onAllNodes(
                            androidx.compose.ui.test.hasText(
                                compose.activity.getString(
                                    SourceSessionMR.strings.source_session_ccc_prepare_failed.resourceId,
                                ),
                            ),
                        ).fetchSemanticsNodes().isNotEmpty()
                    }
                    compose.waitForIdle()
                    assertEquals(
                        "Preparation failure must never construct the ordinary-profile webpage",
                        null,
                        peer.get(),
                    )
                    assertEquals(before, store.read(AndroidCreativeComicReturnStorage.KEY))
                    assertTrue(fixture.accountFixture.accountRequests.isEmpty())
                    assertEquals("alpha-key", original.getImageUrl(Page(0, "fixture-page")).substringAfter('#'))
                    assertEquals(
                        "Bearer ${fixture.accountFixture.tokenA}",
                        fixture.accountFixture.requests.last().headers["Authorization"],
                    )
                    compose.onNodeWithText(
                        compose.activity.getString(
                            SourceSessionMR.strings.source_session_ccc_prepare_failed.resourceId,
                        ),
                    ).assertIsDisplayed()
                    Injekt.addFactory<SyncSecureStore> { store }
                    if (retry) {
                        compose.onNodeWithText(
                            compose.activity.getString(MR.strings.action_retry.resourceId),
                        ).performClick()
                        compose.waitUntil(15_000) { peer.get() != null }
                        assertTrue(
                            withContext(Dispatchers.Main) {
                                WebViewCompat.getProfile(peer.get()!!).name.startsWith("mihon-ccc-candidate-")
                            },
                        )
                    } else {
                        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
                        compose.waitUntil(15_000) { navigation?.lastItem === home }
                        assertEquals(null, peer.get())
                    }
                } finally {
                    Injekt.addFactory<SyncSecureStore> { store }
                    compose.runOnIdle { compose.activity.setContentView(android.widget.FrameLayout(compose.activity)) }
                }
                false
            }
        } finally {
            Injekt.addFactory<SyncSecureStore> { store }
            Injekt.addFactory<AndroidCreativeComicReturnContracts> { declaration }
        }
    }

    @Test
    fun nativeReturnCommitsTheCandidateAndTheFixedPluginReadsItsProtectedImage() = exercise(Outcome.Return)

    @Test
    fun missingReturnDeclarationKeepsTheOrdinaryWebsiteAndLimitedNotice() = runBlocking<Unit> {
        compose.waitUntil(10_000) {
            CreativeComicAndroidClient.clearAdmissionStatus == CreativeComicAndroidClient.ClearAdmissionStatus.Ready
        }
        val declaration = Injekt.get<AndroidCreativeComicReturnContracts>()
        val fixture = AndroidCreativeComicStorageContractInstrumentationTest()
        Injekt.addFactory<AndroidCreativeComicReturnContracts> { AndroidCreativeComicReturnContracts { null } }
        try {
            fixture.exerciseSignedFixture(null) { original, _ ->
                val peer = AtomicReference<WebView?>()
                compose.setContent {
                    TachiyomiPreviewTheme {
                        WebViewScreenContent(
                            onNavigateUp = {},
                            initialTitle = "CCC limited website fixture",
                            url = SITE,
                            sourceId = original.id,
                            onShare = {},
                            onOpenInBrowser = {},
                            onClearCookies = {},
                            nativeWebViewFactory = { context ->
                                object : WebView(context) {
                                    override fun loadUrl(url: String, additionalHttpHeaders: Map<String, String>) =
                                        loadUrl(url)

                                    override fun loadUrl(url: String) {
                                        loadDataWithBaseURL(
                                            SITE,
                                            "<html>Ordinary CCC website</html>",
                                            "text/html",
                                            "UTF-8",
                                            null,
                                        )
                                    }
                                }.also { peer.set(it) }
                            },
                        )
                    }
                }
                try {
                    compose.waitUntil(15_000) { peer.get() != null }
                    assertEquals(
                        Profile.DEFAULT_PROFILE_NAME,
                        withContext(Dispatchers.Main) { WebViewCompat.getProfile(peer.get()!!).name },
                    )
                    compose.onNodeWithText(
                        compose.activity.getString(
                            SourceSessionMR.strings.source_session_ccc_return_limited.resourceId,
                        ),
                    ).assertIsDisplayed()
                } finally {
                    compose.runOnIdle { compose.activity.setContentView(android.widget.FrameLayout(compose.activity)) }
                }
                false
            }
        } finally {
            Injekt.addFactory<AndroidCreativeComicReturnContracts> { declaration }
        }
    }

    @Test
    fun cancellingTheNativeCandidateKeepsTheOriginalAccountAndPublishesNothing() = exercise(Outcome.Cancel)

    @Test
    fun expiredNativeCandidateKeepsTheOriginalAccountAndPublishesNothing() = exercise(Outcome.Expired)

    @Test
    fun replacingTheExtensionInvalidatesTheNativeCandidateBeforeProofOrPublication() = exercise(Outcome.Replaced)

    @Test
    fun undeclaredCandidateCookieKeepsTheOriginalAccountAndPublishesNothing() = exercise(Outcome.UnexpectedCookie)

    private enum class Outcome { Return, Cancel, Expired, Replaced, UnexpectedCookie }

    private fun exercise(outcome: Outcome) = runBlocking<Unit> {
        compose.waitUntil(10_000) {
            CreativeComicAndroidClient.clearAdmissionStatus == CreativeComicAndroidClient.ClearAdmissionStatus.Ready
        }
        val declaration = Injekt.get<AndroidCreativeComicReturnContracts>()
        val fixture = AndroidCreativeComicStorageContractInstrumentationTest()
        val store = Injekt.get<SyncSecureStore>()
        val before = store.read(AndroidCreativeComicReturnStorage.KEY)
        assertEquals("Use a fresh isolated fixture environment", null, before)
        val contract = AndroidCreativeComicReturnContract(
            setOf(
                SITE.toHttpUrl(),
                "https://api.creative-comic.tw/".toHttpUrl(),
                "https://api.creative-comic.tw/book".toHttpUrl(),
                "https://api.creative-comic.tw/book/chapter/image/fixture-page".toHttpUrl(),
            ),
            setOf(CookieKey("sid", "api.creative-comic.tw", "/")),
        )
        Injekt.addFactory<AndroidCreativeComicReturnContracts> { AndroidCreativeComicReturnContracts { contract } }
        try {
            fixture.exerciseSignedFixture(null) { original, network ->
                val sourceManager = Injekt.get<SourceManager>()
                val cachedClient = original.client
                val values = fixture.accountFixture
                val candidateToken = if (outcome == Outcome.Expired) expiredToken() else values.tokenB
                val candidateCookie = if (outcome == Outcome.UnexpectedCookie) {
                    "document.cookie='unexpected_auth=synthetic; Path=/; Secure';"
                } else {
                    ""
                }
                val peer = AtomicReference<WebView?>()
                val open = mutableStateOf(true)
                val returned = mutableStateOf(false)
                compose.setContent {
                    TachiyomiPreviewTheme {
                        if (open.value) {
                            WebViewScreenContent(
                                onNavigateUp = {
                                    returned.value = true
                                    open.value = false
                                },
                                initialTitle = "CCC local fixture",
                                url = SITE,
                                sourceId = original.id,
                                onShare = {},
                                onOpenInBrowser = {},
                                onClearCookies = {},
                                headers = original.headers.toMap(),
                                nativeWebViewFactory = { context ->
                                    object : WebView(context) {
                                        override fun loadUrl(url: String, additionalHttpHeaders: Map<String, String>) {
                                            loadUrl(url)
                                        }

                                        override fun loadUrl(url: String) {
                                            check(url.toHttpUrl() == SITE.toHttpUrl())
                                            loadDataWithBaseURL(
                                                SITE,
                                                "<html><body>Local account-b fixture<script>" +
                                                    "localStorage.setItem('accessToken', ${JSONObject.quote(
                                                        candidateToken,
                                                    )});" +
                                                    "$candidateCookie</script></body></html>",
                                                "text/html",
                                                "UTF-8",
                                                null,
                                            )
                                        }
                                    }.also { peer.set(it) }
                                },
                            )
                        }
                    }
                }
                try {
                    compose.waitUntil(15_000) { peer.get() != null }
                    compose.waitForIdle()
                    android.util.Log.i("CccBrowserReturnFixture", "candidate-native-ready outcome=$outcome")
                    withTimeout(15_000) {
                        while (peer.get() == null || evaluate(peer.get()!!, "localStorage.getItem('accessToken')") !=
                            JSONObject.quote(candidateToken)
                        ) {
                            delay(20)
                        }
                    }
                    android.util.Log.i("CccBrowserReturnFixture", "candidate-token-visible outcome=$outcome")
                    val browserUserAgent = withContext(Dispatchers.Main) { peer.get()!!.settings.userAgentString }
                    assertEquals(
                        "The native webpage must use the source-declared User-Agent",
                        original.headers["User-Agent"],
                        browserUserAgent,
                    )
                    assertTrue(
                        withContext(Dispatchers.Main) {
                            WebViewCompat.getProfile(peer.get()!!).name.startsWith("mihon-ccc-candidate-")
                        },
                    )
                    fixture.evaluateStorage(
                        compose.activity,
                        SITE,
                        expression = "localStorage.getItem('accessToken') === ${JSONObject.quote(values.tokenA)}",
                    )
                    assertEquals("The original plugin must still own account A before return", 1, values.requests.size)
                    assertEquals("Bearer ${values.tokenA}", values.requests.single().headers["Authorization"])
                    if (outcome == Outcome.Cancel) {
                        compose.runOnIdle { open.value = false }
                    } else {
                        if (outcome == Outcome.Replaced) {
                            ExtensionInstallReceiver.notifyReplaced(
                                compose.activity,
                                CreativeComicAndroidClient.PACKAGE,
                            )
                            withTimeout(10_000) {
                                while (Injekt.get<ExtensionManager>().sourceSessionTrust(original).trusted) delay(20)
                            }
                        }
                        compose.onNodeWithText(
                            compose.activity.getString(
                                SourceSessionMR.strings.desktop_source_browser_return.resourceId,
                            ),
                        ).performClick()
                        if (outcome == Outcome.Return) {
                            compose.waitUntil(15_000) { returned.value }
                        } else {
                            compose.waitUntil(15_000) {
                                compose.onAllNodes(
                                    androidx.compose.ui.test.hasText(
                                        compose.activity.getString(
                                            SourceSessionMR.strings.desktop_source_browser_return_failed.resourceId,
                                        ),
                                    ),
                                ).fetchSemanticsNodes().isNotEmpty()
                            }
                        }
                    }
                    if (outcome == Outcome.Return) {
                        val replacement = currentReplacement(sourceManager, original)
                        assertNotSame(original, replacement)
                        assertTrue(replacement.getPopularManga(1).mangas.isEmpty())
                        assertEquals("beta-key", replacement.getImageUrl(Page(0, "fixture-page")).substringAfter('#'))
                        assertEquals(
                            List(2) {
                                "Bearer ${values.tokenB}"
                            },
                            values.requests.takeLast(2).map { it.headers["Authorization"] },
                        )
                        assertEquals(List(3) { "sid=fixture" }, values.requests.map { it.headers["Cookie"] })
                        assertEquals(1, values.accountRequests.size)
                        assertEquals(null, values.accountRequests.single().headers["Cookie"])
                        assertEquals(browserUserAgent, values.accountRequests.single().headers["User-Agent"])
                        assertTrue(values.requests.all { it.headers["User-Agent"] == browserUserAgent })
                        assertEquals(true to values.tokenB, AndroidCreativeComicReturnStorage.read())
                        val count = values.requests.size
                        assertTrue(runCatching { original.getPopularManga(1) }.exceptionOrNull() is IOException)
                        assertTrue(
                            runCatching {
                                cachedClient.newCall(
                                    Request.Builder().url("https://api.creative-comic.tw/book").build(),
                                ).execute().close()
                            }.exceptionOrNull() is IOException,
                        )
                        assertEquals(count, values.requests.size)
                        // A genuine extension reload reopens the durable group, independently of the first replacement.
                        ExtensionInstallReceiver.notifyReplaced(compose.activity, CreativeComicAndroidClient.PACKAGE)
                        val reloaded = currentReplacement(sourceManager, replacement)
                        assertEquals("beta-key", reloaded.getImageUrl(Page(0, "fixture-page")).substringAfter('#'))
                        assertEquals("Bearer ${values.tokenB}", values.requests.last().headers["Authorization"])
                        var cleared = false
                        AndroidCreativeComicSessionOperations.mutex.withLock {
                            val gate = CreativeComicAndroidClient.requestGate
                            assertTrue(gate.closeAndAwait())
                            try {
                                Injekt.get<ExtensionManager>().replaceCreativeComicAfterClear(
                                    finish = { authorize -> cleared = authorize {} },
                                ) { isCurrent, write ->
                                    AndroidCreativeComicSiteStorage.clear(compose.activity, write, isCurrent) &&
                                        AndroidCreativeComicReturnStorage.clear()
                                }
                            } finally {
                                gate.reopen()
                            }
                        }
                        assertTrue(cleared)
                        assertEquals(false to null, AndroidCreativeComicReturnStorage.read())
                        val anonymous = currentReplacement(sourceManager, reloaded)
                        anonymous.getPopularManga(1)
                        assertEquals(null, values.requests.last().headers["Authorization"])
                        fixture.evaluateStorage(
                            compose.activity,
                            SITE,
                            expression = "(() => { localStorage.setItem('accessToken', " +
                                "${JSONObject.quote(values.tokenA)}); return true; })()",
                        )
                        ExtensionInstallReceiver.notifyReplaced(compose.activity, CreativeComicAndroidClient.PACKAGE)
                        val nativeLogin = currentReplacement(sourceManager, anonymous)
                        assertEquals("alpha-key", nativeLogin.getImageUrl(Page(0, "fixture-page")).substringAfter('#'))
                        assertEquals("Bearer ${values.tokenA}", values.requests.last().headers["Authorization"])
                    } else {
                        assertFalse(returned.value)
                        assertEquals(before, store.read(AndroidCreativeComicReturnStorage.KEY))
                        assertEquals(0, values.accountRequests.size)
                        val active = if (outcome ==
                            Outcome.Replaced
                        ) {
                            currentReplacement(sourceManager, original)
                        } else {
                            original
                        }
                        assertEquals("alpha-key", active.getImageUrl(Page(0, "fixture-page")).substringAfter('#'))
                        assertEquals("Bearer ${values.tokenA}", values.requests.last().headers["Authorization"])
                    }
                } finally {
                    compose.runOnIdle { open.value = false }
                }
                false
            }
        } finally {
            Injekt.addFactory<AndroidCreativeComicReturnContracts> { declaration }
            val current = store.read(AndroidCreativeComicReturnStorage.KEY)
            if (current !=
                before
            ) {
                assertTrue(store.compareAndSet(AndroidCreativeComicReturnStorage.KEY, current, before))
            }
        }
    }

    private suspend fun currentReplacement(manager: SourceManager, old: HttpSource): HttpSource = withTimeout(15_000) {
        while (manager.get(old.id) === old || manager.get(old.id) !is HttpSource) delay(20)
        manager.get(old.id) as HttpSource
    }

    private fun fixturePage(context: Context, token: String, peer: AtomicReference<WebView?>): WebView =
        object : WebView(context) {
            override fun loadUrl(url: String, additionalHttpHeaders: Map<String, String>) = loadUrl(url)

            override fun loadUrl(url: String) {
                check(url.toHttpUrl() == SITE.toHttpUrl())
                loadDataWithBaseURL(
                    SITE,
                    "<html><body>Local account-b fixture<script>" +
                        "localStorage.setItem('accessToken', ${JSONObject.quote(token)});</script></body></html>",
                    "text/html",
                    "UTF-8",
                    null,
                )
            }
        }.also { peer.set(it) }

    private suspend fun evaluate(view: WebView, script: String): String = withContext(Dispatchers.Main) {
        suspendCancellableCoroutine { continuation ->
            view.evaluateJavascript(script) { if (continuation.isActive) continuation.resume(it) }
        }
    }

    private fun expiredToken(): String {
        val payload = """{"sub":"expired","exp":${System.currentTimeMillis() / 1000 - 60}}"""
        return "fixture.${Base64.getUrlEncoder().withoutPadding().encodeToString(
            payload.encodeToByteArray(),
        )}.synthetic"
    }

    private companion object {
        const val SITE = "https://www.creative-comic.tw/"
    }

    private class PreparationHome : Screen() {
        @Composable
        override fun Content() = Text("CCC preparation fixture home")
    }
}
