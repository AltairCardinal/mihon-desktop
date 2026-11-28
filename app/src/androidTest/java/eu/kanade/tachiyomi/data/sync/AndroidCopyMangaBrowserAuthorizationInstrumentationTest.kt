package eu.kanade.tachiyomi.data.sync

import android.content.SharedPreferences
import android.view.ContextThemeWrapper
import android.webkit.CookieManager
import androidx.core.content.ContextCompat
import androidx.preference.EditTextPreference
import androidx.preference.PreferenceManager
import androidx.preference.PreferenceScreen
import androidx.preference.SwitchPreferenceCompat
import androidx.test.platform.app.InstrumentationRegistry
import androidx.webkit.CookieManagerCompat
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import eu.kanade.domain.extension.interactor.TrustExtension
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.data.preference.SharedPreferencesDataStore
import eu.kanade.tachiyomi.extension.ExtensionManager
import eu.kanade.tachiyomi.extension.util.ExtensionLoader
import eu.kanade.tachiyomi.network.AndroidCookieExportResult
import eu.kanade.tachiyomi.network.AndroidCookieSessionStatus
import eu.kanade.tachiyomi.network.CookieKey
import eu.kanade.tachiyomi.network.CookieScope
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.network.SessionCookieSameSite
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.online.HttpSource
import eu.kanade.tachiyomi.ui.browse.extension.details.AndroidSourcePreferencesAdapter
import eu.kanade.tachiyomi.ui.webview.clearSourceBrowserCookies
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import tachiyomi.domain.source.service.SourceManager
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.net.InetAddress
import java.security.MessageDigest
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

class AndroidCopyMangaBrowserAuthorizationInstrumentationTest {
    @Test
    fun signedPluginUsesOnlyTheCurrentWebsiteCookieOnItsConfiguredApi(): Unit = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("copyMangaFixture") == "enabled")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val cacheDir = checkNotNull(context.externalCacheDir)
        val apk = File(cacheDir, "tachiyomi-zh.copymanga-v1.6.87.apk")
        val sha = MessageDigest.getInstance("SHA-256").digest(apk.readBytes()).joinToString("") { "%02x".format(it) }
        assertEquals("b05df0a61a305cf7025c99a277767d192a253437c34f7b0f69a58527c67cf298", sha)
        assertNull(ExtensionLoader.getExtensionPackageInfoFromPkgName(context, PACKAGE))

        val network = Injekt.get<NetworkHelper>()
        val sourceManager = Injekt.get<SourceManager>()
        val extensionManager = Injekt.get<ExtensionManager>()
        withTimeout(15_000) { while (network.sessions.status != AndroidCookieSessionStatus.Ready) delay(10) }

        val requests = LinkedBlockingQueue<RecordedRequest>()
        val dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests.add(request)
                return when (request.url.queryParameter("mode")) {
                    "reject", "selection-reject" -> MockResponse(code = 401, body = PAYLOAD)
                    "redirect" -> MockResponse.Builder().code(302)
                        .addHeader("Location", "https://$OTHER_HOST/redirected").build()
                    else -> MockResponse.Builder().code(200)
                        .addHeader("Cache-Control", "no-store").body(PAYLOAD).build()
                }
            }
        }
        val trust = Injekt.get<SourcePreferences>().trustedExtensions()
        val originalTrust = trust.get()
        val trustWasSet = trust.isSet()
        AndroidSignedSourceLoopback(cacheDir, network, setOf(API, OTHER_HOST), dispatcher).use { loopback ->
            var installed = false
            try {
                loopback.installRoutes()
                Injekt.get<TrustExtension>().trust(PACKAGE, 87L, SIGNER)
                installed = ExtensionLoader.installPrivateExtensionFile(context, apk)
                assertTrue(installed)
                val source = withTimeout(15_000) {
                    var source = sourceManager.get(SOURCE_ID) as? HttpSource
                    while (source == null) {
                        delay(20)
                        source = sourceManager.get(SOURCE_ID) as? HttpSource
                    }
                    source
                }
                assertTrue(extensionManager.sourceSessionTrust(source).trusted)
                val tokenProvider = source.javaClass.classLoader!!.loadClass("$PACKAGE.special.TokenProvider")
                val preferences = tokenProvider.getMethod("getPreferences").invoke(
                    tokenProvider.getField("INSTANCE").get(null),
                ) as SharedPreferences
                assertTrue(
                    preferences.edit().putBoolean(ENABLE, false).remove(PLUGIN_TOKEN).remove(WEBSITE_ACCOUNT).commit(),
                )
                exerciseWebsiteSession(source, preferences, network, requests)
                assertTrue(loopback.deniedRoutes.isEmpty())
            } finally {
                setWebsiteCookie(null)
                if (installed) ExtensionLoader.uninstallPrivateExtension(context, PACKAGE)
                if (trustWasSet) trust.set(originalTrust) else trust.delete()
            }
        }
    }

    private suspend fun exerciseWebsiteSession(
        source: HttpSource,
        preferences: SharedPreferences,
        network: NetworkHelper,
        requests: LinkedBlockingQueue<RecordedRequest>,
    ) {
        val search = source.javaClass.getDeclaredMethod(
            "searchMangaRequest",
            Int::class.javaPrimitiveType,
            String::class.java,
            FilterList::class.java,
        ).apply { isAccessible = true }
        val request = search.invoke(source, 1, "mihon-fixture", source.getFilterList()) as Request
        assertEquals(API, request.url.host)
        assertTrue(request.url.isHttps)

        fun execute(mode: String, needsRejection: Boolean = false): List<RecordedRequest> {
            val target = request.url.newBuilder().setQueryParameter("mode", mode).build()
            val result = runCatching {
                source.client.newCall(request.newBuilder().url(target).build()).execute().close()
            }
            if (!needsRejection) result.getOrThrow()
            val observed = buildList<RecordedRequest> {
                requests.drainTo(this)
            }
            val matching = observed.filter {
                it.url.queryParameter("mode") == mode || (mode == "redirect" && it.url.host == OTHER_HOST)
            }
            val routes = observed.map { "${it.url.host}${it.url.encodedPath}:${it.url.queryParameter("mode")}" }
            assertTrue(
                "No signed request for $mode reached the TLS fixture. Observed routes $routes",
                matching.isNotEmpty(),
            )
            return matching
        }
        fun authorization(mode: String, expected: String?, needsRejection: Boolean = false) {
            execute(mode, needsRejection).forEach { assertEquals(expected, it.headers["Authorization"]) }
        }

        setWebsiteCookie(null)
        authorization("blank", null)

        setWebsiteCookie("website-fixture-one")
        val login = enableWebsiteBrowsing(source, preferences)
        assertWebsiteCookieShape(network)
        execute("website").forEach { websiteRequest ->
            assertEquals("Token website-fixture-one", websiteRequest.headers["Authorization"])
            assertTrue(websiteRequest.headers["Cache-Control"].orEmpty().contains("no-store"))
        }
        assertNull(preferences.getString(PLUGIN_TOKEN, null))

        authorization("reject", "Token website-fixture-one", needsRejection = true)
        authorization("rejected", null)
        assertNull(preferences.getString(PLUGIN_TOKEN, null))

        setWebsiteCookie("website-fixture-two")
        val (apiRequests, redirectedRequests) = execute("redirect").partition { it.url.host == API }
        assertTrue(apiRequests.isNotEmpty())
        apiRequests.forEach { assertEquals("Token website-fixture-two", it.headers["Authorization"]) }
        assertTrue(redirectedRequests.isNotEmpty())
        redirectedRequests.forEach {
            assertEquals(OTHER_HOST, it.url.host)
            assertNull(it.headers["Authorization"])
        }

        assertTrue(
            preferences.edit().putString("v2.pref.web_view_link", "custom")
                .putString("v2.pref.web_view_link_custom", "https://$OTHER_HOST").commit(),
        )
        authorization("custom-website-configuration", null)
        assertTrue(preferences.edit().remove("v2.pref.web_view_link").remove("v2.pref.web_view_link_custom").commit())

        assertTrue(preferences.edit().putString(PLUGIN_TOKEN, "expired:").commit())
        authorization("legacy-expired", null)
        assertEquals("expired:", preferences.getString(PLUGIN_TOKEN, null))

        exerciseWebsiteSelection(source, preferences, network, ::authorization)

        assertTrue(preferences.edit().putString(PLUGIN_TOKEN, "independent-api-fixture").commit())
        authorization("manual", "Token independent-api-fixture")
        clearSourceBrowserCookies(network, WEBSITE)
        authorization("manual-after-website-clear", "Token independent-api-fixture")
        assertEquals("independent-api-fixture", preferences.getString(PLUGIN_TOKEN, null))

        assertTrue(preferences.edit().remove(PLUGIN_TOKEN).commit())
        authorization("website-cleared", null)

        setWebsiteCookie("website-fixture-three", lax = true)
        authorization("website-relogged", "Token website-fixture-three")
        clearSourceBrowserCookies(network, WEBSITE)
        authorization("clear-without-manual-token", null)

        setWebsiteCookie("website-fixture-four")
        withContext(Dispatchers.Main) { login.performClick() }
        assertEquals(false, preferences.getBoolean(ENABLE, true))
        authorization("login-disabled", null)
        assertTrue(requests.isEmpty())
    }

    private suspend fun exerciseWebsiteSelection(
        source: HttpSource,
        preferences: SharedPreferences,
        network: NetworkHelper,
        authorization: (String, String?, Boolean) -> Unit,
    ) {
        val selected = withContext(Dispatchers.Main) {
            val screen = preferenceScreen(source, preferences)
            val selected = screen.findPreference<SwitchPreferenceCompat>(WEBSITE_ACCOUNT)
            assertTrue(
                "An existing plugin token needs a reversible website account choice",
                selected?.isVisible == true,
            )
            checkNotNull(selected).performClick()
            assertTrue(selected.isChecked)
            selected
        }
        assertEquals("expired:", preferences.getString(PLUGIN_TOKEN, null))
        authorization("selection-website", "Token website-fixture-two", false)
        assertTrue(preferences.edit().putString(PLUGIN_TOKEN, "new-manual-fixture").commit())
        authorization("selection-reject", "Token website-fixture-two", true)
        assertEquals("new-manual-fixture", preferences.getString(PLUGIN_TOKEN, null))
        clearSourceBrowserCookies(network, WEBSITE)
        authorization("selection-website-cleared", null, false)
        assertEquals("new-manual-fixture", preferences.getString(PLUGIN_TOKEN, null))
        withContext(Dispatchers.Main) { selected.performClick() }
        authorization("selection-restored-manual", "Token new-manual-fixture", false)
        setWebsiteCookie("website-fixture-two")
    }

    private fun assertWebsiteCookieShape(network: NetworkHelper) {
        val root = "https://copy4000.com/".toHttpUrl()
        val scope = CookieScope("host:copy4000.com", setOf(root.host))
        val captured = network.cookieJar.exportDeclaredSession(scope, root, setOf(CookieKey("token", root.host, "/")))
        val attributes = CookieManagerCompat.getCookieInfo(CookieManager.getInstance(), root.toString())
            .map { it.substringAfter(';', "") }
        val cookie = (captured as? AndroidCookieExportResult.Exported)?.snapshot?.cookies?.singleOrNull()
        assertTrue("Expected one declared native Cookie, actual attributes $attributes", cookie != null)
        checkNotNull(cookie)
        assertEquals(false, cookie.hostOnly)
        assertEquals(false, cookie.secure)
        assertEquals(false, cookie.httpOnly)
        assertEquals(SessionCookieSameSite.UNSPECIFIED, cookie.sameSite)
        assertTrue(checkNotNull(cookie.expiresAt) > System.currentTimeMillis())
    }

    private suspend fun enableWebsiteBrowsing(
        source: HttpSource,
        preferences: SharedPreferences,
    ): SwitchPreferenceCompat {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val proxy = ProxyController.getInstance()
        val executor = ContextCompat.getMainExecutor(context)
        return MockWebServer().use { trap ->
            trap.enqueue(MockResponse(code = 502))
            trap.start(InetAddress.getByName("127.0.0.1"), 0)
            withTimeout(10_000) {
                suspendCancellableCoroutine { done ->
                    proxy.setProxyOverride(
                        ProxyConfig.Builder().addProxyRule("http://127.0.0.1:${trap.port}").build(),
                        executor,
                    ) { if (done.isActive) done.resume(Unit) }
                }
            }
            try {
                val login = withContext(Dispatchers.Main) {
                    val screen = preferenceScreen(source, preferences)
                    val login = checkNotNull(screen.findPreference<SwitchPreferenceCompat>(ENABLE))
                    login.performClick()
                    assertTrue(login.isChecked)
                    val manual = checkNotNull(screen.findPreference<EditTextPreference>("v2.key.login_credentials"))
                    assertTrue(manual.isVisible)
                    login
                }
                val request = withContext(Dispatchers.IO) { trap.takeRequest(3, TimeUnit.SECONDS) }
                assertNull("The native V2 WebView attempted to copy the website Cookie", request)
                assertTrue(preferences.getBoolean(ENABLE, false))
                assertNull(preferences.getString(PLUGIN_TOKEN, null))
                login
            } finally {
                withTimeout(10_000) {
                    suspendCancellableCoroutine<Unit> { done ->
                        proxy.clearProxyOverride(executor) { if (done.isActive) done.resume(Unit) }
                    }
                }
            }
        }
    }

    private fun preferenceScreen(source: HttpSource, preferences: SharedPreferences): PreferenceScreen {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val themed = ContextThemeWrapper(context, androidx.appcompat.R.style.Theme_AppCompat)
        val manager = PreferenceManager(themed)
        val screen = manager.createPreferenceScreen(themed)
        manager.preferenceDataStore = SharedPreferencesDataStore(preferences)
        AndroidSourcePreferencesAdapter.setupPreferenceScreen(source, screen)
        return screen
    }

    private suspend fun setWebsiteCookie(value: String?, lax: Boolean = false) = withContext(Dispatchers.Main) {
        suspendCancellableCoroutine<Unit> { done ->
            val manager = CookieManager.getInstance()
            val maxAge = if (value == null) 0 else 3600
            val sameSite = if (lax) "; SameSite=Lax" else ""
            val cookie = "token=${value.orEmpty()}; Domain=copy4000.com; Path=/; Max-Age=$maxAge$sameSite"
            manager.setCookie(WEBSITE.toString(), cookie) {
                check(it)
                if (done.isActive) done.resume(Unit)
            }
        }
    }

    private companion object {
        const val PACKAGE = "eu.kanade.tachiyomi.extension.zh.copymanga"
        const val SIGNER = "896d1ca35175c42baf61b1a157e4354df9568beed4ccc82a03762d1167005e79"
        const val SOURCE_ID = 6_696_312_508_930_833_206L
        const val ENABLE = "v2.key.enable_login"
        const val PLUGIN_TOKEN = "v2.key.copy_manga_token"
        const val WEBSITE_ACCOUNT = "__mihon_copy_manga_prefer_website"
        const val API = "api.copy4000.com"
        const val OTHER_HOST = "copy-redirect.example"
        const val PAYLOAD = """{"code":200,"message":"Fixture","results":{}}"""
        val WEBSITE = "https://www.copy4000.com/".toHttpUrl()
    }
}
