package eu.kanade.tachiyomi.data.sync

import android.content.Context
import android.util.Log
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.core.content.ContextCompat
import androidx.test.platform.app.InstrumentationRegistry
import androidx.webkit.ProfileStore
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import eu.kanade.tachiyomi.extension.ExtensionManager
import eu.kanade.tachiyomi.network.AndroidCookieSessionStatus
import eu.kanade.tachiyomi.network.NetworkHelper
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tachiyomi.domain.source.service.SourceManager
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.addFactory
import uy.kohesive.injekt.api.get
import java.io.File
import java.net.InetAddress
import java.util.UUID
import kotlin.coroutines.resume

class AndroidCreativeComicCandidateLifecycleInstrumentationTest {
    @Test
    fun interruptProductionOpenAfterDurableRegistrationBeforeNativeCreation() = runBlocking<Unit> {
        guarded { context, _ ->
            awaitReady()
            val independent = "ccc-interrupt-control-" + UUID.randomUUID().toString().replace("-", "")
            val fixture = context.getSharedPreferences(FIXTURE, Context.MODE_PRIVATE)
            val actual = Injekt.get<SyncSecureStore>()
            val observed = object : SyncSecureStore {
                override suspend fun read(key: String): String? = actual.read(key)

                override suspend fun compareAndSet(key: String, expected: String?, value: String?): Boolean {
                    val saved = actual.compareAndSet(key, expected, value)
                    if (saved && key == KEY && expected == null && value != null) {
                        val name = Regex("mihon-ccc-candidate-[0-9a-f]{32}").find(value)?.value
                        checkNotNull(name)
                        assertFalse(
                            withContext(Dispatchers.Main) {
                                name in ProfileStore.getInstance().allProfileNames
                            },
                        )
                        check(
                            fixture.edit().putString("interrupted-name", name)
                                .putString("interrupted-raw", value).putString("interrupted-independent", independent)
                                .putInt("interrupted-pid", android.os.Process.myPid()).commit(),
                        )
                        Log.i(
                            "CccCandidateLifecycle",
                            "candidate-registration-checkpoint-pid=${android.os.Process.myPid()}",
                        )
                        // The host force-stops this process after observing the committed checkpoint.
                        awaitCancellation()
                    }
                    return saved
                }
            }
            Injekt.addFactory<SyncSecureStore> { observed }
            assertTrue(Injekt.get<SyncSecureStore>() === observed)
            try {
                AndroidCreativeComicStorageContractInstrumentationTest().exerciseSignedFixture(null) { source, _ ->
                    withPage(context) { default ->
                        seed(default, "interrupt-default-stays")
                        seedCookie(default, "interrupt_default", "default-cookie")
                        withPage(context, independent) { adjacent ->
                            seed(adjacent, "interrupt-independent-stays")
                            seedCookie(adjacent, "interrupt_independent", "independent-cookie")
                            delay(16_000)
                        }
                    }
                    val owner = Injekt.get<ExtensionManager>()
                    withTimeout(10_000) {
                        while (owner.pinCreativeComicPublication(source)?.invoke() != true) delay(20)
                    }
                    AndroidCreativeComicCandidate.open(source)
                    error("The host must interrupt after durable registration, before native creation")
                }
            } finally {
                Injekt.addFactory<SyncSecureStore> { actual }
            }
        }
    }

    @Test
    fun coldStartAfterRegistrationInterruptionCanOpenAnotherCandidate() = runBlocking<Unit> {
        guarded { context, _ ->
            awaitReady()
            val fixture = context.getSharedPreferences(FIXTURE, Context.MODE_PRIVATE)
            val name = requireNotNull(fixture.getString("interrupted-name", null))
            val independent = requireNotNull(fixture.getString("interrupted-independent", null))
            assertTrue(fixture.getInt("interrupted-pid", 0) > 0)
            assertFalse(fixture.getInt("interrupted-pid", 0) == android.os.Process.myPid())
            assertFalse(withContext(Dispatchers.Main) { name in ProfileStore.getInstance().allProfileNames })
            assertEquals(
                "An interrupted reservation must be retired before the next candidate",
                null,
                Injekt.get<SyncSecureStore>().read(KEY),
            )
            withPage(context) {
                assertCookie(it, "interrupt_default=default-cookie")
                assertSeed(it, "interrupt-default-stays")
            }
            withPage(context, independent) {
                assertCookie(it, "interrupt_independent=independent-cookie")
                assertSeed(it, "interrupt-independent-stays")
            }
            val sources = Injekt.get<SourceManager>()
            val source = withTimeout(15_000) {
                while (sources.get(8_346_821_279_138_091_413L) == null) delay(20)
                checkNotNull(sources.get(8_346_821_279_138_091_413L))
            }
            val owner = Injekt.get<ExtensionManager>()
            withTimeout(10_000) {
                while (owner.pinCreativeComicPublication(source)?.invoke() != true) delay(20)
            }
            val lease = checkNotNull(AndroidCreativeComicCandidate.open(source))
            try {
                withPage(context, binding = lease::bindBrowser, destroyOnExit = false) { view ->
                    assertFalse(name == WebViewCompat.getProfile(view).name)
                    assertEquals("null", evaluate(view, "localStorage.getItem('accessToken')"))
                    assertTrue(WebViewCompat.getProfile(view).cookieManager.getCookie(ORIGIN).isNullOrEmpty())
                }
            } finally {
                withContext(Dispatchers.Main) { assertTrue(lease.close()) }
            }
            val extension = owner.installedExtensionsFlow.value.single { item -> item.sources.any { it === source } }
            owner.uninstallExtension(extension)
            withTimeout(15_000) {
                while (sources.get(source.id) === source) delay(20)
            }
            Log.i("CccCandidateLifecycle", "candidate-registration-recovery-pid=${android.os.Process.myPid()}")
        }
    }

    @Test
    fun persistCandidateStorageBeyondTheRegistryCheckpoint() = runBlocking<Unit> {
        guarded { context, _ ->
            awaitReady()
            val checkpoint = "ccc-fixture-checkpoint-" + UUID.randomUUID()
            val orphan = "ccc-fixture-orphan-" + UUID.randomUUID()
            val registry = File(context.applicationInfo.dataDir, "app_webview/pref_store")
            withPage(context, checkpoint) {
                withTimeout(30_000) {
                    while (!registry.isFile || checkpoint !in registry.readText(Charsets.UTF_8)) delay(100)
                }
                registry.copyTo(File(context.filesDir, "ccc-fixture-registry-checkpoint"))
                withPage(context, orphan) { page ->
                    seed(page, "orphaned-token")
                    seedCookie(page, "orphan_cookie", "orphaned-cookie")
                    withTimeout(30_000) {
                        while (orphan !in registry.readText(Charsets.UTF_8)) delay(100)
                    }
                    // Keep the view alive while the provider writes its asynchronous origin storage.
                    delay(16_000)
                    assertSeed(page, "orphaned-token")
                }
            }
            check(
                context.getSharedPreferences(FIXTURE, Context.MODE_PRIVATE).edit()
                    .putString("orphan", orphan).commit(),
            )
            assertEquals(null, Injekt.get<SyncSecureStore>().read(KEY))
            Log.i("CccCandidateLifecycle", "candidate-orphan-prepare-pid=${android.os.Process.myPid()}")
        }
    }

    @Test
    fun lostRegistryMustNotReopenOrphanedCandidateStorage() = runBlocking<Unit> {
        guarded { context, _ ->
            awaitReady()
            val orphan = requireNotNull(
                context.getSharedPreferences(FIXTURE, Context.MODE_PRIVATE).getString("orphan", null),
            )
            assertFalse(withContext(Dispatchers.Main) { orphan in ProfileStore.getInstance().allProfileNames })
            AndroidCreativeComicStorageContractInstrumentationTest().exerciseSignedFixture(null) { source, _ ->
                val lease = AndroidCreativeComicCandidate.open(source) ?: return@exerciseSignedFixture false
                try {
                    assertEquals(
                        AndroidCreativeComicSiteStorage.ReadResult.Absent,
                        lease.captureAccessToken(context),
                    )
                    withPage(context, binding = lease::bindBrowser, destroyOnExit = false) { page ->
                        val manager = withContext(Dispatchers.Main) { WebViewCompat.getProfile(page).cookieManager }
                        withContext(Dispatchers.Main) {
                            assertTrue(
                                "Candidate must not inherit a previous directory's Cookie",
                                manager.getCookie(ORIGIN).isNullOrEmpty(),
                            )
                        }
                    }
                } finally {
                    withContext(Dispatchers.Main) { assertTrue(lease.close()) }
                }
                false
            }
            Log.i("CccCandidateLifecycle", "candidate-orphan-admission-pid=${android.os.Process.myPid()}")
        }
    }

    @Test
    fun persistCandidateBeforeCreatingItsNativeProfile() = runBlocking<Unit> {
        guarded { context, _ ->
            awaitReady()
            check(WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE))
            val candidate = "mihon-ccc-candidate-" + UUID.randomUUID().toString().replace("-", "")
            val independent = "ccc-independent-" + UUID.randomUUID().toString().replace("-", "")
            val store = Injekt.get<SyncSecureStore>()
            withPage(context) { default ->
                seed(default, "default-stays")
                seedCookie(default, "default_control", "default-cookie")
                withPage(context, independent) { adjacent ->
                    seed(adjacent, "independent-stays")
                    seedCookie(adjacent, "independent_control", "independent-cookie")
                    assertTrue(store.compareAndSet(KEY, null, candidate))
                    assertEquals(candidate, store.read(KEY))
                    withPage(context, candidate) { proposed ->
                        seed(proposed, "candidate-synthetic")
                        // Keep renderers alive while their asynchronous native stores commit.
                        delay(16_000)
                        assertSeed(default, "default-stays")
                        assertSeed(adjacent, "independent-stays")
                        assertSeed(proposed, "candidate-synthetic")
                        assertTrue(
                            withContext(Dispatchers.Main) {
                                candidate in
                                    ProfileStore.getInstance().allProfileNames
                            },
                        )
                    }
                }
            }
            assertTrue(
                context.getSharedPreferences(FIXTURE, Context.MODE_PRIVATE).edit()
                    .putString("candidate", candidate).putString("independent", independent)
                    .putInt("pid", android.os.Process.myPid()).commit(),
            )
            Log.i("CccCandidateLifecycle", "candidate-preparation-pid=${android.os.Process.myPid()}")
        }
    }

    @Test
    fun coldStartRecyclesOnlyTheRecordedCandidate() = runBlocking<Unit> {
        guarded { context, _ ->
            awaitReady()
            val fixture = context.getSharedPreferences(FIXTURE, Context.MODE_PRIVATE)
            val candidate = requireNotNull(fixture.getString("candidate", null))
            val independent = requireNotNull(fixture.getString("independent", null))
            assertTrue(fixture.getInt("pid", 0) > 0)
            assertFalse(fixture.getInt("pid", 0) == android.os.Process.myPid())
            Log.i("CccCandidateLifecycle", "candidate-recovery-pid=${android.os.Process.myPid()}")
            // Do not load the candidate here: loaded profiles cannot be deleted in WebKit 1.12.
            val names = withContext(Dispatchers.Main) { ProfileStore.getInstance().allProfileNames }
            assertFalse("Cold startup must delete the recorded candidate before native admission", candidate in names)
            assertEquals(null, Injekt.get<SyncSecureStore>().read(KEY))
            assertTrue(independent in names)
            withPage(context) {
                assertCookie(it, "default_control=default-cookie")
                assertSeed(it, "default-stays")
            }
            withPage(context, independent) {
                assertCookie(it, "independent_control=independent-cookie")
                assertSeed(it, "independent-stays")
            }
        }
    }

    @Test
    fun signedCandidateRegistersBeforeBindingAndRetiresItsLease() = runBlocking<Unit> {
        guarded { context, _ ->
            awaitReady()
            withPage(context) {
                evaluate(it, "localStorage.setItem('candidate-lifecycle-default','keep'); true")
                delay(16_000)
            }
            val names = mutableListOf<String>()
            AndroidCreativeComicStorageContractInstrumentationTest().exerciseSignedFixture(null) { source, _ ->
                val first = checkNotNull(AndroidCreativeComicCandidate.open(source))
                try {
                    assertEquals(null, AndroidCreativeComicCandidate.open(source))
                    withPage(context, binding = first::bindBrowser, destroyOnExit = false) { view ->
                        val name = withContext(Dispatchers.Main) { WebViewCompat.getProfile(view).name }
                        assertTrue(name.matches(Regex("mihon-ccc-candidate-[0-9a-f]{32}")))
                        names += name
                        assertTrue(name in checkNotNull(Injekt.get<SyncSecureStore>().read(KEY)).split('\n'))
                        seed(view, "lease-synthetic")
                        evaluate(view, "Storage.prototype.getItem = () => 'page-substitute'; true")
                    }
                    val result = first.captureAccessToken(context)
                    assertTrue(result is AndroidCreativeComicSiteStorage.ReadResult.Value)
                    val value = result as AndroidCreativeComicSiteStorage.ReadResult.Value
                    assertEquals("lease-synthetic", value.value)
                    assertTrue(value.isCurrent())
                    withContext(Dispatchers.Main.immediate) {
                        coroutineScope {
                            val inFlight = async(start = CoroutineStart.UNDISPATCHED) {
                                first.captureAccessToken(context)
                            }
                            assertFalse(
                                "The real offline capture must still own its native document",
                                inFlight.isCompleted,
                            )
                            assertFalse("Close must retain admission until capture cleanup", first.close())
                            assertEquals(AndroidCreativeComicSiteStorage.ReadResult.Unavailable, inFlight.await())
                        }
                    }
                    assertFalse(value.isCurrent())
                    assertEquals(
                        AndroidCreativeComicSiteStorage.ReadResult.Unavailable,
                        first.captureAccessToken(context),
                    )
                } finally {
                    withContext(NonCancellable + Dispatchers.Main) { first.close() }
                }
                val second = checkNotNull(AndroidCreativeComicCandidate.open(source))
                try {
                    withPage(context, binding = second::bindBrowser, destroyOnExit = false) { view ->
                        val name = withContext(Dispatchers.Main) { WebViewCompat.getProfile(view).name }
                        assertFalse(name in names)
                        names += name
                        assertEquals(
                            names.toSet(),
                            checkNotNull(Injekt.get<SyncSecureStore>().read(KEY)).split('\n').toSet(),
                        )
                        seed(view, "second-synthetic")
                    }
                } finally {
                    withContext(NonCancellable + Dispatchers.Main) { second.close() }
                }
                assertTrue(
                    context.getSharedPreferences(FIXTURE, Context.MODE_PRIVATE).edit()
                        .putString("lease-names", names.joinToString("\n"))
                        .putInt("lease-pid", android.os.Process.myPid()).commit(),
                )
                delay(16_000)
                Log.i("CccCandidateLifecycle", "candidate-lease-pid=${android.os.Process.myPid()}")
                false
            }
        }
    }

    @Test
    fun coldStartRecyclesProfilesCreatedByRealLeases() = runBlocking<Unit> {
        guarded { context, _ ->
            awaitReady()
            val fixture = context.getSharedPreferences(FIXTURE, Context.MODE_PRIVATE)
            assertTrue(fixture.getInt("lease-pid", 0) > 0)
            assertFalse(fixture.getInt("lease-pid", 0) == android.os.Process.myPid())
            val recorded = requireNotNull(fixture.getString("lease-names", null)).split('\n')
            assertEquals(2, recorded.size)
            val names = withContext(Dispatchers.Main) { ProfileStore.getInstance().allProfileNames }
            assertTrue(recorded.none { it in names })
            assertEquals(null, Injekt.get<SyncSecureStore>().read(KEY))
            withPage(context) {
                assertEquals("\"keep\"", evaluate(it, "localStorage.getItem('candidate-lifecycle-default')"))
            }
            val independent = requireNotNull(fixture.getString("independent", null))
            assertTrue(independent in names)
            withPage(context, independent) {
                assertCookie(it, "independent_control=independent-cookie")
                assertSeed(it, "independent-stays")
            }
            val missing = "mihon-ccc-candidate-" + UUID.randomUUID().toString().replace("-", "")
            assertFalse(missing in names)
            assertTrue(Injekt.get<SyncSecureStore>().compareAndSet(KEY, null, missing))
            assertTrue(fixture.edit().putString("missing", missing).commit())
            Log.i("CccCandidateLifecycle", "candidate-lease-recovery-pid=${android.os.Process.myPid()}")
        }
    }

    @Test
    fun absentNativeRegistrationKeepsTheJournalAndRejectsCandidates() = runBlocking<Unit> {
        guarded { context, _ ->
            awaitReady()
            val missing = requireNotNull(
                context.getSharedPreferences(FIXTURE, Context.MODE_PRIVATE).getString("missing", null),
            )
            val names = withContext(Dispatchers.Main) { ProfileStore.getInstance().allProfileNames }
            assertFalse(missing in names)
            assertEquals(missing, Injekt.get<SyncSecureStore>().read(KEY))
            AndroidCreativeComicStorageContractInstrumentationTest().exerciseSignedFixture(null) { source, _ ->
                assertEquals(null, AndroidCreativeComicCandidate.open(source))
                false
            }
            assertEquals(missing, Injekt.get<SyncSecureStore>().read(KEY))
            Log.i("CccCandidateLifecycle", "candidate-missing-recovery-pid=${android.os.Process.myPid()}")
        }
    }

    private suspend fun awaitReady() {
        val network = Injekt.get<NetworkHelper>()
        withTimeout(15_000) {
            while (network.sessions.status != AndroidCookieSessionStatus.Ready) delay(10)
        }
    }

    private suspend fun seedCookie(view: WebView, name: String, value: String) {
        val manager = withContext(Dispatchers.Main) { WebViewCompat.getProfile(view).cookieManager }
        withContext(Dispatchers.Main) {
            withTimeout(10_000) {
                suspendCancellableCoroutine { done ->
                    manager.setCookie(ORIGIN, "$name=$value; Path=/; Secure; SameSite=Lax") {
                        if (done.isActive) done.resume(it)
                    }
                }.also(::assertTrue)
            }
        }
        withContext(Dispatchers.IO) { manager.flush() }
        assertCookie(view, "$name=$value")
    }

    private suspend fun assertCookie(view: WebView, expected: String) = withContext(Dispatchers.Main) {
        val cookies = WebViewCompat.getProfile(view).cookieManager.getCookie(ORIGIN).orEmpty()
        assertTrue("Synthetic profile Cookie must survive process replacement", expected in cookies.split("; "))
    }

    private suspend fun seed(view: WebView, value: String) {
        assertEquals(
            "true",
            evaluate(
                view,
                "localStorage.setItem('accessToken','$value'); localStorage.setItem('neighbor','keep'); true",
            ),
        )
    }

    private suspend fun assertSeed(view: WebView, value: String) {
        assertEquals("\"$value\"", evaluate(view, "localStorage.getItem('accessToken')"))
        assertEquals("\"keep\"", evaluate(view, "localStorage.getItem('neighbor')"))
    }

    private suspend fun guarded(block: suspend (Context, MockWebServer) -> Unit) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        MockWebServer().use { proxy ->
            proxy.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest) = MockResponse(code = 403)
            }
            proxy.start(InetAddress.getByName("127.0.0.1"), 0)
            setProxy(context, proxy.port)
            try {
                block(context, proxy)
                assertEquals("Offline documents must not issue even proxy requests", 0, proxy.requestCount)
            } finally {
                setProxy(context, null)
            }
        }
    }

    private suspend fun withPage(
        context: Context,
        profile: String? = null,
        origin: String = ORIGIN,
        binding: ((WebView) -> Boolean)? = null,
        destroyOnExit: Boolean = true,
        block: suspend (WebView) -> Unit,
    ) = withContext(Dispatchers.Main) {
        val view = WebView(context)
        try {
            if (binding != null) check(binding(view))
            if (profile != null) {
                ProfileStore.getInstance().getOrCreateProfile(profile)
                WebViewCompat.setProfile(view, profile)
                check(WebViewCompat.getProfile(view).name == profile)
            }
            view.settings.javaScriptEnabled = true
            view.settings.domStorageEnabled = true
            view.settings.blockNetworkLoads = true
            withTimeout(10_000) {
                suspendCancellableCoroutine { done ->
                    view.webViewClient = object : WebViewClient() {
                        override fun onPageFinished(view: WebView, url: String) {
                            if (url == origin && done.isActive) done.resume(Unit)
                        }
                    }
                    view.loadDataWithBaseURL(
                        origin,
                        "<p>Controlled native read fixture</p>",
                        "text/html",
                        "UTF-8",
                        origin,
                    )
                }
            }
            block(view)
        } finally {
            if (destroyOnExit) withContext(NonCancellable) { view.destroy() }
        }
    }

    private suspend fun evaluate(view: WebView, expression: String): String = withContext(Dispatchers.Main) {
        withTimeout(10_000) {
            suspendCancellableCoroutine { done ->
                view.evaluateJavascript(expression) { if (done.isActive) done.resume(it) }
            }
        }
    }

    private suspend fun setProxy(context: Context, port: Int?) = withContext(Dispatchers.Main) {
        check(WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE))
        withTimeout(10_000) {
            suspendCancellableCoroutine { done ->
                val complete = Runnable { if (done.isActive) done.resume(Unit) }
                val controller = ProxyController.getInstance()
                if (port == null) {
                    controller.clearProxyOverride(ContextCompat.getMainExecutor(context), complete)
                } else {
                    controller.setProxyOverride(
                        ProxyConfig.Builder().addProxyRule("http://127.0.0.1:$port").build(),
                        ContextCompat.getMainExecutor(context),
                        complete,
                    )
                }
            }
        }
    }

    private companion object {
        const val ORIGIN = "https://www.creative-comic.tw/"
        const val KEY = "source-session.android.ccc-candidate.v1"
        const val FIXTURE = "ccc-candidate-lifecycle-fixture"
    }
}
