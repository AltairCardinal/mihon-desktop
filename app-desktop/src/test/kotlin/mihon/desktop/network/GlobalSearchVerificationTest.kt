package mihon.desktop.network

import eu.kanade.tachiyomi.network.asObservableSuccess
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.online.HttpSource
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mihon.desktop.platform.DesktopNetworkHelper
import mihon.desktop.platform.browser.DesktopSourceBrowserController
import mihon.desktop.platform.browser.DesktopSourceBrowserPurpose
import mihon.desktop.settings.DesktopAppPreferences
import mihon.desktop.settings.GlobalNetworkMode
import mihon.desktop.ui.browse.DesktopGlobalSearchCoordinator
import mihon.desktop.ui.cloudflare.DesktopChallengeHomeAction
import mihon.desktop.ui.cloudflare.DesktopChallengeLoginController
import mihon.domain.error.AppError
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import rx.schedulers.Schedulers
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.source.service.SourceMangaSearchService
import tachiyomi.domain.source.service.SourceQueryState
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class GlobalSearchVerificationTest {
    @Test
    fun `a reused request cannot impersonate another active source or keep its owner after completion`(
        @TempDir root: File,
    ) = runBlocking<Unit> {
        helper(root, CloudflareChallengeManager()).use { helper ->
            MockWebServer().use { server ->
                server.start()
                val first = LanguageSource(1, "en", server, helper)
                val second = LanguageSource(2, "zh", server, helper)
                val request = Request.Builder().url(server.url("/lookup")).build()
                SourceQueryVerification.during(first) {
                    val call = first.client.newCall(request)
                    assertSame(first, SourceQueryVerification.owner(call.clone().request())?.source)
                    SourceQueryVerification.during(second) {
                        second.client.newCall(request)
                        assertNull(SourceQueryVerification.owner(call.request()))
                    }
                    assertSame(first, SourceQueryVerification.owner(call.request())?.source)
                }
                assertNull(SourceQueryVerification.owner(request))
            }
        }
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `open website uses the requesting language source even when another language is registered first`(
        @TempDir root: File,
    ) = runBlocking<Unit> {
        lateinit var entry: DesktopSourceBrowserEntryRuntime
        val manager = CloudflareChallengeManager(openVerificationPage = { challenge, _ ->
            entry.openVerificationPage(challenge).isSuccess
        })
        helper(root, manager).use { helper ->
            MockWebServer().use { server ->
                server.start()
                server.enqueue(challengeResponse())
                val first = LanguageSource(1, "en", server, helper)
                val requested = LanguageSource(2, "zh", server, helper, lookupOnIo = true)
                val registry = mockk<SourceManager> {
                    every { getOnlineSources() } returns listOf(first, requested)
                    every { get(2L) } returns requested
                }
                val browser = mockk<DesktopSourceBrowserController>()
                val opened = mutableListOf<Long>()
                coEvery {
                    browser.open(any(), any(), any(), any(), any(), any(), any(), any())
                } coAnswers {
                    opened += firstArg<Long>()
                    assertTrue(secondArg<HttpSource>() === requested)
                    assertEquals(server.url("/"), thirdArg<HttpUrl>())
                    val context = arg<SourceBrowserNetworkContext>(3)
                    assertTrue(context.isolatedBrowse)
                    assertEquals(0, context.headersFor(server.url("/")).size)
                    assertEquals(DesktopSourceBrowserPurpose.Verification, arg<DesktopSourceBrowserPurpose>(4))
                    assertTrue(arg<() -> Boolean>(7).invoke())
                    Result.success(Unit)
                }
                entry = DesktopSourceBrowserEntryRuntime(browser, registry, helper)
                DesktopGlobalSearchCoordinator(SourceMangaSearchService()).use { search ->
                    val emitted = async(start = CoroutineStart.UNDISPATCHED) { manager.challenges.first() }
                    val job = async(Dispatchers.IO) { search.search(listOf(requested), "private") }
                    val challenge = withTimeout(8_000) { emitted.await() }
                    try {
                        assertEquals("fixture.languages", challenge.requestingExtension)
                        val result = DesktopChallengeLoginController(manager).execute(
                            { challenge },
                            challenge,
                            DesktopChallengeHomeAction.OpenInApp,
                        )
                        assertTrue(result.dismiss, "Opening failed: ${challenge.state.value}")
                        assertEquals(listOf(2L), opened)
                        withTimeout(5_000) { job.await() }
                        val failure = search.state.queryStates.getValue(2L) as SourceQueryState.Failure
                        assertInstanceOf(AppError.Challenge::class.java, failure.error)
                        assertEquals(1, server.requestCount)
                        val replacement = LanguageSource(2, "zh", server, helper)
                        every { registry.getOnlineSources() } returns listOf(replacement)
                        every { registry.get(2L) } returns replacement
                        assertTrue(entry.openVerificationPage(challenge).isFailure)
                        assertEquals(listOf(2L), opened)
                    } finally {
                        challenge.cancelOrAwaitCommit()
                    }
                }
            }
        }
    }

    @Test
    fun `cancel covers late language responses in one search but leaves a new search eligible`(
        @TempDir root: File,
    ) = runBlocking<Unit> {
        val manager = CloudflareChallengeManager()
        helper(root, manager).use { helper ->
            MockWebServer().use { server ->
                val dismissed = CountDownLatch(1)
                val nextSearchDismissed = CountDownLatch(1)
                server.dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        if (request.url.encodedPath == "/zh") check(dismissed.await(8, TimeUnit.SECONDS))
                        if (request.url.encodedPath == "/fr") check(nextSearchDismissed.await(8, TimeUnit.SECONDS))
                        return challengeResponse()
                    }
                }
                server.start()
                helper.bindSourceOwner { if (it == 3L) "fixture.other" else "fixture.languages" }
                val first = LanguageSource(1, "en", server, helper)
                val second = LanguageSource(2, "zh", server, helper)
                val other = LanguageSource(3, "fr", server, helper)
                val prompts = mutableListOf<String>()
                val collector = launch(start = CoroutineStart.UNDISPATCHED) {
                    manager.challenges.collect { challenge ->
                        prompts += challenge.request.url.encodedPath
                        manager.recover(challenge, ChallengeRecoveryIntent.Cancel)
                        dismissed.countDown()
                        if (challenge.request.url.encodedPath == "/zh") nextSearchDismissed.countDown()
                    }
                }
                try {
                    DesktopGlobalSearchCoordinator(SourceMangaSearchService()).use { search ->
                        withTimeout(12_000) { search.search(listOf(first, second), "one") }
                        assertEquals(listOf("/en"), prompts)
                        val blocked = search.state.queryStates.getValue(2L) as SourceQueryState.Failure
                        assertInstanceOf(AppError.Challenge::class.java, blocked.error)
                        withTimeout(5_000) { search.search(listOf(second, other), "two") }
                        assertEquals(listOf("/en", "/zh", "/fr"), prompts)
                        assertEquals(4, server.requestCount)
                    }
                } finally {
                    dismissed.countDown()
                    nextSearchDismissed.countDown()
                    collector.cancel()
                }
            }
        }
    }

    private fun helper(root: File, manager: CloudflareChallengeManager) = DesktopNetworkHelper(
        root.resolve("cache"),
        root.resolve("cookies.json"),
        globalMode = GlobalNetworkMode.DIRECT,
        appPreferences = DesktopAppPreferences(InMemoryPreferenceStore()),
        challengeManager = manager,
    ).apply { bindSourceOwner { "fixture.languages" } }

    private fun challengeResponse() = MockResponse.Builder().code(403).addHeader("Cf-Mitigated", "challenge").build()

    private class LanguageSource(
        override val id: Long,
        override val lang: String,
        server: MockWebServer,
        helper: DesktopNetworkHelper,
        private val lookupOnIo: Boolean = false,
    ) : HttpSource() {
        override val name = "Languages"
        override val supportsLatest = false
        override val baseUrl = server.url("/").toString().trimEnd('/')
        override val client: OkHttpClient = helper.clientForSource(id).newBuilder()
            .addInterceptor { it.proceed(it.request()) }.build()

        override fun searchMangaRequest(page: Int, query: String, filters: FilterList): Request {
            val request = Request.Builder().url("$baseUrl/$lang?q=$query").build()
            if (lookupOnIo) {
                // The extension does an Rx lookup on another thread before it builds the final search request.
                client.newCall(request).asObservableSuccess().subscribeOn(Schedulers.io()).toBlocking().first().close()
            }
            return request
        }

        override fun searchMangaParse(response: Response) = MangasPage(emptyList(), false)
        override fun chapterPageParse(response: Response) = SChapter.create()
    }
}
