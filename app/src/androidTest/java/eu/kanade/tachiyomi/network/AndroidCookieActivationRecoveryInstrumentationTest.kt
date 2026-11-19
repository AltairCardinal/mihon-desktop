package eu.kanade.tachiyomi.network

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.webkit.CookieManager
import android.webkit.WebView
import androidx.test.platform.app.InstrumentationRegistry
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewFeature
import eu.kanade.presentation.more.settings.screen.clearWebsiteCookiesForSettings
import eu.kanade.tachiyomi.ui.webview.WebViewActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mihon.domain.sync.security.SyncSecureStore
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.Response
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.IOException
import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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

    @Test
    fun seedKnownNamedWithPendingDefaultRetirement() = runBlocking<Unit> {
        seedDefault()
        seedKnownNamedProfile()
        persistRoute(retireDefault = true)
    }

    @Test
    fun seedUnavailableNamedWithPendingDefaultRetirement() = runBlocking<Unit> {
        seedDefault()
        persistRoute(retireDefault = true)
    }

    @Test
    fun seedKnownNamedWithoutManagedMaterialAndPendingRetirement() = runBlocking<Unit> {
        seedDefault()
        seedKnownNamedProfile(authenticated = false)
        persistRoute(retireDefault = true)
    }

    @Test
    fun seedTwoKnownNamedProfilesAndPendingRetirement() = runBlocking<Unit> {
        seedDefault()
        seedKnownNamedProfile()
        seedNativeProfile(
            RETIRING_PROFILE,
            listOf(
                "$SID=retiring-session; Path=/; HttpOnly",
                "$SID=retiring-neighbour; Path=/local",
                "$THEME=old; Path=/",
            ),
        )
        persistRoute(retiringProfile = RETIRING_PROFILE)
    }

    @Test
    fun seedKnownNamedWithUnavailableRetiringProfile() = runBlocking<Unit> {
        seedDefault()
        seedKnownNamedProfile()
        persistRoute(retiringProfile = RETIRING_PROFILE)
    }

    @Test
    fun warmPreparationPersistsOneEmptyNamedProfileAndKeepsDefaultRoute() = runBlocking<Unit> {
        seedDefault()
        assertEquals(AndroidCookieImportResult.NeedsRestart, network.sessions.prepareHotProfile(reservedScope()))
        val state = readActivationState()
        val entries = requireNotNull(state["reservedProfiles"]).jsonArray
        val reservation = entries.single().jsonObject
        assertEquals(HOST, reservation["host"]?.jsonPrimitive?.content)
        val profile = requireNotNull(reservation["profile"]).jsonObject
        val name = requireNotNull(profile["name"]?.jsonPrimitive?.content)
        assertTrue(name.matches(Regex("mihon-auth-[0-9a-f]{32}")))
        val provider = requireNotNull(WebView.getCurrentWebViewPackage())
        assertEquals(provider.packageName, profile["providerPackage"]?.jsonPrimitive?.content)
        assertTrue(requireNotNull(state["activeRoutes"]).jsonObject.isEmpty())
        assertTrue("A newly reserved native profile must be empty", namedCookieHeader(name).isEmpty())
        assertEquals(AndroidCookieImportResult.NeedsRestart, network.sessions.prepareHotProfile(reservedScope()))
        assertEquals(state, readActivationState())
        assertTrue(receipts.edit().putString("reservedProfile", name).commit())
        assertDefaultIdentity()
    }

    @Test
    fun aReservedNativeProfileDoesNotReplaceDefaultAfterRestart() = runBlocking<Unit> {
        awaitRestart()
        val name = requireNotNull(receipts.getString("reservedProfile", null))
        assertTrue("The reserved profile is intact and has no SID", namedCookieHeader(name).isEmpty())
        val state = readActivationState()
        val slot = requireNotNull(state["reservedProfiles"]).jsonArray.single().jsonObject
        assertEquals(name, slot["profile"]?.jsonObject?.get("name")?.jsonPrimitive?.content)
        assertTrue(requireNotNull(state["activeRoutes"]).jsonObject.isEmpty())
        assertEquals(AndroidCookieImportResult.NeedsRestart, network.sessions.prepareHotProfile(reservedScope()))
        assertEquals(state, readActivationState())
        assertDefaultIdentity()
    }

    @Test
    fun aLateProductionResponseOnlyWritesThePreviousNativeProfile() = runBlocking<Unit> {
        awaitRestart()
        val reservedName = requireNotNull(receipts.getString("reservedProfile", null))
        assertTrue(namedCookieHeader(reservedName).isEmpty())
        val old = productionSnapshot().cookies.single { it.key == MANAGED }
        val requestArrived = CountDownLatch(1)
        val releaseResponse = CountDownLatch(1)
        server { request ->
            if (request.url.encodedPath != "/late-renew") return@server null
            val header = request.headers["Cookie"].orEmpty()
            requestArrived.countDown()
            if (releaseResponse.await(20, TimeUnit.SECONDS) && "$SID=default-session" in header) {
                MockResponse.Builder().code(204)
                    .addHeader("Set-Cookie", "$SID=late-old; Path=/; HttpOnly; SameSite=Lax; Max-Age=3600")
                    .build()
            } else {
                MockResponse(code = 401)
            }
        }.use { server ->
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            holdPreviousRoute(server) {
                val late = async(Dispatchers.IO) { request(server, "/late-renew") }
                try {
                    assertTrue(withContext(Dispatchers.IO) { requestArrived.await(8, TimeUnit.SECONDS) })
                    assertEquals(AndroidCookieImportResult.Applied, activateReserved(old))
                    assertEquals(200 to "named|dark", request(server, "/protected"))
                } finally {
                    releaseResponse.countDown()
                }
                assertEquals(204, late.await().first)
                assertEquals(200 to "named|dark", request(server, "/protected"))
                assertEquals(200 to "named-session,unmanaged", request(server, "/local/check"))
                assertTrue("$SID=late-old" in defaultLocalCookies())
                assertFalse(retirementConfirmed())
            }
        }
        assertTrue("$SID=named-session" in namedCookieHeader(reservedName))
        val state = readActivationState()
        val route = requireNotNull(state["activeRoutes"]).jsonObject.getValue(HOST).jsonObject
        assertEquals(reservedName, route["profile"]?.jsonObject?.get("name")?.jsonPrimitive?.content)
        assertTrue(state["reservedProfiles"]?.jsonArray.orEmpty().isEmpty())
    }

    @Test
    fun restartAfterProductionActivationRetiresThePreviousRoot() = runBlocking<Unit> {
        awaitRestart()
        val name = requireNotNull(receipts.getString("reservedProfile", null))
        assertTrue("$SID=named-session" in namedCookieHeader(name))
        assertTrue(retirementConfirmed())
        val old = defaultLocalCookies()
        assertTrue("$SID=unmanaged" in old)
        assertTrue("$THEME=dark" in old)
        assertFalse("$SID=late-old" in old)
        assertNamedRouteHttp()
    }

    @Test
    fun lateProductionTrailersFromReadAndCloseDoNotChangeActiveObservation() = runBlocking<Unit> {
        awaitRestart()
        val name = requireNotNull(receipts.getString("reservedProfile", null))
        val old = productionSnapshot().cookies.single { it.key == MANAGED }
        val watch = requireNotNull(AndroidCookieChanges.watch(reservedScope(), MANAGED, "https://$HOST/".toHttpUrl()))
        try {
            server { request ->
                val value = when (request.url.encodedPath) {
                    "/late-read" -> "late-read"
                    "/late-close" -> "late-close"
                    else -> return@server null
                }
                if ("$SID=default-session" !in request.headers["Cookie"].orEmpty()) {
                    return@server MockResponse(code = 401)
                }
                MockResponse.Builder().chunkedBody("old body", 2)
                    .trailers(Headers.headersOf("Set-Cookie", "$SID=$value; Path=/; Max-Age=3600"))
                    .build()
            }.use { server ->
                server.start(InetAddress.getByName("127.0.0.1"), 0)
                holdPreviousRoute(server) {
                    val read = openResponse(server, "/late-read")
                    val close = openResponse(server, "/late-close")
                    try {
                        assertEquals(200, read.code)
                        assertEquals(200, close.code)
                        assertTrue("$SID=default-session" in defaultLocalCookies())
                        val before = requireNotNull(AndroidCookieChanges.hostOperationGeneration(HOST))
                        assertEquals(AndroidCookieImportResult.Applied, activateReserved(old))
                        val current = requireNotNull(AndroidCookieChanges.hostOperationGeneration(HOST))
                        assertNotEquals(before, current)
                        withContext(Dispatchers.IO) {
                            assertEquals("old body", read.body.string())
                            assertTrue(read.trailers()["Set-Cookie"].orEmpty().startsWith("$SID=late-read;"))
                        }
                        assertTrue("$SID=late-read" in defaultLocalCookies())
                        withContext(Dispatchers.IO) { close.close() }
                        assertTrue("$SID=late-close" in defaultLocalCookies())
                        assertEquals(current, AndroidCookieChanges.hostOperationGeneration(HOST))
                        val batch = AndroidCookieChanges.events(watch)
                        assertTrue(batch.events.isEmpty())
                        assertFalse(batch.rescanRequired)
                        assertTrue("$SID=named-session" in namedCookieHeader(name))
                        assertEquals(200 to "named|dark", request(server, "/protected"))
                        assertEquals(200 to "named-session,unmanaged", request(server, "/local/check"))
                    } finally {
                        read.close()
                        close.close()
                    }
                }
            }
        } finally {
            AndroidCookieChanges.close(watch)
        }
    }

    @Test
    fun activationRechecksAuthorizationAfterNativeWrites() = runBlocking<Unit> {
        awaitRestart()
        val name = requireNotNull(receipts.getString("reservedProfile", null))
        val old = productionSnapshot().cookies.single { it.key == MANAGED }
        var checks = 0
        assertEquals(AndroidCookieImportResult.Conflict, activateReserved(old) { ++checks == 1 })
        assertEquals(2, checks)
        assertTrue("$SID=named-session" in namedCookieHeader(name))
        assertDefaultIdentity()
        assertBlockedReservation(name)
        assertEquals(AndroidCookieImportResult.NeedsRestart, activateReserved(old))
    }

    @Test
    fun restartKeepsAnUncommittedNativeProfileOutOfRouting() = runBlocking<Unit> {
        awaitRestart()
        val name = requireNotNull(receipts.getString("reservedProfile", null))
        assertBlockedReservation(name)
        assertTrue("$SID=named-session" in namedCookieHeader(name))
        assertDefaultIdentity()
        val old = productionSnapshot().cookies.single { it.key == MANAGED }
        assertEquals(AndroidCookieImportResult.NeedsRestart, activateReserved(old))
        assertEquals(AndroidCookieImportResult.NeedsRestart, network.sessions.prepareHotProfile(reservedScope()))
        val slots = requireNotNull(readActivationState()["reservedProfiles"]).jsonArray.map { it.jsonObject }
        assertEquals(2, slots.size)
        assertEquals(1, slots.count { it["writeStarted"]?.jsonPrimitive?.booleanOrNull == true })
    }

    private suspend fun assertBlockedReservation(name: String) {
        val state = readActivationState()
        assertTrue(requireNotNull(state["activeRoutes"]).jsonObject.isEmpty())
        assertTrue(requireNotNull(state["pendingRetirements"]).jsonArray.isEmpty())
        val slot = requireNotNull(state["reservedProfiles"]).jsonArray.single().jsonObject
        assertEquals(name, slot["profile"]?.jsonObject?.get("name")?.jsonPrimitive?.content)
        assertEquals(true, slot["writeStarted"]?.jsonPrimitive?.booleanOrNull)
    }

    private suspend fun activateReserved(
        old: SessionCookie,
        canCommit: () -> Boolean = { true },
    ) = network.sessions.activatePreparedProfile(
        reservedScope(),
        listOf(old.copy(value = "named-session")),
        listOf(old),
        setOf(UNMANAGED, THEME_KEY),
        canCommit = canCommit,
    )

    @Test
    fun seedDefaultWithTwoUnavailableReservedNames() = runBlocking<Unit> {
        seedDefault()
        val provider = requireNotNull(WebView.getCurrentWebViewPackage())
        val records = listOf(PROFILE_NAME, RETIRING_PROFILE).joinToString { name ->
            """
            {
              "host":"$HOST",
              "profile":{
                "name":"$name",
                "providerPackage":"${provider.packageName}",
                "providerVersionCode":${provider.longVersionCode}
              }
            }
            """.trimIndent()
        }
        val raw = """
            {"version":2,"activeRoutes":{},"pendingRetirements":[],"reservedProfiles":[$records]}
        """.trimIndent()
        assertTrue(Injekt.get<SyncSecureStore>().compareAndSet(ACTIVATION_KEY, null, raw))
    }

    @Test
    fun seedActiveNamedProfileWithNoRoomForAnotherReservation() = runBlocking<Unit> {
        seedDefault()
        seedNativeProfile(
            PROFILE_NAME,
            listOf(
                "$SID=named-session; Path=/; HttpOnly",
                "$SID=named-unmanaged; Path=/local",
                "$THEME=dark; Path=/",
            ),
        )
        persistRoute()
        val provider = requireNotNull(WebView.getCurrentWebViewPackage())
        val reserved = JsonArray(
            listOf(RETIRING_PROFILE, "mihon-auth-12121212121212121212121212121212").map { name ->
                val profile = JsonObject(
                    mapOf(
                        "name" to JsonPrimitive(name),
                        "providerPackage" to JsonPrimitive(provider.packageName),
                        "providerVersionCode" to JsonPrimitive(provider.longVersionCode),
                    ),
                )
                JsonObject(mapOf("host" to JsonPrimitive(HOST), "profile" to profile))
            },
        )
        val store = Injekt.get<SyncSecureStore>()
        val raw = requireNotNull(store.read(ACTIVATION_KEY))
        val updated = Json.parseToJsonElement(raw).jsonObject + ("reservedProfiles" to reserved)
        assertTrue(store.compareAndSet(ACTIVATION_KEY, raw, JsonObject(updated).toString()))
    }

    @Test
    fun exhaustedNamedProfileBudgetAllowsColdPatchOfTheActiveNativeProfile() = runBlocking<Unit> {
        awaitRestart()
        assertNamedProfilePrecondition()
        val original = readActivationState()
        assertEquals(AndroidCookieImportResult.BudgetExceeded, network.sessions.prepareHotProfile(reservedScope()))
        val old = productionSnapshot().cookies.single { it.key == MANAGED }
        val updated = old.copy(value = "named-renewed")
        assertEquals(
            AndroidCookieImportResult.Applied,
            network.sessions.applyPatch(reservedScope(), listOf(updated), expected = listOf(old)),
        )
        assertEquals(original, readActivationState())
        assertTrue("$SID=default-session" in defaultLocalCookies())
        assertTrue("$SID=named-renewed" in namedCookieHeader())
        server().use { server ->
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            assertEquals(200 to "renewed|dark", request(server, "/protected"))
            assertEquals(200 to "named-renewed,named-unmanaged", request(server, "/local/check"))
        }
    }

    @Test
    fun prepareNamedColdPatchCrashCheckpoint() = runBlocking<Unit> {
        awaitRestart()
        assertNamedProfilePrecondition()
        val old = productionSnapshot().cookies.single { it.key == MANAGED }
        val activeRoute = requireNotNull(readActivationState()["activeRoutes"]).jsonObject.getValue(HOST)
        val store = Injekt.get<SyncSecureStore>()
        assertTrue(store.read(PENDING_KEY) == null)
        val mainWaiting = CountDownLatch(1)
        val release = CountDownLatch(1)
        Handler(Looper.getMainLooper()).post {
            mainWaiting.countDown()
            release.await(20, TimeUnit.SECONDS)
        }
        try {
            assertTrue(withContext(Dispatchers.IO) { mainWaiting.await(5, TimeUnit.SECONDS) })
            launch(Dispatchers.IO) {
                network.sessions.applyPatch(
                    reservedScope(),
                    listOf(old.copy(value = "uncommitted-named-session")),
                    expected = listOf(old),
                )
            }
            val raw = withTimeout(5_000) {
                var pending = store.read(PENDING_KEY)
                while (pending == null) {
                    delay(10)
                    pending = store.read(PENDING_KEY)
                }
                pending
            }
            val pending = Json.parseToJsonElement(raw).jsonObject
            assertEquals("2", pending["version"]?.jsonPrimitive?.content)
            assertEquals(activeRoute, pending["namedRoute"])
            instrumentation.sendStatus(
                0,
                Bundle().apply {
                    putString("rs03_checkpoint", "prepared")
                    putInt("rs03_pid", Process.myPid())
                },
            )
            Process.killProcess(Process.myPid())
        } finally {
            release.countDown()
        }
    }

    @Test
    fun startupRecoversTheNamedColdPatchIntoItsOriginalBackend() = runBlocking<Unit> {
        awaitRestart()
        assertTrue(Injekt.get<SyncSecureStore>().read(PENDING_KEY) == null)
        assertTrue("$SID=default-session" in defaultLocalCookies())
        assertTrue("$SID=named-session" in namedCookieHeader())
        assertFalse("$SID=uncommitted-named-session" in namedCookieHeader())
        server().use { server ->
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            assertEquals(200 to "named|dark", request(server, "/protected"))
            assertEquals(200 to "named-session,named-unmanaged", request(server, "/local/check"))
        }
    }

    @Test
    fun reservedNameBudgetPreservesTheColdImportPath() = runBlocking<Unit> {
        awaitRestart()
        val before = readActivationState()
        assertEquals(AndroidCookieImportResult.BudgetExceeded, network.sessions.prepareHotProfile(reservedScope()))
        assertEquals(before, readActivationState())
        val absent = withContext(Dispatchers.Main.immediate) {
            ProfileStore.getInstance().allProfileNames.none { it == PROFILE_NAME || it == RETIRING_PROFILE }
        }
        assertTrue("Uncertain old names must stay uncreated", absent)
        val old = productionSnapshot().cookies.single { it.key == MANAGED }
        val incoming = old.copy(value = "named-renewed")
        assertEquals(
            AndroidCookieImportResult.Applied,
            network.sessions.applyPatch(reservedScope(), listOf(incoming), expected = listOf(old)),
        )
        server().use { server ->
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            assertEquals(200 to "renewed|dark", request(server, "/protected"))
            assertEquals(200 to "named-renewed,unmanaged", request(server, "/local/check"))
        }
    }

    private fun reservedScope() = CookieScope("h1-prepared-route", setOf(HOST))

    private suspend fun assertDefaultIdentity() {
        server().use { server ->
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            assertEquals(200 to "authenticated|dark", request(server, "/protected"))
        }
    }

    private suspend fun seedKnownNamedProfile(authenticated: Boolean = true) = seedNativeProfile(
        PROFILE_NAME,
        listOfNotNull("$SID=named-session; Path=/; HttpOnly".takeIf { authenticated }, "$THEME=dark; Path=/"),
    )

    private suspend fun seedNativeProfile(
        name: String,
        cookies: List<String>,
    ) = withContext(Dispatchers.Main.immediate) {
        assertTrue(WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE))
        val manager = ProfileStore.getInstance().getOrCreateProfile(name).cookieManager
        for (line in cookies) {
            val accepted = withTimeout(5_000) {
                suspendCancellableCoroutine { continuation ->
                    manager.setCookie("https://$HOST/", "$line; Max-Age=3600; SameSite=Lax") {
                        continuation.resume(it)
                    }
                }
            }
            assertTrue(accepted)
        }
        manager.flush()
    }

    private suspend fun persistRoute(
        providerVersionOffset: Long = 0,
        retireDefault: Boolean = false,
        retiringProfile: String? = null,
    ) {
        val provider = requireNotNull(WebView.getCurrentWebViewPackage())
        fun profile(name: String, versionOffset: Long = 0) = """
            {
              "name":"$name",
              "providerPackage":"${provider.packageName}",
              "providerVersionCode":${provider.longVersionCode + versionOffset}
            }
        """.trimIndent()
        val previousGeneration = if (retiringProfile == null) 0 else 1
        val previousProfile = retiringProfile?.let { ",\"profile\":${profile(it)}" }.orEmpty()
        val retirements = if (retireDefault || retiringProfile != null) {
            """
            [{
              "host":"$HOST",
              "generation":$previousGeneration,
              "keys":[{"name":"$SID","canonicalDomain":"$HOST","path":"/"}],
              "cleared":false$previousProfile
            }]
            """.trimIndent()
        } else {
            "[]"
        }
        val route = """
            {
              "version":2,
              "activeRoutes":{
                "$HOST":{
                  "generation":${previousGeneration + 1},
                  "profile":${profile(PROFILE_NAME, providerVersionOffset)}
                }
              },
              "pendingRetirements":$retirements
            }
        """.trimIndent()
        val store = Injekt.get<SyncSecureStore>()
        assertTrue(store.compareAndSet(ACTIVATION_KEY, null, route))
    }

    @Test
    fun applicationRetiresOnlyManagedDefaultCookie() = runBlocking<Unit> {
        assertNamedProfilePrecondition()
        awaitRestart()
        checkRetiredDefaultAndActiveNamed()
        assertTrue(receipts.edit().putInt("retirementPID", Process.myPid()).commit())
    }

    @Test
    fun retirementRemainsConfirmedAfterAnotherRestart() = runBlocking<Unit> {
        assertNamedProfilePrecondition()
        awaitRestart()
        val preceding = receipts.getInt("retirementPID", -1)
        assertTrue(preceding > 0)
        assertNotEquals(preceding, Process.myPid())
        checkRetiredDefaultAndActiveNamed()
    }

    @Test
    fun applicationRetiresOnlyManagedCookieInPreviousNamedProfile() = runBlocking<Unit> {
        assertNamedProfilePrecondition()
        assertTrue("$THEME=old" in namedCookieHeader(RETIRING_PROFILE))
        awaitRestart()
        checkRetiredNamedAndResidualRecord()
        assertTrue(receipts.edit().putInt("namedRetirementPID", Process.myPid()).commit())
    }

    @Test
    fun confirmedNamedRetirementRemainsKnownAfterAnotherRestart() = runBlocking<Unit> {
        awaitRestart()
        val preceding = receipts.getInt("namedRetirementPID", -1)
        assertTrue(preceding > 0)
        assertNotEquals(preceding, Process.myPid())
        checkRetiredNamedAndResidualRecord()
    }

    @Test
    fun unavailableRetiredProfileRemainsPendingWithoutBeingCreated() = runBlocking<Unit> {
        awaitRestart()
        val unavailable = withContext(Dispatchers.Main.immediate) {
            RETIRING_PROFILE !in ProfileStore.getInstance().allProfileNames
        }
        assertTrue(unavailable)
        assertFalse(retirementConfirmed())
        assertRetiringProfileRecord()
        assertNamedRouteHttp()
    }

    private suspend fun checkRetiredNamedAndResidualRecord() {
        val old = namedCookieHeader(RETIRING_PROFILE, "/local/check").split(';').map(String::trim)
        assertTrue("$THEME=old" in old)
        assertTrue("$SID=retiring-neighbour" in old)
        assertFalse("$SID=retiring-session" in old)
        assertTrue("$SID=default-session" in defaultLocalCookies())
        assertTrue(retirementConfirmed())
        assertRetiringProfileRecord()
        assertNamedRouteHttp()
    }

    @Test
    fun unavailableActiveBackendPreservesPendingDefaultRetirement() = runBlocking<Unit> {
        awaitRestart()
        assertInactiveRoute()
        assertFalse(retirementConfirmed())
        assertTrue("Expected to keep the old managed SID", "$SID=default-session" in defaultLocalCookies())
    }

    @Test
    fun missingActiveManagedGroupKeepsTheOldDefaultCookie() = runBlocking<Unit> {
        awaitRestart()
        assertTrue("The named store must exist with its local preference", "$THEME=dark" in namedCookieHeader())
        assertTrue(productionSnapshot().cookies.none { it.key == MANAGED })
        assertFalse(retirementConfirmed())
        assertTrue("Expected to keep the old managed SID", "$SID=default-session" in defaultLocalCookies())
        server().use { server ->
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            assertEquals(401 to "signed-out", request(server, "/protected"))
        }
    }

    private suspend fun checkRetiredDefaultAndActiveNamed() {
        val remaining = defaultLocalCookies()
        assertTrue("Expected to preserve the same name at the other path", "$SID=unmanaged" in remaining)
        assertTrue("Expected to preserve the unrelated site preference", "$THEME=dark" in remaining)
        assertFalse("Expected the old managed root SID to be absent", "$SID=default-session" in remaining)
        assertTrue("Expected the exact deletion to be confirmed in durable metadata", retirementConfirmed())
        assertNamedRouteHttp()
    }

    private suspend fun assertNamedRouteHttp() {
        server().use { server ->
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            assertEquals(200 to "named|dark", request(server, "/protected"))
        }
    }

    private suspend fun defaultLocalCookies() = withContext(Dispatchers.IO) {
        CookieManager.getInstance().getCookie("https://$HOST/local/check").orEmpty().split(';').map(String::trim)
    }

    private suspend fun recordedRetirement(): JsonObject {
        val items = requireNotNull(readActivationState()["pendingRetirements"]).jsonArray
        return items.single().jsonObject
    }

    private suspend fun readActivationState(): JsonObject {
        val state = requireNotNull(Injekt.get<SyncSecureStore>().read(ACTIVATION_KEY)) {
            "Expected production App to persist the activation metadata"
        }
        return Json.parseToJsonElement(state).jsonObject
    }

    private suspend fun retirementConfirmed(): Boolean =
        recordedRetirement()["cleared"]?.jsonPrimitive?.booleanOrNull ?: false

    private suspend fun assertRetiringProfileRecord() {
        val name = recordedRetirement()["profile"]?.jsonObject?.get("name")?.jsonPrimitive?.content
        assertEquals(RETIRING_PROFILE, name)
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

    @Test
    fun internalBrowserUsesTheActiveNamedNativeProfile() = runBlocking<Unit> {
        awaitRestart()
        assertNamedProfilePrecondition()
        val requested = CountDownLatch(1)
        server { request ->
            if (request.url.encodedPath != "/named-browser") return@server null
            val loggedIn = request.headers["Cookie"].orEmpty().split(';')
                .map(String::trim).any { it == "$SID=named-session" }
            requested.countDown()
            if (loggedIn) {
                MockResponse.Builder().body("<html><body>Named account</body></html>")
                    .addHeader("Content-Type", "text/html")
                    .addHeader("Set-Cookie", "$SID=browser-renewed; Path=/; HttpOnly; SameSite=Lax; Max-Age=3600")
                    .build()
            } else {
                MockResponse(code = 401)
            }
        }.use { server ->
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            val url = "http://$HOST:${server.port}/named-browser"
            val activity = instrumentation.startActivitySync(
                WebViewActivity.newIntent(context, url).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
            try {
                assertTrue(
                    "The real WebViewActivity must open the protected page",
                    withContext(Dispatchers.IO) { requested.await(8, TimeUnit.SECONDS) },
                )
                withTimeout(8_000) {
                    while ("$SID=browser-renewed" !in namedCookieHeader()) delay(50)
                }
                assertTrue("$SID=default-session" in defaultLocalCookies())
                assertEquals("browser-renewed", productionSnapshot().cookies.single { it.key == MANAGED }.value)
            } finally {
                instrumentation.runOnMainSync { activity.finish() }
                instrumentation.waitForIdleSync()
            }
        }
    }

    @Test
    fun anAlreadyOpenInternalPageCannotChangeTheNewProfileObservation() = runBlocking<Unit> {
        awaitRestart()
        val name = requireNotNull(receipts.getString("reservedProfile", null))
        assertTrue(namedCookieHeader(name).isEmpty())
        val old = productionSnapshot().cookies.single { it.key == MANAGED }
        val watch = requireNotNull(AndroidCookieChanges.watch(reservedScope(), MANAGED, "https://$HOST/".toHttpUrl()))
        val requested = CountDownLatch(1)
        val respond = CountDownLatch(1)
        try {
            server { request ->
                if (request.url.encodedPath != "/late-browser") return@server null
                val cookie = request.headers["Cookie"].orEmpty()
                requested.countDown()
                if (respond.await(20, TimeUnit.SECONDS) && "$SID=default-session" in cookie) {
                    MockResponse.Builder().body("<html><body>Previous account</body></html>")
                        .addHeader("Content-Type", "text/html")
                        .addHeader("Set-Cookie", "$SID=browser-old; Path=/; HttpOnly; SameSite=Lax; Max-Age=3600")
                        .build()
                } else {
                    MockResponse(code = 401)
                }
            }.use { server ->
                server.start(InetAddress.getByName("127.0.0.1"), 0)
                val url = "http://$HOST:${server.port}/late-browser"
                val activity = instrumentation.startActivitySync(
                    WebViewActivity.newIntent(context, url).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
                var current: Long? = null
                var lastEvent = 0L
                try {
                    assertTrue(
                        "The old WebView must begin the request in Default",
                        withContext(Dispatchers.IO) { requested.await(8, TimeUnit.SECONDS) },
                    )
                    lastEvent = requireNotNull(AndroidCookieChanges.events(watch).events.lastOrNull()).sequence
                    assertEquals(AndroidCookieImportResult.Applied, activateReserved(old))
                    current = requireNotNull(AndroidCookieChanges.hostOperationGeneration(HOST))
                    respond.countDown()
                    withTimeout(8_000) {
                        while ("$SID=browser-old" !in defaultLocalCookies()) delay(50)
                    }
                    assertTrue("$SID=named-session" in namedCookieHeader(name))
                    assertEquals(200 to "named|dark", request(server, "/protected"))
                } finally {
                    respond.countDown()
                    instrumentation.runOnMainSync { activity.finish() }
                    instrumentation.waitForIdleSync()
                }
                withTimeout(8_000) {
                    while (!withContext(Dispatchers.Main.immediate) { activity.isDestroyed }) delay(25)
                    while (AndroidCookieWebViewReleases.hasPending) delay(25)
                }
                assertEquals(current, AndroidCookieChanges.hostOperationGeneration(HOST))
                val after = AndroidCookieChanges.events(watch, lastEvent)
                assertTrue(after.events.isEmpty())
                assertFalse(after.rescanRequired)
            }
        } finally {
            AndroidCookieChanges.close(watch)
        }
    }

    @Test
    fun aLateBackgroundWebViewAndRetryUseTheOriginalCallProfile() = runBlocking<Unit> {
        awaitRestart()
        val name = requireNotNull(receipts.getString("reservedProfile", null))
        assertTrue(namedCookieHeader(name).isEmpty())
        val old = productionSnapshot().cookies.single { it.key == MANAGED }
        val first = CountDownLatch(1)
        val respond = CountDownLatch(1)
        val submitted = CountDownLatch(1)
        val watch = requireNotNull(AndroidCookieChanges.watch(reservedScope(), MANAGED, "https://$HOST/".toHttpUrl()))
        val form = "<div id=\"challenge-error-title\">fixture</div>" +
            "<form method=post action=/late-hidden-form></form><script>document.forms[0].submit()</script>"
        try {
            server { request ->
                val path = request.url.encodedPath
                if (path != "/late-challenge" && path != "/late-hidden-form") return@server null
                val cookies = request.headers["Cookie"].orEmpty().split(';').map(String::trim)
                if ("$SID=default-session" !in cookies && "$SID=hidden-old" !in cookies) {
                    return@server MockResponse(code = 401)
                }
                when {
                    path == "/late-hidden-form" && request.method == "POST" -> {
                        submitted.countDown()
                        MockResponse.Builder().body("<html>old form submitted</html>")
                            .addHeader("Set-Cookie", "$SID=hidden-old; Path=/; HttpOnly; SameSite=Lax; Max-Age=3600")
                            .addHeader("Set-Cookie", "cf_clearance=h1-fixture; Path=/; Max-Age=3600")
                            .build()
                    }
                    path == "/late-challenge" && "cf_clearance=h1-fixture" in cookies ->
                        MockResponse(code = 200, body = "previous account retried")
                    path == "/late-challenge" -> {
                        first.countDown()
                        if (!respond.await(20, TimeUnit.SECONDS)) return@server MockResponse(code = 504)
                        MockResponse.Builder().code(403).addHeader("Server", "cloudflare").body(form).build()
                    }
                    else -> MockResponse(code = 404)
                }
            }.use { server ->
                server.start(InetAddress.getByName("127.0.0.1"), 0)
                holdPreviousRoute(server) {
                    val late = async(Dispatchers.IO) { request(server, "/late-challenge") }
                    val active = try {
                        assertTrue(withContext(Dispatchers.IO) { first.await(8, TimeUnit.SECONDS) })
                        assertEquals(AndroidCookieImportResult.Applied, activateReserved(old))
                        requireNotNull(AndroidCookieChanges.hostOperationGeneration(HOST))
                    } finally {
                        respond.countDown()
                    }
                    assertEquals(200 to "previous account retried", late.await())
                    assertEquals(0L, submitted.count)
                    instrumentation.waitForIdleSync()
                    assertTrue("$SID=hidden-old" in defaultLocalCookies())
                    assertTrue("$SID=named-session" in namedCookieHeader(name))
                    assertEquals(200 to "named|dark", request(server, "/protected"))
                    assertEquals(active, AndroidCookieChanges.hostOperationGeneration(HOST))
                    assertTrue(AndroidCookieChanges.events(watch).events.isEmpty())
                }
            }
        } finally {
            AndroidCookieChanges.close(watch)
        }
    }

    @Test
    fun runtimeRetirementWaitsForTheOldPageAndUnconsumedHttpBody() = runBlocking<Unit> {
        awaitRestart()
        val reservedName = requireNotNull(receipts.getString("reservedProfile", null))
        assertTrue(namedCookieHeader(reservedName).isEmpty())
        val old = productionSnapshot().cookies.single { it.key == MANAGED }
        val pageStarted = CountDownLatch(1)
        server { request ->
            val oldIdentity = "$SID=default-session" in request.headers["Cookie"].orEmpty()
            when (request.url.encodedPath) {
                "/retire-old-page" -> if (oldIdentity) {
                    pageStarted.countDown()
                    MockResponse.Builder().body("<html>previous account</html>").build()
                } else {
                    MockResponse(code = 401)
                }
                "/retire-old-body" -> if (oldIdentity) {
                    MockResponse.Builder().chunkedBody("previous body", 2).build()
                } else {
                    MockResponse(code = 401)
                }
                else -> null
            }
        }.use { server ->
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            val url = "http://$HOST:${server.port}/retire-old-page"
            val activity = instrumentation.startActivitySync(
                WebViewActivity.newIntent(context, url).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
            try {
                assertTrue(withContext(Dispatchers.IO) { pageStarted.await(8, TimeUnit.SECONDS) })
                openResponse(server, "/retire-old-body").use { unread ->
                    assertEquals(200, unread.code)
                    assertEquals(AndroidCookieImportResult.Applied, activateReserved(old))
                    assertFalse(retirementConfirmed())
                    assertTrue("$SID=default-session" in defaultLocalCookies())
                    instrumentation.runOnMainSync { activity.finish() }
                    withTimeout(8_000) {
                        while (!withContext(Dispatchers.Main.immediate) { activity.isDestroyed }) delay(25)
                        while (AndroidCookieWebViewReleases.hasPending) delay(25)
                    }
                    assertFalse("The unread old call still owns its native profile", retirementConfirmed())
                    assertTrue("$SID=default-session" in defaultLocalCookies())
                }
                val retired = withTimeoutOrNull(8_000) {
                    while (!retirementConfirmed()) delay(50)
                    true
                }
                assertEquals("Last production owner release must retire the old root without restart", true, retired)
                val previous = defaultLocalCookies()
                assertFalse("$SID=default-session" in previous)
                assertTrue("$SID=unmanaged" in previous)
                assertTrue("$THEME=dark" in previous)
                assertEquals(200 to "named|dark", request(server, "/protected"))
                assertEquals(200 to "named-session,unmanaged", request(server, "/local/check"))
            } finally {
                instrumentation.runOnMainSync { activity.finish() }
                instrumentation.waitForIdleSync()
            }
        }
    }

    private suspend fun assertNamedProfilePrecondition() {
        assertTrue("The named store must contain the staged SID", "$SID=named-session" in namedCookieHeader())
    }

    private suspend fun namedCookieHeader(name: String = PROFILE_NAME, path: String = "/"): String =
        withContext(Dispatchers.Main.immediate) {
            val store = ProfileStore.getInstance()
            assertTrue(
                "The named test profile must be registered across processes",
                name in store.allProfileNames,
            )
            requireNotNull(store.getProfile(name)).cookieManager.getCookie("https://$HOST$path").orEmpty()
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
        while (true) {
            when (val status = network.sessions.status) {
                AndroidCookieSessionStatus.Initializing, AndroidCookieSessionStatus.Applying -> delay(25)
                else -> {
                    assertEquals(AndroidCookieSessionStatus.Ready, status)
                    return@withTimeout
                }
            }
        }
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

    private suspend fun openResponse(server: MockWebServer, path: String, host: String = HOST): Response =
        withContext(Dispatchers.IO) {
            val url = HttpUrl.Builder().scheme("http").host(host).port(server.port).encodedPath(path).build()
            network.client.newCall(Request.Builder().url(url).build()).execute()
        }

    private suspend fun holdPreviousRoute(server: MockWebServer, checks: suspend () -> Unit) {
        openResponse(server, "/hold-previous-route").use {
            assertEquals(200, it.code)
            checks()
        }
    }

    private suspend fun request(server: MockWebServer, path: String, host: String = HOST): Pair<Int, String> =
        withContext(Dispatchers.IO) {
            openResponse(server, path, host).use { it.code to it.body.string() }
        }

    private fun server(extra: (RecordedRequest) -> MockResponse? = { null }) = MockWebServer().apply {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                extra(request)?.let { return it }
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
                    "/hold-previous-route" -> MockResponse.Builder().chunkedBody("old route", 2).build()
                    else -> MockResponse(code = 404)
                }
            }
        }
    }

    private companion object {
        const val RECEIPTS = "h1-cookie-activation-instrumentation"
        const val ACTIVATION_KEY = "source-session.android.activation.v2"
        const val PENDING_KEY = "source-session.android.pending.v1"
        const val PROFILE_NAME = "mihon-auth-00112233445566778899aabbccddeeff"
        const val RETIRING_PROFILE = "mihon-auth-ffeeddccbbaa99887766554433221100"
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
            "webview-named",
            "webview-late-page",
            "webview-late-background",
            "retire-live",
            "provider-mismatch",
            "retire-default",
            "retire-unavailable",
            "retire-missing-material",
            "retire-named",
            "retire-named-unavailable",
            "reserve-provision",
            "reserve-budget",
            "named-cold-budget",
            "named-cold-crash",
            "activate-late-response",
            "activate-late-trailers",
            "activate-revoked-before-commit",
        )
    }
}
