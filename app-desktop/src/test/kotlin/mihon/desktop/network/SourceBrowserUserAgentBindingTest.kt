package mihon.desktop.network

import eu.kanade.tachiyomi.network.DesktopCookieJar
import kotlinx.coroutines.runBlocking
import mihon.desktop.platform.DesktopNetworkHelper
import mihon.desktop.settings.GlobalNetworkMode
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.CertificatePinner
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.jupiter.api.Assertions.assertAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tachiyomi.domain.source.service.AuthenticatedCookie
import tachiyomi.domain.source.service.AuthenticatedSessionCommitter
import tachiyomi.domain.source.service.SourceLoginRequest
import java.io.File
import java.net.Proxy
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class SourceBrowserUserAgentBindingTest {
    @Test
    fun `an old outbound clearance cannot evict a newer valid binding`(@TempDir root: File) = runBlocking {
        Fixture(root).use { fixture ->
            fixture.bind("old-clearance", "old-agent")
            fixture.bind("new-clearance", "new-agent")
            val context = fixture.context(fixture.url)
            assertNull(
                fixture.manager.solverUserAgentForOutboundRequest(fixture.url, listOf("cf_clearance=old-clearance")),
            )
            val request = fixture.request(fixture.url)
            assertEquals(
                "new-agent",
                request.headers["User-Agent"],
                "A stale in-flight request must not remove the new authority",
            )
            assertTrue(context.isCurrent())
        }
    }

    @Test
    fun `custom certificate policy cannot be presented as a managed native network context`(@TempDir root: File) {
        Fixture(root).use { fixture ->
            val client = fixture.helper.client.newBuilder().certificatePinner(
                CertificatePinner.Builder()
                    .add(fixture.url.host, "sha256/AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=").build(),
            ).build()
            assertEquals(
                SourceBrowserContextResult.Unsupported(SourceBrowserContextFailure.SourceClientUnsupported),
                fixture.helper.browserNetworkContext(
                    71,
                    client,
                    Headers.headersOf("User-Agent", BASE_AGENT),
                    fixture.url,
                ),
            )
        }
    }

    @Test
    fun `invalid solver UA has a typed context failure without leaking its raw value`(
        @TempDir root: File,
    ) = runBlocking {
        Fixture(root).use { fixture ->
            fixture.bind("invalid-agent-cookie", "bad\\r\\nagent")
            val result = fixture.helper.browserNetworkContext(
                71,
                fixture.helper.client,
                Headers.headersOf("User-Agent", BASE_AGENT),
                fixture.url,
            )
            assertEquals(SourceBrowserContextResult.Unsupported(SourceBrowserContextFailure.InvalidHeaders), result)
            assertFalse(result.toString().contains("bad"))
        }
    }

    @Test
    fun `browser context UA equals the actual managed outbound clearance identity`(@TempDir root: File) = runBlocking {
        Fixture(root).use { fixture ->
            fixture.bind("clearance-one", "solver-agent")
            val observed = fixture.request(fixture.url)
            assertEquals("solver-agent", observed.headers["User-Agent"])
            assertTrue(observed.headers["Cookie"].orEmpty().contains("cf_clearance=clearance-one"))
            val context = fixture.context(fixture.url)
            assertEquals(observed.headers["User-Agent"], context.userAgent)
            assertTrue(context.isCurrent())
            assertFalse(context.toString().contains("clearance-one"))
        }
    }

    @Test
    fun `binding expiration removal replacement and same UA renewal invalidate old browser contexts`(
        @TempDir root: File,
    ) = runBlocking {
        Fixture(root).use { fixture ->
            fixture.bind("first", "same-agent")
            val expired = fixture.context(fixture.url)
            fixture.now.addAndGet(TimeUnit.HOURS.toMillis(2))
            val expiredCurrent = expired.isCurrent()
            fixture.now.set(System.currentTimeMillis())
            fixture.bind("second", "same-agent")
            val replaced = fixture.context(fixture.url)
            fixture.bind("third", "same-agent")
            val renewedCurrent = replaced.isCurrent()
            val mutated = fixture.context(fixture.url)
            fixture.helper.cookieJar.receiveSetCookie(
                fixture.url,
                listOf("cf_clearance=external-replacement; Path=/; Max-Age=3600; SameSite=Strict"),
            )
            val mutatedCurrent = mutated.isCurrent()
            fixture.bind("fourth", "same-agent")
            val cleared = fixture.context(fixture.url)
            fixture.helper.cookieJar.clearDomains(setOf(fixture.url.host))
            val clearedCurrent = cleared.isCurrent()
            assertAll(
                { assertFalse(expiredCurrent, "Credential expiration must invalidate the frozen identity") },
                { assertFalse(renewedCurrent, "Equal UA strings must not hide a new credential binding") },
                { assertFalse(mutatedCurrent, "A replaced clearance must invalidate the frozen identity") },
                { assertFalse(clearedCurrent, "A cleared Cookie must not keep a usable browser context") },
            )
        }
    }

    @Test
    fun `explicit Cookie provenance and unmatched extra clearances preserve the actual base UA`(
        @TempDir root: File,
    ) = runBlocking {
        Fixture(root).use { fixture ->
            fixture.bind("bound", "solver-agent", path = "/reader")
            val reader = fixture.url.resolve("/reader/chapter")!!
            val explicit = Headers.headersOf("User-Agent", BASE_AGENT, "Cookie", "cf_clearance=bound")
            assertEquals(BASE_AGENT, fixture.request(reader, explicit).headers["User-Agent"])
            assertEquals(BASE_AGENT, fixture.context(reader, explicit).userAgent)
            fixture.helper.cookieJar.receiveSetCookie(
                fixture.url,
                listOf("cf_clearance=unbound-root; Path=/; Max-Age=3600; SameSite=Strict"),
            )
            assertEquals(BASE_AGENT, fixture.request(reader).headers["User-Agent"])
            assertEquals(
                BASE_AGENT,
                fixture.context(reader).userAgent,
                "Jar presence alone must not override an ambiguous outbound clearance set",
            )
        }
    }

    @Test
    fun `path scoped authentication demonstrates that one global UA is not a universal HTTP policy`(
        @TempDir root: File,
    ) = runBlocking {
        Fixture(root).use { fixture ->
            fixture.bind("reader-only", "reader-agent", path = "/reader")
            val reader = fixture.request(fixture.url.resolve("/reader/chapter")!!)
            val catalog = fixture.request(fixture.url.resolve("/catalog")!!)
            assertEquals("reader-agent", reader.headers["User-Agent"])
            assertEquals(BASE_AGENT, catalog.headers["User-Agent"])
            assertNotEquals(reader.headers["User-Agent"], catalog.headers["User-Agent"])
            assertFalse(catalog.headers["Cookie"].orEmpty().contains(CF_CLEARANCE_COOKIE_NAME))
        }
    }

    private class Fixture(root: File) : AutoCloseable {
        val source = MockWebServer().also { it.start() }
        private val solver = MockWebServer().also { it.start() }
        val now = AtomicLong(System.currentTimeMillis())
        private val jar = AtomicReference<DesktopCookieJar>()
        val manager = CloudflareChallengeManager(
            committer = AuthenticatedSessionCommitter { request, session ->
                DesktopAuthenticatedSessionCommitter(jar.get()).commit(request, session)
            },
            flareSolverrClient = FlareSolverrClient(
                solver.url("/").toString().removeSuffix("/"),
                OkHttpClient.Builder().proxy(Proxy.NO_PROXY).build(),
            ),
            currentTimeMillis = now::get,
            authenticatedCookieLookup = AuthenticatedCookieLookup { url ->
                jar.get().loadForRequest(url).map { cookie ->
                    AuthenticatedCookie(
                        cookie.name,
                        cookie.value,
                        cookie.domain,
                        cookie.hostOnly,
                        cookie.path,
                        cookie.expiresAt.takeIf { cookie.persistent },
                        cookie.secure,
                        cookie.httpOnly,
                    )
                }
            },
        )
        val helper = DesktopNetworkHelper(
            root.resolve("cache"),
            root.resolve("cookies.json"),
            globalMode = GlobalNetworkMode.DIRECT,
            challengeManager = manager,
        ).also { jar.set(it.cookieJar) }
        val url: HttpUrl = source.url("/")

        suspend fun bind(value: String, agent: String, path: String = "/") {
            val expires = (now.get() + TimeUnit.HOURS.toMillis(1)) / 1000.0
            solver.enqueue(
                MockResponse(
                    body = "{\"status\":\"ok\",\"solution\":{\"userAgent\":\"$agent\",\"cookies\":[" +
                        "{\"name\":\"cf_clearance\",\"value\":\"$value\"," +
                        "\"domain\":\"${url.host}\",\"path\":\"$path\"," +
                        "\"expires\":$expires,\"secure\":false,\"httpOnly\":true}]}}",
                ),
            )
            val request = SourceLoginRequest(
                url = url.resolve(if (path == "/") "/seed" else "$path/seed")!!,
                requiredCookieNames = setOf(CF_CLEARANCE_COOKIE_NAME),
                timeoutMillis = 5_000,
            )
            assertInstanceOf(
                ChallengeRecoveryState.Recovered::class.java,
                manager.recover(manager.publish(request), ChallengeRecoveryIntent.UseFlareSolverr),
            )
        }

        fun request(
            url: HttpUrl,
            headers: Headers = Headers.headersOf(
                "User-Agent",
                BASE_AGENT,
            ),
        ): mockwebserver3.RecordedRequest {
            source.enqueue(MockResponse(code = 200, body = "neutral fixture"))
            helper.client.newCall(Request.Builder().url(url).headers(headers).build()).execute().close()
            return checkNotNull(source.takeRequest(5, TimeUnit.SECONDS))
        }

        fun context(url: HttpUrl, headers: Headers = Headers.headersOf("User-Agent", BASE_AGENT)) = assertInstanceOf(
            SourceBrowserContextResult.Ready::class.java,
            helper.browserNetworkContext(71, helper.client, headers, url),
        ).context

        override fun close() {
            helper.close()
            source.close()
            solver.close()
        }
    }

    companion object {
        private const val BASE_AGENT = "source-agent"
    }
}
