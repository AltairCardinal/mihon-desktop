package eu.kanade.tachiyomi.network

import android.webkit.CookieManager
import android.webkit.WebView
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import eu.kanade.tachiyomi.network.SessionApplicationResearch.HOT_AUTH
import eu.kanade.tachiyomi.network.SessionApplicationResearch.PROFILE
import eu.kanade.tachiyomi.network.SessionApplicationResearch.cookie
import eu.kanade.tachiyomi.network.SessionApplicationResearch.gate
import eu.kanade.tachiyomi.network.SessionApplicationResearch.js
import eu.kanade.tachiyomi.network.SessionApplicationResearch.main
import eu.kanade.tachiyomi.network.SessionApplicationResearch.network
import eu.kanade.tachiyomi.network.SessionApplicationResearch.page
import eu.kanade.tachiyomi.network.SessionApplicationResearch.ready
import eu.kanade.tachiyomi.network.SessionApplicationResearch.release
import eu.kanade.tachiyomi.network.SessionApplicationResearch.report
import eu.kanade.tachiyomi.network.SessionApplicationResearch.set
import kotlinx.coroutines.runBlocking
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.EventListener
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** One candidate only: native-profile generations. This is not a production routing implementation. */
class AndroidHotProfileResearchTest {
    @Test fun nativeProfileGenerationWithLiveOldPageAndLateResponses() = runBlocking<Unit> {
        ready()
        val supported = main { WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE) }
        report("multi-profile-capability", "supported" to supported, "androidxWebkit" to "1.12.1")
        if (!supported) {
            report("candidate-unavailable", "reason" to "MULTI_PROFILE unsupported")
            return@runBlocking
        }
        val default = CookieManager.getInstance()
        val views = mutableListOf<WebView>()
        val oldWebRequested = CountDownLatch(1)
        val releaseOldWeb = CountDownLatch(1)
        val oldWebFinished = CountDownLatch(1)
        val sourceUa = network.defaultUserAgentProvider()
        val nativeUaMatches = AtomicInteger()
        val nativeUaMismatches = AtomicInteger()
        val nativeNewAuthSuccess = AtomicInteger()
        val nativeNewAuthFailure = AtomicInteger()
        var held: Response? = null
        var dynamicHeld: Response? = null
        var newManager: CookieManager? = null
        MockWebServer().also { it.start() }.use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.url.encodedPath
                    val header = request.headers["Cookie"].orEmpty()
                    if (path in setOf("/old-page", "/new-page", "/old-late")) {
                        if (request.headers["User-Agent"] == sourceUa) {
                            nativeUaMatches.incrementAndGet()
                        } else {
                            nativeUaMismatches.incrementAndGet()
                        }
                    }
                    val exactNewGroup = header.split(';').any { it.trim() == "$HOT_AUTH=new" }
                    if (path == "/new-page") {
                        if (exactNewGroup) {
                            nativeNewAuthSuccess.incrementAndGet()
                        } else {
                            nativeNewAuthFailure.incrementAndGet()
                        }
                    }
                    return when (path) {
                        "/old-page" -> MockResponse.Builder().addHeader("Cache-Control", "no-store").body(
                            "<html><body>old native page<script>localStorage.setItem('rs03e_marker','fixed');" +
                                "window.startLate=function(){" +
                                "fetch('/old-late',{credentials:'include'}).then(function(){window.lateDone=true})}" +
                                "</script></body></html>",
                        ).build()
                        "/old-late" -> {
                            oldWebRequested.countDown()
                            check(releaseOldWeb.await(30, TimeUnit.SECONDS))
                            oldWebFinished.countDown()
                            MockResponse.Builder().addHeader("Cache-Control", "no-store").body("old browser response")
                                .addHeader(
                                    "Set-Cookie",
                                    "$HOT_AUTH=old_web; Path=/; Max-Age=3600; HttpOnly; SameSite=Lax",
                                )
                                .build()
                        }
                        "/held", "/dynamic-held" -> MockResponse.Builder().addHeader(
                            "Cache-Control",
                            "no-store",
                        ).chunkedBody("late body", 1)
                            .trailers(
                                Headers.headersOf(
                                    "Set-Cookie",
                                    "$HOT_AUTH=${if (path == "/held") "old_http" else "old_dynamic"}; " +
                                        "Path=/; Max-Age=3600; HttpOnly; SameSite=Lax",
                                ),
                            )
                            .build()
                        "/who-old" -> MockResponse.Builder().addHeader(
                            "Cache-Control",
                            "no-store",
                        ).code(if (header.contains("$HOT_AUTH=old")) 200 else 401).body("fixture").build()
                        "/who-other" -> MockResponse.Builder().addHeader(
                            "Cache-Control",
                            "no-store",
                        ).code(if (header.contains("rs03e_other=kept")) 200 else 401).body("fixture").build()
                        "/new-page", "/who-new" -> MockResponse.Builder().addHeader(
                            "Cache-Control",
                            "no-store",
                        ).code(if (exactNewGroup) 200 else 401)
                            .body("<html><body>new native page</body></html>").build()
                        else -> MockResponse.Builder().addHeader("Cache-Control", "no-store").code(404).build()
                    }
                }
            }
            val url = server.url("/")
            val other = server.url("/who-other").newBuilder().host("127.0.0.1").build()
            fun request(
                client: OkHttpClient,
                path: String,
            ): Int = client.newCall(Request.Builder().url(server.url(path)).build())
                .execute().use { response ->
                    response.body.string()
                    response.code
                }
            fun adapter(manager: () -> CookieManager): OkHttpClient = network.nonCloudflareClient.newBuilder().apply {
                interceptors().clear()
                networkInterceptors().clear()
                eventListener(EventListener.NONE)
                cache(null)
                cookieJar(SessionApplicationResearch.NativeJar(manager))
                addInterceptor { chain ->
                    chain.proceed(chain.request().newBuilder().header("User-Agent", sourceUa).build())
                }
            }.build()
            try {
                assertTrue(set(default, url, "$HOT_AUTH=old; Path=/; Max-Age=3600; HttpOnly; SameSite=Lax"))
                assertTrue(set(default, other, "rs03e_other=kept; Path=/; Max-Age=3600"))
                assertEquals(200, request(network.nonCloudflareClient, "/who-old"))
                val oldView = page(null, server.url("/old-page"), sourceUa).also(views::add)
                assertTrue(js(oldView, "localStorage.getItem('rs03e_marker')").contains("fixed"))
                held = network.nonCloudflareClient.newCall(Request.Builder().url(server.url("/held")).build()).execute()
                js(oldView, "window.startLate(); true")
                assertTrue(oldWebRequested.await(10, TimeUnit.SECONDS))
                gate("hot-default-has-live-writers")
                report(
                    "old-default-ready",
                    "productionJar" to true,
                    "oldNativePageAlive" to true,
                    "productionHttpBodyUnread" to true,
                )
                val profile = main { ProfileStore.getInstance().getOrCreateProfile(PROFILE) }
                val native = main { profile.cookieManager }.also { newManager = it }
                main { native.flush() }
                report(
                    "created-profile-list",
                    "ownedProfileListed" to main { PROFILE in ProfileStore.getInstance().allProfileNames },
                )
                val bound = adapter { native }
                // The unique research name may retain our own prior run's material; do not assume an empty store.
                val priorOwnedMaterial = cookie(native, url, HOT_AUTH, "new")
                assertTrue(set(native, url, "$HOT_AUTH=; Path=/; Max-Age=0"))
                report(
                    "research-owned-key-preparation",
                    "priorFixedNewMaterialObserved" to priorOwnedMaterial,
                    "ownedAuthPreciselyExpired" to !native.getCookie(url.toString()).orEmpty().contains("$HOT_AUTH="),
                )
                val rejected = set(native, url, "$HOT_AUTH=rejected; Domain=invalid.example; Path=/; Max-Age=3600")
                assertFalse(rejected)
                assertEquals(200, request(network.nonCloudflareClient, "/who-old"))
                assertEquals(401, request(bound, "/who-new"))
                report(
                    "staging-native-rejection",
                    "callbackAccepted" to rejected,
                    "oldDefaultLoginHttp" to 200,
                    "newProfileHttp" to 401,
                    "productionActivationImplemented" to false,
                )
                assertTrue(set(native, url, "$HOT_AUTH=new; Path=/; Max-Age=3600; HttpOnly; SameSite=Lax"))
                assertEquals(200, request(bound, "/who-new"))
                assertEquals(200, request(network.nonCloudflareClient, "/who-old"))
                val newView = page(PROFILE, server.url("/new-page"), sourceUa).also(views::add)
                assertEquals(1, nativeNewAuthSuccess.get())
                assertEquals(0, nativeNewAuthFailure.get())
                report("new-native-profile-request", "exactNewGroupAccepted" to true, "actualNativeHttp" to 200)
                assertFalse(js(newView, "localStorage.getItem('rs03e_marker')").contains("fixed"))
                assertThrows(IllegalStateException::class.java) { main { WebViewCompat.setProfile(oldView, PROFILE) } }
                network.nonCloudflareClient.newCall(Request.Builder().url(other).build()).execute().use { response ->
                    response.body.string()
                    assertEquals(200, response.code)
                }
                bound.newCall(Request.Builder().url(other).build()).execute().use { response ->
                    response.body.string()
                    assertEquals(401, response.code)
                }
                report(
                    "native-isolation-and-preservation-limits",
                    "newProfileHttp" to 200,
                    "productionDefaultOtherHostHttp" to 200,
                    "newProfileOtherHostHttp" to 401,
                    "oldLocalStorageRetained" to true,
                    "newLocalStorageAutomaticallyCopied" to false,
                    "loadedOldViewCanBeReprofiled" to false,
                    "researchAdapterManagedGuarantee" to false,
                )
                js(oldView, "document.cookie='rs03e_js=fixed;Path=/'; true")
                assertTrue(cookie(default, url, "rs03e_js", "fixed"))
                assertFalse(cookie(native, url, "rs03e_js", "fixed"))
                report(
                    "late-old-javascript-after-new-profile-use",
                    "defaultMarkerWritten" to true,
                    "newProfileMarkerWritten" to false,
                )
                releaseOldWeb.countDown()
                assertTrue(oldWebFinished.await(10, TimeUnit.SECONDS))
                repeat(100) {
                    if (!cookie(default, url, HOT_AUTH, "old_web")) Thread.sleep(20)
                }
                assertTrue(cookie(default, url, HOT_AUTH, "old_web"))
                assertTrue(cookie(default, url, "rs03e_js", "fixed"))
                assertFalse(cookie(native, url, "rs03e_js", "fixed"))
                assertEquals(200, request(bound, "/who-new"))
                held!!.body.string()
                held!!.close()
                held = null
                assertTrue(cookie(default, url, HOT_AUTH, "old_http"))
                assertEquals(200, request(bound, "/who-new"))
                assertEquals(401, request(network.nonCloudflareClient, "/who-new"))
                report(
                    "late-old-writers",
                    "oldBrowserSetCookieReachedDefault" to true,
                    "oldJsWritableMarkerReachedDefault" to true,
                    "oldJsReachedNewProfile" to false,
                    "productionUnreadTrailerReachedDefault" to true,
                    "newProfileStillNewHttp" to 200,
                    "productionDefaultStillUsesOldProfileHttp" to 401,
                )
                val pointer = AtomicReference(default)
                val dynamic = adapter { pointer.get() }
                dynamicHeld = dynamic.newCall(Request.Builder().url(server.url("/dynamic-held")).build()).execute()
                pointer.set(native)
                dynamicHeld!!.body.string()
                dynamicHeld!!.close()
                dynamicHeld = null
                assertTrue(cookie(native, url, HOT_AUTH, "old_dynamic"))
                assertEquals(401, request(bound, "/who-new"))
                report(
                    "dynamic-profile-routing-counterexample",
                    "realTrailerSavedToCurrentNewProfile" to true,
                    "newGroupHttpAfterMisroutedTrailer" to 401,
                    "productionVulnerabilityClaim" to false,
                )
                assertTrue(set(native, url, "$HOT_AUTH=new; Path=/; Max-Age=3600; HttpOnly; SameSite=Lax"))
                assertEquals(200, request(bound, "/who-new"))
                report(
                    "research-restage",
                    "newGroupHttp" to 200,
                    "durableActivationJournalImplemented" to false,
                    "nativeUaMatches" to nativeUaMatches.get(),
                    "nativeUaMismatches" to nativeUaMismatches.get(),
                    "loopbackOnly" to true,
                    "baseNetworkConfig" to "production nonCloudflare builder clone",
                )
                assertEquals(0, nativeUaMismatches.get())
            } finally {
                releaseOldWeb.countDown()
                held?.close()
                dynamicHeld?.close()
                val localStorageRemoved = views.firstOrNull()?.let { view ->
                    runCatching {
                        js(view, "localStorage.removeItem('rs03e_marker'); true") == "true"
                    }.getOrDefault(false)
                } ?: true
                release(views)
                report("owned-default-local-storage-cleanup", "exactResearchKeyRemoved" to localStorageRemoved)
                assertTrue(localStorageRemoved)
                if (newManager != null) {
                    main { newManager!!.flush() }
                    report(
                        "profile-cleanup-deferred",
                        "ownedProfileListed" to main {
                            PROFILE in ProfileStore.getInstance().allProfileNames
                        },
                        "sameProcessDeleteAttempted" to false,
                    )
                }
                set(default, url, "$HOT_AUTH=; Path=/; Max-Age=0")
                set(default, url, "rs03e_js=; Path=/; Max-Age=0")
                set(default, other, "rs03e_other=; Path=/; Max-Age=0")
                main { default.flush() }
            }
        }
    }

    @Test fun inspectOnlyTheOwnedProfileInAFreshProcess() = runBlocking<Unit> {
        ready()
        main {
            assertTrue(WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE))
            val store = ProfileStore.getInstance()
            val listedBefore = PROFILE in store.allProfileNames
            val nonCreating = runCatching {
                store.getProfile(PROFILE)?.let {
                    cookie(it.cookieManager, "http://localhost/".toHttpUrl(), HOT_AUTH, "new")
                } ?: false
            }
            report(
                "profile-recovery-capability",
                "ownedProfileListedBefore" to listedBefore,
                "nonCreatingReadCompleted" to nonCreating.isSuccess,
                "nonCreatingReadObservedFixedMaterial" to nonCreating.getOrNull(),
                "failureType" to nonCreating.exceptionOrNull()?.javaClass?.simpleName,
                "nonCreatingRecoveryEstablished" to (listedBefore && nonCreating.getOrDefault(false)),
            )
            val selected = store.getOrCreateProfile(PROFILE)
            val observed = cookie(selected.cookieManager, "http://localhost/".toHttpUrl(), HOT_AUTH, "new")
            report(
                "fixed-name-get-or-create-observation",
                "fixedNewMaterialObserved" to observed,
                "ownedProfileListedAfter" to (PROFILE in store.allProfileNames),
                "sameDurableNamedIdentityProven" to false,
                "productionActivationRecoveryImplemented" to false,
            )
            // Completing the research protocol does not assert that non-creating recovery is available.
        }
    }

    @Test fun deleteOnlyTheOwnedProfileBeforeLoadingItInAFreshProcess() = runBlocking<Unit> {
        ready()
        val deleted = main {
            assertTrue(WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE))
            val store = ProfileStore.getInstance()
            val before = PROFILE in store.allProfileNames
            val attempt = runCatching { store.deleteProfile(PROFILE) }
            report(
                "exact-profile-delete-attempt",
                "ownedProfileListedBefore" to before,
                "deleteAccepted" to attempt.getOrNull(),
                "failureType" to attempt.exceptionOrNull()?.javaClass?.simpleName,
            )
            attempt.getOrDefault(false)
        }
        if (deleted) {
            report(
                "owned-profile-cleanup",
                "logicalProfileDeleteAccepted" to true,
                "diskDeletionMayBeAsync" to true,
                "defaultProfileTouched" to false,
            )
        } else {
            val native = main { ProfileStore.getInstance().getOrCreateProfile(PROFILE).cookieManager }
            val url = "http://localhost/".toHttpUrl()
            assertTrue(set(native, url, "$HOT_AUTH=; Path=/; Max-Age=0"))
            main { native.flush() }
            val absent = !native.getCookie(url.toString()).orEmpty().split(';').any {
                it.trim().substringBefore('=') == HOT_AUTH
            }
            report(
                "owned-profile-material-cleanup",
                "logicalProfileDeleted" to false,
                "ownedAuthPreciselyExpired" to absent,
                "residualProfileMetadataMayExist" to true,
                "defaultOrOtherProfilesTouched" to false,
            )
            assertTrue("The exact owned research authentication key is absent", absent)
        }
    }
}
