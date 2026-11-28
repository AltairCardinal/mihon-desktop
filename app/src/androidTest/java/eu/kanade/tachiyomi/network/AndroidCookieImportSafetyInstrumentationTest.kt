package eu.kanade.tachiyomi.network

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.webkit.CookieManager
import androidx.test.platform.app.InstrumentationRegistry
import eu.kanade.tachiyomi.ui.webview.WebViewActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mihon.domain.sync.security.SyncSecureStore
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Headers
import okhttp3.Request
import okhttp3.Response
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Each method is invoked in a fresh real process; the crash/recovery pair preserves app data. */
class AndroidCookieImportSafetyInstrumentationTest {
    private val network get() = Injekt.get<NetworkHelper>()
    private val store get() = Injekt.get<SyncSecureStore>()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val host = "127.0.0.1"
    private val scope = CookieScope("native-safety", setOf(host))
    private val rootUrl get() = okhttp3.HttpUrl.Builder().scheme("https").host(host).build()
    private val base = "https://$host/"

    @Test fun preconditionsBudgetsSessionsAndDelete() = runBlocking {
        ready()
        val old = cookie("before")
        set(old)
        try {
            assertEquals(
                AndroidCookieImportResult.Conflict,
                network.sessions.applyPatch(
                    scope,
                    listOf(old.copy(value = "after")),
                ),
            )
            assertEquals(
                AndroidCookieImportResult.NeedsAdapter,
                network.sessions.applyPatch(
                    scope,
                    listOf(old.copy(expiresAt = null)),
                    expected = listOf(old),
                ),
            )
            assertEquals(
                AndroidCookieImportResult.BudgetExceeded,
                network.sessions.applyPatch(
                    scope,
                    (0..16).map { old.copy(name = "rs03_$it") },
                ),
            )
            assertTrue(store.read(KEY) == null)
            assertEquals(
                AndroidCookieImportResult.Applied,
                network.sessions.applyPatch(
                    scope,
                    listOf(old.copy(value = "after")),
                    expected = listOf(old),
                ),
            )
            assertEquals(
                AndroidCookieImportResult.Applied,
                network.sessions.applyPatch(
                    scope,
                    emptyList(),
                    setOf(old.key),
                    listOf(old.copy(value = "after")),
                ),
            )
            assertFalse(network.cookieJar.get(rootUrl).any { it.name == old.name })
            assertTrue(store.read(KEY) == null)
        } finally {
            clear(old.name)
        }
    }

    @Test fun cancellationBeforeAndAfterClaim() = runBlocking {
        ready()
        clear("rs03_native")
        val caught = AtomicInteger()
        val early = launch(Dispatchers.IO) {
            cancel()
            try {
                network.sessions.applyPatch(scope, listOf(cookie("cancelled")))
            } catch (
                _: CancellationException,
            ) {
                caught.incrementAndGet()
            }
        }
        early.join()
        assertEquals(1, caught.get())
        assertFalse(CookieManager.getInstance().getCookie(base).orEmpty().contains("rs03_native="))
        val release = blockMain()
        val completed = AtomicReference<AndroidCookieImportResult>()
        try {
            val claimed = launch(Dispatchers.IO) {
                completed.set(
                    network.sessions.applyPatch(
                        scope,
                        listOf(cookie("committed")),
                    ),
                )
            }
            awaitPending()
            claimed.cancel()
            release.countDown()
            claimed.join()
            assertEquals(AndroidCookieImportResult.Applied, completed.get())
            assertTrue(store.read(KEY) == null)
        } finally {
            release.countDown()
            clear("rs03_native")
        }
    }

    @Test fun realNativeExpiryClampingCompensatesCompleteGroup() = runBlocking {
        ready()
        val old = listOf(cookie("before"), cookie("before2").copy(name = "rs03_native2"))
        old.forEach { set(it) }
        try {
            val desired = listOf(
                old[0].copy(value = "after"),
                old[1].copy(
                    value = "after2",
                    expiresAt = 2114380800000L,
                ),
            )
            assertEquals(
                AndroidCookieImportResult.NativeFailure,
                network.sessions.applyPatch(
                    scope,
                    desired,
                    expected = old,
                ),
            )
            val actual = network.cookieJar.exportSession(scope, setOf(rootUrl)) as AndroidCookieExportResult.Exported
            assertEquals(old.toSet(), actual.snapshot.cookies.filter { it.name in old.map { c -> c.name } }.toSet())
            assertTrue(store.read(KEY) == null)
        } finally {
            old.forEach { clear(it.name) }
        }
    }

    @Test fun unreadBodyAndTrailerKeepOldCallOutsideImport() = runBlocking {
        ready()
        MockWebServer().also { it.start() }.use { server ->
            val targetScope = CookieScope("trailer", setOf(server.hostName))
            val target = cookie("new").copy(canonicalDomain = server.hostName)
            server.enqueue(
                MockResponse.Builder().chunkedBody("body", 1)
                    .trailers(Headers.headersOf("Set-Cookie", "rs03_trailer=fixed; Path=/")).build(),
            )
            network.client.newCall(Request.Builder().url(server.url("/")).build()).execute().use { response ->
                assertEquals(AndroidCookieImportResult.Busy, network.sessions.applyPatch(targetScope, listOf(target)))
                assertEquals("body", response.body.string())
            }
            assertEquals(
                AndroidCookieImportResult.NeedsAdapter,
                network.sessions.applyPatch(
                    targetScope,
                    listOf(target),
                ),
            )
            setRaw(server.url("/").toString(), "rs03_trailer=; Path=/; Max-Age=0")
            assertTrue(store.read(KEY) == null)
        }
    }

    @Test fun actualActivityExitDoesNotReopenColdAdmission() = runBlocking {
        ready()
        MockWebServer().also { it.start() }.use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest) =
                    MockResponse.Builder().body("<html>owned</html>").build()
            }
            val activity = instrumentation.startActivitySync(
                WebViewActivity.newIntent(
                    instrumentation.targetContext,
                    server.url("/").toString(),
                ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
            )
            instrumentation.waitForIdleSync()
            withTimeout(10_000) {
                var nativeView = false
                while (!nativeView) {
                    instrumentation.runOnMainSync {
                        fun contains(view: android.view.View): Boolean = view is android.webkit.WebView ||
                            (
                                view is android.view.ViewGroup &&
                                    (0 until view.childCount).any { contains(view.getChildAt(it)) }
                                )
                        nativeView = contains(activity.window.decorView)
                    }
                    if (!nativeView) delay(10)
                }
            }
            instrumentation.runOnMainSync { activity.finish() }
            instrumentation.waitForIdleSync()
            assertEquals(
                AndroidCookieImportResult.NeedsRestart,
                network.sessions.applyPatch(
                    scope,
                    listOf(cookie("new")),
                ),
            )
            assertTrue(store.read(KEY) == null)
        }
    }

    @Test fun uppercaseDomainCannotDeleteExistingCanonicalCookie() = runBlocking {
        ready()
        val url = "https://localhost/"
        setRaw(url, "rs03_alias=before; Path=/; HttpOnly; SameSite=Lax; Max-Age=3600")
        try {
            assertTrue(CookieManager.getInstance().getCookie(url).orEmpty().contains("rs03_alias=before"))
            val aliased = cookie("after").copy(name = "rs03_alias", canonicalDomain = "LOCALHOST")
            assertEquals(
                AndroidCookieImportResult.NeedsAdapter,
                network.sessions.applyPatch(
                    CookieScope(
                        "alias",
                        setOf("LOCALHOST"),
                    ),
                    listOf(aliased),
                ),
            )
            assertTrue(
                "Noncanonical input must preserve the canonical native preimage",
                CookieManager.getInstance().getCookie(url).orEmpty().contains("rs03_alias=before"),
            )
            assertTrue(store.read(KEY) == null)
        } finally {
            setRaw(url, "rs03_alias=; Path=/; Max-Age=0")
        }
    }

    @Test fun recoveryProfileLimitationNeverTouchesDefaultNativeStore() = runBlocking {
        ready()
        val old = cookie("before")
        set(old)
        try {
            eu.kanade.tachiyomi.util.system.WebViewUtil.storageAccessible = false
            assertEquals(
                AndroidCookieImportResult.NeedsAdapter,
                network.sessions.applyPatch(
                    scope,
                    listOf(old.copy(value = "after")),
                    expected = listOf(old),
                ),
            )
            assertEquals(AndroidCookieImportResult.NeedsAdapter, network.sessions.recover())
            assertFalse(network.sessions.allowWebView())
            assertTrue(CookieManager.getInstance().getCookie(base).orEmpty().contains("rs03_native=before"))
            assertTrue(store.read(KEY) == null)
        } finally {
            eu.kanade.tachiyomi.util.system.WebViewUtil.storageAccessible = true
            clear(old.name)
        }
    }

    @Test fun hiddenCloudflareViewAlsoClosesColdAdmission() = runBlocking {
        ready()
        MockWebServer().also { it.start() }.use { server ->
            val requests = AtomicInteger()
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = if (requests.incrementAndGet() == 1) {
                    MockResponse.Builder().code(
                        403,
                    ).addHeader("Server", "cloudflare").body("<div id=\"challenge-error-title\">fixture</div>").build()
                } else {
                    MockResponse.Builder().body("<html>no challenge</html>").build()
                }
            }
            assertThrows(IOException::class.java) {
                network.client.newCall(Request.Builder().url(server.url("/")).build()).execute().close()
            }
            assertTrue(requests.get() >= 2)
            assertEquals(
                AndroidCookieImportResult.NeedsRestart,
                network.sessions.applyPatch(
                    scope,
                    listOf(cookie("new")),
                ),
            )
        }
    }

    @Test fun prepareRealProcessCrashCheckpoint() = runBlocking {
        ready()
        val old = cookie("rs03_secret_before_75dfc").copy(name = "rs03_restart")
        set(old)
        val release = CountDownLatch(1)
        val entered = CountDownLatch(1)
        val triggerUi = CountDownLatch(1)
        val uiDone = CountDownLatch(1)
        val pendingUi = AtomicInteger()
        val clearedUi = AtomicInteger()
        Handler(Looper.getMainLooper()).post {
            entered.countDown()
            if (triggerUi.await(15, TimeUnit.SECONDS)) {
                eu.kanade.presentation.more.settings.screen.clearWebsiteCookiesForSettings(
                    network,
                    onCleared = { clearedUi.incrementAndGet() },
                    onPending = { pendingUi.incrementAndGet() },
                )
                uiDone.countDown()
            }
            release.await(30, TimeUnit.SECONDS)
        }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        launch(Dispatchers.IO) {
            network.sessions.applyPatch(
                scope,
                listOf(old.copy(value = "rs03_secret_after_75dfc")),
                expected = listOf(old),
            )
        }
        try {
            awaitPending()
            triggerUi.countDown()
            assertTrue(uiDone.await(5, TimeUnit.SECONDS))
            assertEquals(1, pendingUi.get())
            assertEquals(0, clearedUi.get())
            assertThrows(IOException::class.java) { network.cookieJar.get(rootUrl) }
            assertFalse(network.sessions.allowWebView())
            MockWebServer().also { it.start() }.use { server ->
                val failed = CountDownLatch(1)
                val count = AtomicInteger()
                network.client.newCall(Request.Builder().url(server.url("/")).build()).enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        count.incrementAndGet()
                        failed.countDown()
                    }
                    override fun onResponse(call: Call, response: Response) {
                        response.close()
                        failed.countDown()
                    }
                })
                assertTrue(
                    failed.await(
                        10,
                        TimeUnit.SECONDS,
                    ),
                )
                assertEquals(
                    1,
                    count.get(),
                )
                assertEquals(
                    0,
                    server.requestCount,
                )
            }
            val files = java.io.File(
                instrumentation.targetContext.noBackupFilesDir,
                "sync-secrets",
            ).listFiles().orEmpty()
            val records = files.filter { it.extension == "record" }
            assertTrue(records.isNotEmpty())
            for (needle in listOf("rs03_secret_before_75dfc", "rs03_secret_after_75dfc").map { it.toByteArray() }) {
                assertTrue(
                    records.none { file ->
                        val bytes = file.readBytes()
                        bytes.indices.any { start ->
                            start + needle.size <= bytes.size &&
                                needle.indices.all { bytes[start + it] == needle[it] }
                        }
                    },
                )
            }
            CookieManager.getInstance().flush()
            instrumentation.sendStatus(
                0,
                Bundle().apply {
                    putString(
                        "rs03_checkpoint",
                        "prepared",
                    )
                    putInt(
                        "rs03_pid",
                        Process.myPid(),
                    )
                },
            )
            Process.killProcess(Process.myPid())
        } finally {
            release.countDown()
        }
    }

    @Test fun verifyRealProcessStartupRecovery() = runBlocking {
        withTimeout(15_000) {
            while (network.sessions.status == AndroidCookieSessionStatus.Initializing ||
                network.sessions.status == AndroidCookieSessionStatus.Applying
            ) {
                delay(10)
            }
        }
        val result = network.sessions.recover()
        assertTrue(result == AndroidCookieImportResult.Restored || result == AndroidCookieImportResult.NothingPending)
        ready()
        assertTrue(
            network.cookieJar.get(rootUrl).any {
                it.name == "rs03_restart" && it.value == "rs03_secret_before_75dfc"
            },
        )
        assertTrue(store.read(KEY) == null)
        MockWebServer().also { it.start() }.use { server ->
            server.enqueue(MockResponse.Builder().body("old authority").build())
            val request = Request.Builder().url(server.url("/").newBuilder().host(host).build()).build()
            network.client.newCall(request).execute().use {
                assertEquals(
                    200,
                    it.code,
                )
            }
            val sentCookie = server.takeRequest().headers["Cookie"].orEmpty()
            assertTrue(sentCookie.contains("rs03_restart=rs03_secret_before_75dfc"))
        }
        instrumentation.sendStatus(
            0,
            Bundle().apply {
                putString(
                    "rs03_recovery",
                    "restored",
                )
                putInt(
                    "rs03_pid",
                    Process.myPid(),
                )
            },
        )
        clear("rs03_restart")
    }

    private suspend fun ready() {
        withTimeout(15_000) {
            while (network.sessions.status != AndroidCookieSessionStatus.Ready) delay(10)
        }
    }

    @Test
    fun nestedBareSameJarUnreadTrailerCannotBorrowOuterBinding() = runBlocking {
        ready()
        MockWebServer().also { it.start() }.use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    if (request.url.encodedPath == "/held") {
                        MockResponse.Builder().chunkedBody("old body", 2)
                            .trailers(Headers.headersOf("Set-Cookie", "rs03_nested=old; Path=/; Max-Age=3600"))
                            .build()
                    } else {
                        MockResponse.Builder().body("outer").build()
                    }
            }
            val url = server.url("/")
            setRaw(url.toString(), "rs03_nested=; Path=/; Max-Age=0")
            val bare = okhttp3.OkHttpClient.Builder().cookieJar(network.cookieJar).build()
            var held: Response? = null
            val consumedOuter = CountDownLatch(1)
            val releaseOuter = CountDownLatch(1)
            try {
                val outer = network.client.newBuilder().addInterceptor { chain ->
                    held = bare.newCall(Request.Builder().url(server.url("/held")).build()).execute()
                    val response = chain.proceed(chain.request())
                    response.body.string()
                    consumedOuter.countDown()
                    check(releaseOuter.await(10, TimeUnit.SECONDS))
                    response
                }.build()
                val request = async(Dispatchers.IO) {
                    outer.newCall(Request.Builder().url(server.url("/outer")).build()).execute().close()
                }
                val desired = cookie("new").copy(name = "rs03_nested", canonicalDomain = url.host)
                assertTrue(consumedOuter.await(10, TimeUnit.SECONDS))
                assertEquals(
                    AndroidCookieImportResult.Busy,
                    network.sessions.applyPatch(CookieScope("nested", setOf(url.host)), listOf(desired)),
                )
                releaseOuter.countDown()
                request.await()
                assertEquals(
                    AndroidCookieImportResult.NeedsAdapter,
                    network.sessions.applyPatch(CookieScope("nested", setOf(url.host)), listOf(desired)),
                )
                held?.body?.string()
                assertTrue(store.read(KEY) == null)
            } finally {
                releaseOuter.countDown()
                held?.close()
                setRaw(url.toString(), "rs03_nested=; Path=/; Max-Age=0")
                bare.connectionPool.evictAll()
                bare.dispatcher.executorService.shutdown()
            }
        }
    }

    @Test fun publicReadsAcrossJarInstancesCloseColdAdmission() = runBlocking {
        ready()
        AndroidCookieJar().get(rootUrl)
        assertEquals(AndroidCookieImportResult.NeedsAdapter, network.sessions.applyPatch(scope, listOf(cookie("new"))))
        assertTrue(store.read(KEY) == null)
    }

    @Test fun ordinaryManagedSaveRemainsLocalAndClosesImportAdmission() = runBlocking {
        ready()
        MockWebServer().also { it.start() }.use { server ->
            val url = server.url("/")
            server.enqueue(
                MockResponse.Builder().body("ordinary")
                    .addHeader("Set-Cookie", "rs03_written=fixed; Path=/; Max-Age=3600; SameSite=Lax").build(),
            )
            try {
                network.client.newCall(Request.Builder().url(url).build()).execute().close()
                val group = CookieScope("written", setOf(url.host))
                val native = network.cookieJar.exportSession(group, setOf(url)) as AndroidCookieExportResult.Exported
                assertTrue(native.snapshot.cookies.any { it.name == "rs03_written" && it.value == "fixed" })
                val next = cookie("new").copy(canonicalDomain = url.host)
                assertEquals(AndroidCookieImportResult.NeedsAdapter, network.sessions.applyPatch(group, listOf(next)))
            } finally {
                setRaw(url.toString(), "rs03_written=; Path=/; Max-Age=0")
            }
        }
    }
    private suspend fun awaitPending() {
        withTimeout(10_000) { while (store.read(KEY) == null) delay(5) }
    }
    private fun blockMain(): CountDownLatch {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        Handler(Looper.getMainLooper()).post {
            entered.countDown()
            release.await(30, TimeUnit.SECONDS)
        }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        return release
    }
    private fun cookie(value: String) = SessionCookie(
        "rs03_native",
        value,
        host,
        true,
        "/",
        (System.currentTimeMillis() / 1000 + 3600) * 1000,
        false,
        true,
        SessionCookieSameSite.LAX,
        partitionKnowledge = CookiePartitionKnowledge.UNPARTITIONED,
    )
    private fun set(cookie: SessionCookie) {
        val date = java.text.SimpleDateFormat(
            "EEE, dd MMM yyyy HH:mm:ss 'GMT'",
            java.util.Locale.US,
        ).apply { timeZone = java.util.TimeZone.getTimeZone("GMT") }
        val expiry = date.format(java.util.Date(cookie.expiresAt!!))
        setRaw(base, "${cookie.name}=${cookie.value}; Path=/; HttpOnly; SameSite=Lax; Expires=$expiry")
    }
    private fun clear(name: String) = setRaw(base, "$name=; Path=/; Max-Age=0")
    private fun setRaw(url: String, line: String) {
        val done = CountDownLatch(1)
        var accepted = false
        instrumentation.runOnMainSync {
            CookieManager.getInstance().setCookie(
                url,
                line,
            ) {
                accepted = it
                done.countDown()
            }
        }
        assertTrue(done.await(10, TimeUnit.SECONDS))
        assertTrue(accepted)
    }
    private companion object {
        const val KEY = "source-session.android.pending.v1"
    }
}
