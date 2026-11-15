package mihon.desktop.ui.browse

import eu.kanade.tachiyomi.network.DesktopCookieJar
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeout
import mihon.desktop.network.DesktopAuthenticatedSessionCommitter
import mihon.desktop.network.DesktopBrowserLoginTicket
import mihon.desktop.network.DesktopBrowserOpener
import mihon.desktop.network.DesktopNativeBrowserLoginOpener
import mihon.desktop.network.DesktopPreparedBrowserCommit
import mihon.desktop.network.DesktopSourceLoginSessionFactory
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.junit.jupiter.api.Assertions.assertAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tachiyomi.domain.source.service.AuthenticatedCookie
import tachiyomi.domain.source.service.AuthenticatedSession
import tachiyomi.domain.source.service.BrowserCommitResult
import tachiyomi.domain.source.service.SourceLoginState
import tachiyomi.domain.source.service.SourceMangaSearchService
import tachiyomi.domain.source.service.SourceQuery
import tachiyomi.domain.source.service.SourceQueryState
import java.util.concurrent.atomic.AtomicReference

class SourceBrowserRecoveryIntegrationTest {
    @Test
    fun `leaving after claim preserves the result and old failure without retry`() = runBlocking {
        MockWebServer().also { it.start() }.use { server ->
            server.enqueue(MockResponse(code = 401))
            server.enqueue(MockResponse(code = 200))
            val jar = DesktopCookieJar()
            val source =
                RecoverySource(
                    server.url("/").toString().removeSuffix("/"),
                    OkHttpClient.Builder().cookieJar(jar).build(),
                )
            val coordinator = SourceBrowseQueryCoordinator(SourceMangaSearchService())
            coordinator.load(source, 1, SourceQuery.Popular)
            val failed = assertInstanceOf(SourceQueryState.Failure::class.java, coordinator.state)
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val commit = DesktopPreparedBrowserCommit { claim ->
                assertTrue(claim())
                entered.complete(Unit)
                release.await()
                jar.commitAuthenticatedSession(
                    server.url("/"),
                    listOf(
                        okhttp3.Cookie.Builder().name("sid")
                            .value("saved-after-leaving").hostOnlyDomain(server.url("/").host).path("/").build(),
                    ),
                )
                BrowserCommitResult.Applied(setOf("sid"), 1)
            }
            val controller = DesktopSourceLoginController(
                DesktopSourceLoginSessionFactory(
                    DesktopAuthenticatedSessionCommitter(jar),
                    nativeBrowserOpener = DesktopNativeBrowserLoginOpener { _, _, ticket -> ticket.prepare(commit) },
                ),
                coordinator,
            )
            var actual: SourceLoginState? = null
            val pending = launch {
                actual = controller.login(source, DesktopSourceRecoveryIntent.OpenLogin(source.baseUrl, failed.request))
            }
            try {
                withTimeout(5_000) {
                    select<Unit> {
                        entered.onAwait { }
                        pending.onJoin { error("Native factory completed before the local claim") }
                    }
                }
                pending.cancel()
                release.complete(Unit)
                withTimeout(5_000) { pending.join() }
                assertAll(
                    { assertInstanceOf(SourceLoginState.Authenticated::class.java, actual) },
                    { assertSame(failed, coordinator.state) },
                    { assertEquals(1, server.requestCount) },
                    { assertEquals("saved-after-leaving", jar.get(server.url("/")).single().value) },
                )
            } finally {
                release.complete(Unit)
                pending.cancel()
                pending.join()
            }
        }
    }

    @Test
    fun `claimed native commit rejects cancellation and reports authentication`() = runBlocking {
        MockWebServer().also { it.start() }.use { server ->
            server.enqueue(MockResponse(code = 401))
            server.enqueue(MockResponse(code = 200))
            val jar = DesktopCookieJar()
            val source =
                RecoverySource(
                    server.url("/").toString().removeSuffix("/"),
                    OkHttpClient.Builder().cookieJar(jar).build(),
                )
            val coordinator = SourceBrowseQueryCoordinator(SourceMangaSearchService())
            coordinator.load(source, 1, SourceQuery.Popular)
            val request = requireNotNull(coordinator.state).request
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val commit = DesktopPreparedBrowserCommit { claim ->
                assertTrue(claim())
                entered.complete(Unit)
                release.await()
                jar.commitAuthenticatedSession(
                    server.url("/"),
                    listOf(
                        okhttp3.Cookie.Builder().name("sid")
                            .value("claimed-local-value").hostOnlyDomain(server.url("/").host).path("/").build(),
                    ),
                )
                BrowserCommitResult.Applied(setOf("sid"), 1)
            }
            val controller = DesktopSourceLoginController(
                DesktopSourceLoginSessionFactory(
                    DesktopAuthenticatedSessionCommitter(jar),
                    nativeBrowserOpener = DesktopNativeBrowserLoginOpener { _, _, ticket -> ticket.prepare(commit) },
                ),
                coordinator,
            )
            val attempt = controller.newAttempt()
            val actions = DesktopSourceLoginUiActions(controller::submitCookies, controller::cancel)
            val dialog = actions.open(attempt, source.baseUrl)
            val pending =
                async {
                    controller.login(source, DesktopSourceRecoveryIntent.OpenLogin(source.baseUrl, request), attempt)
                }
            try {
                withTimeout(5_000) {
                    select<Unit> {
                        entered.onAwait { }
                        pending.onAwait {
                            error("Native factory completed before the local claim: ${it::class.simpleName}")
                        }
                    }
                }
                assertEquals(
                    dialog,
                    actions.cancel(dialog),
                    "Cancellation losing to the actual local claim must retain the dialog",
                )
                assertFalse(pending.isCompleted)
            } finally {
                release.complete(Unit)
                if (!entered.isCompleted) pending.cancel()
                pending.join()
            }
            val result = pending.await()
            assertInstanceOf(SourceLoginState.Authenticated::class.java, result)
            assertEquals(null, actions.complete(dialog, attempt, result))
            assertEquals("claimed-local-value", jar.get(server.url("/")).single().value)
            assertEquals(2, server.requestCount)
        }
    }

    @Test
    fun `current authenticated request retries once after the real Cookie commit`() = recovery(false, false)

    @Test
    fun `replaced source retains the real committed session but never retries the old source instance`() = recovery(
        true,
        false,
    )

    @Test
    fun `changed query never retries its earlier authenticated request`() = recovery(false, true)

    private fun recovery(replaceSource: Boolean, changeQuery: Boolean) = runBlocking {
        MockWebServer().also { it.start() }.use { server ->
            server.enqueue(MockResponse(code = 401))
            server.enqueue(MockResponse(code = 200))
            val jar = DesktopCookieJar()
            val client = OkHttpClient.Builder().cookieJar(jar).build()
            val source = RecoverySource(server.url("/").toString().removeSuffix("/"), client)
            val current = AtomicReference<Source>(source)
            val coordinator = SourceBrowseQueryCoordinator(SourceMangaSearchService())
            coordinator.load(source, 1, SourceQuery.Search("captured", FilterList()))
            val failed = assertInstanceOf(SourceQueryState.Failure::class.java, coordinator.state)
            val ticket = CompletableDeferred<DesktopBrowserLoginTicket>()
            val controller = DesktopSourceLoginController(
                DesktopSourceLoginSessionFactory(
                    DesktopAuthenticatedSessionCommitter(jar),
                    DesktopBrowserOpener { _, completion ->
                        ticket.complete(completion)
                        true
                    },
                ),
                coordinator,
                isCurrentSource = { id, original -> id == source.id && current.get() === original },
            )
            val pending = async {
                controller.login(source, DesktopSourceRecoveryIntent.OpenLogin(source.baseUrl, failed.request))
            }
            val completion = try {
                withTimeout(5_000) {
                    select<DesktopBrowserLoginTicket> {
                        ticket.onAwait { it }
                        pending.onAwait {
                            error("Login completed before registering a ticket: ${it::class.simpleName}")
                        }
                    }
                }
            } catch (error: Throwable) {
                pending.cancel()
                pending.join()
                throw error
            }
            if (replaceSource) current.set(RecoverySource(source.baseUrl, client))
            if (changeQuery) coordinator.load(source, 1, SourceQuery.Search("new-query", FilterList()))
            assertTrue(
                completion.complete(
                    AuthenticatedSession(
                        listOf(
                            AuthenticatedCookie(
                                "sid",
                                "local-session",
                                server.url("/").host,
                                true,
                                "/",
                                null,
                                false,
                                true,
                            ),
                        ),
                    ),
                ),
            )
            assertInstanceOf(SourceLoginState.Authenticated::class.java, pending.await())
            assertFalse(completion.complete(AuthenticatedSession(emptyList())))
            assertEquals("local-session", jar.get(server.url("/")).single().value)
            assertEquals(if (replaceSource) 1 else 2, server.requestCount)
            if (changeQuery) assertEquals("new-query", (coordinator.state!!.request.query as SourceQuery.Search).query)
            if (!replaceSource && !changeQuery) {
                assertEquals(failed.request, coordinator.state!!.request)
                assertEquals("sid=local-session", server.takeRequest().let { server.takeRequest().headers["Cookie"] })
            }
        }
    }

    private class RecoverySource(override val baseUrl: String, override val client: OkHttpClient) : HttpSource() {
        override val id = 9433L
        override val name = "Recovery source"
        override val lang = "en"
        override val supportsLatest = false
        override fun popularMangaRequest(page: Int) = Request.Builder().url("$baseUrl/popular").build()
        override fun popularMangaParse(response: Response) = MangasPage(emptyList(), false)
        override fun latestUpdatesRequest(page: Int) = popularMangaRequest(page)
        override fun latestUpdatesParse(response: Response) = popularMangaParse(response)
        override fun searchMangaRequest(
            page: Int,
            query: String,
            filters: FilterList,
        ) = Request.Builder().url("$baseUrl/search?q=$query").build()
        override fun searchMangaParse(response: Response) = popularMangaParse(response)
        override fun mangaDetailsParse(response: Response) = SManga.create()
        override fun chapterListParse(response: Response) = emptyList<SChapter>()
        override fun chapterPageParse(response: Response) = SChapter.create()
        override fun pageListParse(response: Response) = emptyList<Page>()
        override fun imageUrlParse(response: Response) = ""
    }
}
