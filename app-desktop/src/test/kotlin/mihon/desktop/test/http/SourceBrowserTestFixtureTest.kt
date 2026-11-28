package mihon.desktop.test.http

import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mihon.desktop.di.inMemoryDesktopPreferenceStore
import mihon.desktop.di.initDesktopDIForTest
import mihon.desktop.platform.DesktopNetworkHelper
import mihon.desktop.ui.browse.DesktopSourceLoginUiActions
import mihon.desktop.ui.browse.SourceBrowseQueryCoordinator
import mihon.desktop.ui.browse.SourceBrowseTestModeBridge
import mihon.desktop.ui.browse.SourceBrowseTestModeObservationPort
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.Isolated
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.source.service.SourceMangaSearchService
import tachiyomi.domain.source.service.SourceQuery
import tachiyomi.domain.source.service.SourceQueryState
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse

@Isolated
class SourceBrowserTestFixtureTest {
    private val http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()

    @Test
    fun `prepared fixture registers the actual source and managed HTTP consumes only a completed local login`(
        @TempDir root: File,
    ) = runBlocking {
        val previous = Injekt
        val context = initDesktopDIForTest(root, inMemoryDesktopPreferenceStore())
        var fixture: SourceBrowserTestFixture? = null
        val server = embeddedServer(CIO, host = "127.0.0.1", port = 0) {
            testHttpServer(sourceBrowserFixture = { fixture })
        }.start()
        try {
            val base = "http://127.0.0.1:${server.resolvedConnectors().single().port}"
            fixture = SourceBrowserTestFixture(root, Injekt.get(), base, verifyProfile = {})
            val manager = Injekt.get<SourceManager>()
            assertNull(manager.get(SOURCE_ID), "An unprepared fixture must not register a source")
            assertEquals(200, request(base, "/test/source-browser/prepare", post = true).statusCode())
            val source = requireNotNull(manager.get(SOURCE_ID))
            assertTrue(manager.getOnlineSources().any { it === source })
            assertSame(source, manager.get(SOURCE_ID))
            val query = SourceBrowseQueryCoordinator(SourceMangaSearchService())
            query.load(source, 1, SourceQuery.Popular)
            val failed = query.state
            assertTrue(failed is SourceQueryState.Failure, "Unauthenticated catalog must fail")
            val page = request(base, "/test/source-browser/site/")
            assertEquals(200, page.statusCode())
            assertTrue(page.body().contains("Establish test session"))
            val submitted = request(base, "/test/source-browser/site/login", post = true)
            assertEquals(303, submitted.statusCode())
            val cookie = requireNotNull(submitted.headers().firstValue("Set-Cookie").orElse(null))
            assertTrue(cookie.contains("HttpOnly") && cookie.contains("Max-Age="))
            val helper = Injekt.get<DesktopNetworkHelper>()
            helper.cookieJar.receiveSetCookie(base.toHttpUrl(), listOf(cookie))
            query.load(source, 1, SourceQuery.Popular)
            val accepted = query.state
            assertTrue(accepted is SourceQueryState.Content, "Production managed HTTP must accept the local cookie")
            val state = request(base, "/test/source-browser/state").body()
            val json = Json.parseToJsonElement(state).jsonObject
            assertEquals("1", json.getValue("unauthorized").jsonPrimitive.content)
            assertEquals("1", json.getValue("authorized").jsonPrimitive.content)
            assertEquals("1", json.getValue("logins").jsonPrimitive.content)
            assertFalse(state.contains(cookie.substringBefore(';')))
            fixture.close()
            assertNull(manager.get(SOURCE_ID))
            assertEquals(503, request(base, "/test/source-browser/prepare", post = true).statusCode())
            assertEquals(503, request(base, "/test/source-browser/site/login", post = true).statusCode())
        } finally {
            fixture?.close()
            server.stop(0, 0)
            context.closeAndJoin()
            Injekt = previous
        }
    }

    @Test
    fun `fixture reload advances the live page generation once and rejects stale or closed callers`(
        @TempDir root: File,
    ) = runBlocking {
        val previous = Injekt
        val context = initDesktopDIForTest(root, inMemoryDesktopPreferenceStore())
        var fixture: SourceBrowserTestFixture? = null
        var port: SourceBrowseTestModeObservationPort? = null
        val server = embeddedServer(CIO, host = "127.0.0.1", port = 0) {
            testHttpServer(sourceBrowserFixture = { fixture })
        }.start()
        try {
            val base = "http://127.0.0.1:${server.resolvedConnectors().single().port}"
            fixture = SourceBrowserTestFixture(root, Injekt.get(), base, verifyProfile = {})
            assertEquals(200, request(base, "/test/source-browser/prepare", post = true).statusCode())
            val source = requireNotNull(Injekt.get<SourceManager>().get(SOURCE_ID))
            val coordinator = SourceBrowseQueryCoordinator(SourceMangaSearchService())
            coordinator.load(source, 1, SourceQuery.Popular)
            val initial = requireNotNull(coordinator.state).request
            val reload = "/test/source-browser/reload"
            val route = "$reload?generation=${initial.generation}"
            assertEquals(409, request(base, route, post = true).statusCode())

            val livePort = SourceBrowseTestModeObservationPort(
                sourceId = source.id,
                coordinator = coordinator,
                scope = CoroutineScope(Dispatchers.Default),
                currentLogin = { null },
                setLogin = {},
                loginActions = DesktopSourceLoginUiActions({ _, _ -> false }, { false }),
                pageSource = source,
            )
            port = livePort
            SourceBrowseTestModeBridge.install(livePort)
            assertEquals(400, request(base, reload, post = true).statusCode())
            val competingCalls = List(2) {
                async(Dispatchers.IO) { request(base, route, post = true).statusCode() }
            }
            assertEquals(listOf(200, 409), competingCalls.awaitAll().sorted())

            val latest = requireNotNull(coordinator.state)
            assertTrue(latest is SourceQueryState.Failure)
            assertEquals(initial.copy(generation = initial.generation + 1), latest.request)
            assertEquals(409, request(base, route, post = true).statusCode())

            livePort.close()
            val closedRoute = "$reload?generation=${latest.request.generation}"
            assertEquals(409, request(base, closedRoute, post = true).statusCode())
            assertSame(latest, coordinator.state)
            val state = Json.parseToJsonElement(request(base, "/test/source-browser/state").body()).jsonObject
            assertEquals("2", state.getValue("unauthorized").jsonPrimitive.content)
        } finally {
            port?.let {
                it.close()
                SourceBrowseTestModeBridge.clear(it)
            }
            fixture?.close()
            server.stop(0, 0)
            context.closeAndJoin()
            Injekt = previous
        }
    }

    @Test
    fun `ordinary profile cannot register or authenticate a fixture`(@TempDir root: File) = runBlocking {
        DesktopNetworkHelper(root.resolve("cache"), root.resolve("cookies.json")).use { helper ->
            var fixture: SourceBrowserTestFixture? = null
            val server = embeddedServer(CIO, host = "127.0.0.1", port = 0) {
                testHttpServer(sourceBrowserFixture = { fixture })
            }.start()
            try {
                val base = "http://127.0.0.1:${server.resolvedConnectors().single().port}"
                fixture = SourceBrowserTestFixture(root, helper, base)
                assertEquals(403, request(base, "/test/source-browser/prepare", post = true).statusCode())
                assertEquals(503, request(base, "/test/source-browser/site/login", post = true).statusCode())
            assertEquals(503, request(base, "/test/source-browser/reload?generation=1", post = true).statusCode())
            } finally {
                fixture?.close()
                server.stop(0, 0)
            }
        }
    }

    private fun request(base: String, path: String, post: Boolean = false): HttpResponse<String> = http.send(
        HttpRequest.newBuilder(URI.create(base + path)).apply {
            if (post) POST(HttpRequest.BodyPublishers.noBody())
        }.build(),
        HttpResponse.BodyHandlers.ofString(),
    )

    private companion object {
        const val SOURCE_ID = 9_876_543_211L
    }
}
