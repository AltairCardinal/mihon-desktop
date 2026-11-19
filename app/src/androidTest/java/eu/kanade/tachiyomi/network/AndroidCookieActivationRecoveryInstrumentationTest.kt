package eu.kanade.tachiyomi.network

import android.content.Context
import android.os.Build
import android.os.Process
import android.webkit.CookieManager
import android.webkit.WebView
import androidx.test.platform.app.InstrumentationRegistry
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewFeature
import eu.kanade.presentation.more.settings.screen.clearWebsiteCookiesForSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import mihon.domain.sync.security.SyncSecureStore
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.IOException
import java.net.InetAddress
import kotlin.coroutines.resume

/**
 * Opt-in Application recovery across real processes. Each scenario starts with fresh isolated data.
 */
class AndroidCookieActivationRecoveryInstrumentationTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val network get() = Injekt.get<NetworkHelper>()
    private val receipts get() = context.getSharedPreferences(RECEIPTS, Context.MODE_PRIVATE)

    @Before
    fun requireIsolatedRunner() {
        val scenario = InstrumentationRegistry.getArguments().getString("h1Activation")
        assumeTrue(scenario in SCENARIOS)
        check(context.packageName == "app.mihon.desktop.fork.dev")
        check(context.applicationContext.javaClass.name == "eu.kanade.tachiyomi.App")
        check(Build.VERSION.SDK_INT == 36)
    }

    @Test
    fun seedDefaultThroughProductionHttp() = runBlocking<Unit> {
        seedDefault()
    }

    private suspend fun seedDefault() {
        ready()
        assertTrue("Use a fresh isolated app data directory", !receipts.contains("seedPID"))
        server().use { server ->
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            assertEquals(401, request(server, "/protected").first)
            assertEquals(204, request(server, "/seed").first)
            assertEquals(200 to "authenticated|dark", request(server, "/protected"))
            assertEquals(200 to "default-session,unmanaged", request(server, "/local/check"))
            val cookies = productionSnapshot().cookies
            assertFixtureGroup(cookies)
            withContext(Dispatchers.IO) { CookieManager.getInstance().flush() }
            val provider = requireNotNull(WebView.getCurrentWebViewPackage())
            assertTrue(
                receipts.edit()
                    .putInt("seedPID", Process.myPid())
                    .putString("providerPackage", provider.packageName)
                    .putString("providerVersion", provider.versionName)
                    .putLong("sidExpiry", requireNotNull(cookies.single { it.key == MANAGED }.expiresAt))
                    .commit(),
            )
        }
    }

    @Test
    fun applicationRestartRestoresDefaultBeforeFirstHttp() = runBlocking<Unit> {
        ready()
        val preceding = receipts.getInt("seedPID", -1)
        assertTrue("The Default seed phase must finish first", preceding > 0)
        assertNotEquals("Application recovery requires a new target process", preceding, Process.myPid())
        val provider = requireNotNull(WebView.getCurrentWebViewPackage())
        assertEquals(receipts.getString("providerPackage", null), provider.packageName)
        assertEquals(receipts.getString("providerVersion", null), provider.versionName)
        // This production read precedes the first HTTP request in this instrumentation phase.
        val cookies = productionSnapshot().cookies
        assertFixtureGroup(cookies)
        assertEquals(receipts.getLong("sidExpiry", -1), cookies.single { it.key == MANAGED }.expiresAt)
        server().use { server ->
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            assertEquals(200 to "authenticated|dark", request(server, "/protected"))
            assertEquals(200 to "default-session,unmanaged", request(server, "/local/check"))
        }
        assertTrue(receipts.edit().putInt("recoveredPID", Process.myPid()).commit())
    }

    @Test
    fun seedDefaultAndPersistMissingNamedProfileRoute() = runBlocking<Unit> {
        seedDefault()
        persistRoute()
    }

    @Test
    fun seedDefaultAndKnownNamedProfileRoute() = runBlocking<Unit> {
        seedDefault()
        seedKnownNamedProfile()
        persistRoute()
    }

    @Test
    fun seedNamedProfileWithWrongProviderVersion() = runBlocking<Unit> {
        seedDefault()
        seedKnownNamedProfile()
        persistRoute(providerVersionOffset = 1)
    }

    private suspend fun seedKnownNamedProfile() = withContext(Dispatchers.Main.immediate) {
        assertTrue(WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE))
        val manager = ProfileStore.getInstance().getOrCreateProfile(PROFILE_NAME).cookieManager
        for (line in listOf("$SID=named-session; HttpOnly", "$THEME=dark")) {
            val accepted = withTimeout(5_000) {
                suspendCancellableCoroutine { continuation ->
                    manager.setCookie("https://$HOST/", "$line; Path=/; Max-Age=3600; SameSite=Lax") {
                        continuation.resume(it)
                    }
                }
            }
            assertTrue(accepted)
        }
        manager.flush()
    }

    private suspend fun persistRoute(providerVersionOffset: Long = 0) {
        val provider = requireNotNull(WebView.getCurrentWebViewPackage())
        val route = """
            {
              "version":2,
              "activeRoutes":{
                "$HOST":{
                  "generation":1,
                  "profile":{
                    "name":"$PROFILE_NAME",
                    "providerPackage":"${provider.packageName}",
                    "providerVersionCode":${provider.longVersionCode + providerVersionOffset}
                  }
                }
              },
              "pendingRetirements":[]
            }
        """.trimIndent()
        val store = Injekt.get<SyncSecureStore>()
        assertTrue(store.compareAndSet(ACTIVATION_KEY, null, route))
    }

    @Test
    fun applicationRoutesProductionHttpAndExportToKnownProfile() = runBlocking<Unit> {
        awaitRestart()
        val original = withContext(Dispatchers.IO) { CookieManager.getInstance().getCookie("https://$HOST/") }
        assertTrue("The Default store is distinct from the named store", "$SID=default-session" in original.orEmpty())
        assertNamedProfilePrecondition()
        val output = productionSnapshot()
        assertEquals("named-session", output.cookies.single { it.key == MANAGED }.value)
        server().use { server ->
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            assertEquals(200 to "named|dark", request(server, "/protected"))
            assertEquals(204, request(server, "/renew").first)
            assertEquals(200 to "renewed|dark", request(server, "/protected"))
        }
        assertEquals("named-renewed", productionSnapshot().cookies.single { it.key == MANAGED }.value)
        val oldStore = withContext(Dispatchers.IO) { CookieManager.getInstance().getCookie("https://$HOST/") }
        assertEquals(original, oldStore)
    }

    private suspend fun assertNamedProfilePrecondition() {
        val persisted = withContext(Dispatchers.Main.immediate) {
            val store = ProfileStore.getInstance()
            assertTrue(
                "The named test profile must be registered across processes",
                PROFILE_NAME in store.allProfileNames,
            )
            requireNotNull(store.getProfile(PROFILE_NAME)).cookieManager.getCookie("https://$HOST/")
        }
        assertTrue("The named store must contain the staged SID", "$SID=named-session" in persisted.orEmpty())
    }

    @Test
    fun applicationDoesNotReuseDefaultCookieForMissingNamedRoute() = runBlocking<Unit> {
        awaitRestart()
        assertInactiveRoute()
    }

    @Test
    fun applicationRejectsKnownProfileWhenProviderDoesNotMatch() = runBlocking<Unit> {
        awaitRestart()
        assertNamedProfilePrecondition()
        assertInactiveRoute()
    }

    private suspend fun assertInactiveRoute() {
        val output = network.cookieJar.exportSession(
            CookieScope("h1-missing-profile", setOf(HOST)),
            setOf("https://$HOST/".toHttpUrl()),
        )
        assertTrue(
            "An unavailable named backend must close the guard for its host",
            output == AndroidCookieExportResult.NeedsAdapter,
        )
        server().use { server ->
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            val failure = runCatching { request(server, "/protected") }.exceptionOrNull()
            assertTrue("No request should use the old Default cookie for this host", failure is IOException)
            assertEquals(0, server.requestCount)
            assertEquals(401 to "signed-out", request(server, "/protected", host = "localhost"))
            assertEquals(1, server.requestCount)
        }
    }

    @Test
    fun advancedSettingsDefersGlobalClearWhileRouteIsMissing() = runBlocking<Unit> {
        awaitRestart()
        val feedback = mutableListOf<String>()
        withContext(Dispatchers.Main.immediate) {
            clearWebsiteCookiesForSettings(
                network,
                onCleared = { feedback += "cleared" },
                onPending = { feedback += "pending" },
            )
        }
        assertEquals(listOf("pending"), feedback)
        val original = withContext(Dispatchers.IO) { CookieManager.getInstance().getCookie("https://$HOST/") }
        assertTrue(
            "The old backend must retain its local material during recovery",
            "$SID=default-session" in original.orEmpty(),
        )
    }

    private suspend fun awaitRestart() {
        ready()
        val preceding = receipts.getInt("seedPID", -1)
        assertTrue(preceding > 0)
        assertNotEquals(preceding, Process.myPid())
    }

    private suspend fun ready() = withTimeout(10_000) {
        while (network.sessions.status != AndroidCookieSessionStatus.Ready) delay(25)
    }

    private fun productionSnapshot(): CookieSnapshot {
        val result = network.cookieJar.exportSession(
            CookieScope("h1-default-activation-baseline", setOf(HOST)),
            setOf("https://$HOST/".toHttpUrl(), "https://$HOST/local/check".toHttpUrl()),
        )
        assertTrue(
            "Production native export must be available: ${result.javaClass.simpleName}",
            result is AndroidCookieExportResult.Exported,
        )
        return (result as AndroidCookieExportResult.Exported).snapshot
    }

    private fun assertFixtureGroup(cookies: List<SessionCookie>) {
        val fixture = cookies.filter { it.name == SID || it.name == THEME }
        assertEquals(setOf(MANAGED, UNMANAGED, THEME_KEY), fixture.map { it.key }.toSet())
        val managed = fixture.single { it.key == MANAGED }
        assertEquals("default-session", managed.value)
        assertTrue(managed.hostOnly && managed.httpOnly && !managed.secure)
        assertEquals(SessionCookieSameSite.LAX, managed.sameSite)
        assertEquals(CookiePartitionKnowledge.UNPARTITIONED, managed.partitionKnowledge)
        assertTrue(requireNotNull(managed.expiresAt) > System.currentTimeMillis())
        assertEquals(0L, managed.expiresAt!! % 1000L)
        assertEquals("unmanaged", fixture.single { it.key == UNMANAGED }.value)
        assertEquals("dark", fixture.single { it.key == THEME_KEY }.value)
    }

    private suspend fun request(server: MockWebServer, path: String, host: String = HOST): Pair<Int, String> =
        withContext(Dispatchers.IO) {
            val url = HttpUrl.Builder().scheme("http").host(host).port(server.port).encodedPath(path).build()
            network.client.newCall(Request.Builder().url(url).build()).execute().use { it.code to it.body.string() }
        }

    private fun server() = MockWebServer().apply {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                fun values(name: String) = request.headers.values("Cookie").flatMap { it.split(';') }
                    .map { it.trim() }.filter { it.substringBefore('=') == name }.map { it.substringAfter('=') }
                return when (request.url.encodedPath) {
                    "/seed" -> MockResponse.Builder().code(204)
                        .addHeader("Set-Cookie", "$SID=default-session; Path=/; HttpOnly; SameSite=Lax; Max-Age=3600")
                        .addHeader("Set-Cookie", "$SID=unmanaged; Path=/local; SameSite=Lax; Max-Age=3600")
                        .addHeader("Set-Cookie", "$THEME=dark; Path=/; SameSite=Lax; Max-Age=3600").build()
                    "/renew" -> MockResponse.Builder().code(204)
                        .addHeader("Set-Cookie", "$SID=named-renewed; Path=/; HttpOnly; SameSite=Lax; Max-Age=3600")
                        .build()
                    "/protected" -> when (values(SID).singleOrNull().takeIf { values(THEME) == listOf("dark") }) {
                        "default-session" -> MockResponse(code = 200, body = "authenticated|dark")
                        "named-session" -> MockResponse(code = 200, body = "named|dark")
                        "named-renewed" -> MockResponse(code = 200, body = "renewed|dark")
                        else -> MockResponse(code = 401, body = "signed-out")
                    }
                    "/local/check" -> MockResponse(code = 200, body = values(SID).sorted().joinToString(","))
                    else -> MockResponse(code = 404)
                }
            }
        }
    }

    private companion object {
        const val RECEIPTS = "h1-cookie-activation-instrumentation"
        const val ACTIVATION_KEY = "source-session.android.activation.v2"
        const val PROFILE_NAME = "mihon-auth-00112233445566778899aabbccddeeff"
        const val HOST = "127.0.0.1"
        const val SID = "h1_activation_sid"
        const val THEME = "h1_activation_theme"
        val MANAGED = CookieKey(SID, HOST, "/")
        val UNMANAGED = CookieKey(SID, HOST, "/local")
        val THEME_KEY = CookieKey(THEME, HOST, "/")
        val SCENARIOS = setOf(
            "default-cold",
            "missing-named",
            "clear-while-missing",
            "known-named",
            "provider-mismatch",
        )
    }
}
