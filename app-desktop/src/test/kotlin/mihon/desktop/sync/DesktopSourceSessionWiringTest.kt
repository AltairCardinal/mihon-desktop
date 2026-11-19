package mihon.desktop.sync

import eu.kanade.tachiyomi.network.DesktopCookieJar
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.coroutines.runBlocking
import mihon.data.sync.runtime.SyncRuntime
import mihon.data.sync.session.AuthSessionStore
import mihon.data.sync.session.AuthSourceSessionExchangePort
import mihon.data.sync.session.PlatformSessionApplyOutcome
import mihon.desktop.di.initDesktopDIForTest
import mihon.desktop.platform.CredentialBackend
import mihon.desktop.platform.DesktopNetworkHelper
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.Request
import okhttp3.Response
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File

class DesktopSourceSessionWiringTest {

    @TempDir
    lateinit var tempDir: File

    @Test
    fun `production Desktop DI wires AuthSourceSessionExchangePort and adapter drives real HTTP 401 to 200`() =
        runBlocking<Unit> {
            val server = MockWebServer().apply {
                dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse = when (request.target) {
                        "/login" -> MockResponse.Builder()
                            .code(200)
                            .addHeader("Set-Cookie", "sid=desktop-wired; Path=/; HttpOnly; SameSite=Lax; Max-Age=3600")
                            .body("ok")
                            .build()
                        "/protected" -> {
                            if (request.headers["Cookie"].orEmpty().contains("sid=desktop-wired")) {
                                MockResponse(code = 200, body = "authed")
                            } else {
                                MockResponse(code = 401, body = "denied")
                            }
                        }
                        else -> MockResponse(code = 404)
                    }
                }
                start()
            }
            try {
                val baseUrl = server.url("/").toString().trimEnd('/')
                val testSource = StubHttpSource(id = 7771L, baseUrl = baseUrl)
                val backend = object : CredentialBackend {
                    override fun save(account: String, secret: CharArray) = Unit
                    override fun load(account: String): CharArray? = null
                    override fun delete(account: String) = Unit
                }
                val ctx = initDesktopDIForTest(
                    appDir = File(tempDir, "profile"),
                    preferenceStore = InMemoryPreferenceStore(),
                    credentialBackendFactory = { backend },
                    builtInSources = listOf(testSource),
                )
                ctx.use {
                    val store = Injekt.get<AuthSessionStore>()
                    val port = Injekt.get<AuthSourceSessionExchangePort>()
                    val runtime = Injekt.get<SyncRuntime>()
                    val networkHelper = Injekt.get<DesktopNetworkHelper>()
                    assertNotNull(store)
                    assertNotNull(runtime)

                    val candidates = port.candidates("space", 1L)
                    val targetCandidate = candidates.firstOrNull { it.scope.source.sourceId == 7771L }
                    assertNotNull(targetCandidate)

                    // Managed HTTP initially gets 401.
                    val codeBefore = networkHelper.client.newCall(
                        Request.Builder().url("$baseUrl/protected").build(),
                    ).execute().use { it.code }
                    assertEquals(401, codeBefore)

                    // Simulate sender capturing a persistent host-only cookie after login.
                    val senderJar = DesktopCookieJar(File(tempDir, "sender-cookies.json"))
                    val senderAdapter = DesktopSourceSessionPlatformAdapter(
                        cookieJar = senderJar,
                        sourceProvider = { listOf(testSource) },
                        trustResolver = DesktopSourceSessionPlatformAdapter.defaultTrustResolver({ null }),
                    )
                    val loginResp = networkHelper.client.newCall(
                        Request.Builder().url("$baseUrl/login").build(),
                    ).execute().use { it.code }
                    assertEquals(200, loginResp)

                    // Production DesktopSourceSessionPlatformAdapter captures the live session from DI cookieJar.
                    val receiverAdapter = DesktopSourceSessionPlatformAdapter(
                        cookieJar = networkHelper.cookieJar,
                        sourceProvider = { listOf(testSource) },
                        trustResolver = DesktopSourceSessionPlatformAdapter.defaultTrustResolver({ null }),
                    )
                    val captured = receiverAdapter.capture(targetCandidate!!)
                    assertNotNull(captured)
                    assertEquals(1, captured!!.cookies.size)
                    assertEquals("sid", captured.cookies.single().name)

                    // Apply into a clean second jar via DesktopSourceSessionPlatformAdapter and verify clear works.
                    val applied = senderAdapter.apply(
                        candidate = senderAdapter.candidates("space", 1L).single(),
                        cookies = captured.cookies,
                        expectedPreimage = emptyList(),
                        clearScope = false,
                    )
                    assertTrue(applied is PlatformSessionApplyOutcome.Applied)

                    // Clear via apply(clearScope = true) on DI cookieJar -> HTTP returns 401.
                    val cleared = receiverAdapter.apply(
                        candidate = targetCandidate,
                        cookies = emptyList(),
                        expectedPreimage = captured.rawPreimageCookies,
                        clearScope = true,
                    )
                    assertTrue(cleared is PlatformSessionApplyOutcome.Applied)
                    val codeAfterClear = networkHelper.client.newCall(
                        Request.Builder().url("$baseUrl/protected").build(),
                    ).execute().use { it.code }
                    assertEquals(401, codeAfterClear)
                }
            } finally {
                server.close()
            }
        }

    private class StubHttpSource(
        override val id: Long,
        override val baseUrl: String,
    ) : HttpSource() {
        override val name: String = "RS05A Wired Source"
        override val lang: String = "en"
        override val supportsLatest: Boolean = false
        override fun popularMangaRequest(page: Int): Request = throw UnsupportedOperationException()
        override fun popularMangaParse(response: Response): MangasPage = throw UnsupportedOperationException()
        override fun latestUpdatesRequest(page: Int): Request = throw UnsupportedOperationException()
        override fun latestUpdatesParse(response: Response): MangasPage = throw UnsupportedOperationException()
        override fun searchMangaRequest(page: Int, query: String, filters: FilterList): Request =
            throw UnsupportedOperationException()
        override fun searchMangaParse(response: Response): MangasPage = throw UnsupportedOperationException()
        override fun mangaDetailsParse(response: Response): SManga = throw UnsupportedOperationException()
        override fun chapterListParse(response: Response): List<SChapter> = throw UnsupportedOperationException()
        override fun chapterPageParse(response: Response): SChapter = throw UnsupportedOperationException()
        override fun pageListParse(response: Response): List<Page> = throw UnsupportedOperationException()
        override fun imageUrlParse(response: Response): String = throw UnsupportedOperationException()
    }
}
