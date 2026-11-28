package mihon.desktop.sync

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import cafe.adriel.voyager.navigator.CurrentScreen
import cafe.adriel.voyager.navigator.Navigator
import dev.mihon.injekt.patchInjekt
import eu.kanade.tachiyomi.network.CookieKey
import eu.kanade.tachiyomi.network.DesktopCookieJar
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.online.HttpSource
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import mihon.data.sync.runtime.SyncConnection
import mihon.data.sync.runtime.SyncPanel
import mihon.data.sync.runtime.SyncPanelState
import mihon.data.sync.runtime.SyncRuntime
import mihon.data.sync.session.AuthSessionStore
import mihon.data.sync.session.AuthSourceSessionExchangePort
import mihon.data.sync.session.CopyMangaWebsiteSessionHttp
import mihon.data.sync.session.PlatformSessionApplyOutcome
import mihon.data.sync.session.SourceSessionPlatformAdapter
import mihon.desktop.DesktopUiDependencies
import mihon.desktop.LocalDesktopUiDependencies
import mihon.desktop.di.initDesktopDIForTest
import mihon.desktop.extension.DesktopExtensionManager
import mihon.desktop.extension.IsolatedDesktopPreferenceStore
import mihon.desktop.extension.Sb07LoopbackTransport
import mihon.desktop.platform.CredentialBackend
import mihon.desktop.platform.DesktopNetworkHelper
import mihon.desktop.ui.extension.SourcePreferencesScreen
import mihon.domain.extension.model.ExtensionArtifact
import mihon.domain.extension.model.ExtensionSourceDescriptor
import mihon.domain.extension.model.RepositoryIdentity
import mihon.domain.extension.service.ExtensionInstallState
import mihon.domain.sync.runtime.SourceSessionPreferences
import mihon.domain.sync.session.CopyMangaWebsiteSession
import mihon.domain.sync.session.SourceSessionAccountIdentity
import mihon.domain.sync.session.SourceSessionAdapterIdentity
import mihon.domain.sync.session.SourceSessionCookieContract
import mihon.domain.sync.session.SourceSessionCookieContracts
import mihon.domain.sync.session.SourceSessionLogoutContracts
import mihon.domain.sync.session.SourceSessionLogoutTicket
import mihon.domain.sync.session.SourceSessionScope
import mihon.domain.sync.session.SourceSessionSourceIdentity
import mihon.domain.sync.session.SourceSessionSourceTrust
import mihon.domain.sync.transport.SyncRepository
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okio.Buffer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.Isolated
import tachiyomi.i18n.session.SourceSessionMR
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.addSingleton
import uy.kohesive.injekt.api.get
import java.io.File

@Isolated
class DesktopSourceSessionWiringTest {
    @TempDir
    lateinit var tempDir: File

    @Test
    fun `Zero remembers only its complete persistent account cookie pair`() = runBlocking {
        val url = "https://www.zerobyw33.com/".toHttpUrl()
        val source = StubHttpSource(8_743_284_448_117_690_086L, url.toString())
        val identity = SourceSessionSourceIdentity(
            source.id,
            "eu.kanade.tachiyomi.extension.zh.zerobyw",
            "9add655a78e96c4ec7a53ef89dccb557cb5d767489fac5e785d671a5a75d4da2",
        )
        val jar = DesktopCookieJar(File(tempDir, "zero.json"))
        val adapter = DesktopSourceSessionPlatformAdapter(
            jar,
            { listOf(source) },
            { SourceSessionSourceTrust(identity, true, "zero", 106002L) },
            contracts = SourceSessionCookieContracts.production(),
        )
        val candidate = adapter.candidates("space", 1L).single()
        assertTrue(candidate.adapterSupported)
        val salt = "W6vj_2132_saltkey"
        val auth = "W6vj_2132_auth"
        val attrs = "Secure; HttpOnly; Path=/; SameSite=Lax"
        jar.receiveSetCookie(url, listOf("$salt=fixture-salt; $attrs; Max-Age=3600"))
        val anonymous = checkNotNull(adapter.capture(candidate)) { "A visitor already has a salt before login" }
        assertTrue(anonymous.cookies.isEmpty())
        assertEquals(listOf(salt), anonymous.rawPreimageCookies.map { it.name })
        jar.receiveSetCookie(url, listOf("$auth=fixture-session; $attrs"))
        assertNull(adapter.capture(candidate))
        jar.receiveSetCookie(
            url,
            listOf("$auth=fixture-login; $attrs; Max-Age=3600", "neighbor=retained; Path=/; Max-Age=3600"),
        )
        val before = checkNotNull(adapter.capture(candidate)).cookies
        assertEquals(setOf(auth, salt), before.map { it.name }.toSet())
        val changed = before.map { it.copy(value = "updated-" + it.name) }
        assertEquals(PlatformSessionApplyOutcome.NeedsAdapter, adapter.apply(candidate, changed.take(1), before, false))
        for (invalid in listOf(changed[0].copy(httpOnly = false), changed[0].copy(secure = false))) {
            assertEquals(
                PlatformSessionApplyOutcome.NeedsAdapter,
                adapter.apply(candidate, listOf(invalid, changed[1]), before, false),
            )
        }
        assertTrue(adapter.apply(candidate, changed, before, false) is PlatformSessionApplyOutcome.Applied)
        assertTrue(adapter.apply(candidate, emptyList(), changed, true) is PlatformSessionApplyOutcome.Applied)
        assertEquals(listOf("neighbor"), jar.loadForRequest(url).map { it.name })
    }

    @Test
    fun `CopyManga captures a website identity applies its native cookie and revokes only its authorized scope`() =
        runBlocking<Unit> {
            val identity = CopyMangaWebsiteSession.source
            val official = CopyMangaWebsiteSession.ORIGIN.toHttpUrl()
            val source = StubHttpSource(identity.sourceId, "https://www.copy3000.com", official.toString())
            val token = "fixture-copy-website"
            val foreign = "fixture-foreign"
            val tokenHeader = "token=$token; Domain=copy4000.com; Path=/; Max-Age=2592000"
            var authorizeLogout = false
            Sb07LoopbackTransport(setOf(official.host)) { request ->
                check(request.headers["Cookie"] == null)
                check(request.headers["X-Private-Plugin"] == null)
                when {
                    request.headers["Authorization"] != "Token $token" -> Sb07LoopbackTransport.Response(401)
                    request.method == "GET" && request.path == CopyMangaWebsiteSession.IDENTITY_PATH ->
                        Sb07LoopbackTransport.Response(
                            body = """{"code":200,"results":{"user_id":"42","username":"fixture-member"}}""",
                        )
                    request.method == "POST" && request.path == CopyMangaWebsiteSession.LOGOUT_PATH ->
                        Sb07LoopbackTransport.Response(
                            headers = Headers.Builder().add(
                                "Set-Cookie",
                                if (authorizeLogout) "token=0; Domain=.copy4000.com; Path=/; Max-Age=0"
                                else "token=0; Path=/; Max-Age=0",
                            ).add("Set-Cookie", "neighbor=0; Domain=copy4000.com; Path=/; Max-Age=0").build(),
                        )
                    else -> Sb07LoopbackTransport.Response(404)
                }
            }.use { transport ->
                val client = transport.client(
                    OkHttpClient.Builder().addInterceptor {
                        it.proceed(it.request().newBuilder().header("X-Private-Plugin", foreign).build())
                    }.build(),
                )
                fun peer(jar: DesktopCookieJar) = DesktopSourceSessionPlatformAdapter(
                    jar,
                    { listOf(source) },
                    { SourceSessionSourceTrust(identity, true, "copy-manga", 87L) },
                    contracts = SourceSessionCookieContracts.production(),
                    logoutContracts = SourceSessionLogoutContracts.production(),
                    copyMangaWebsite = CopyMangaWebsiteSessionHttp { client },
                )
                val firstJar = DesktopCookieJar(File(tempDir, "copy-manga-first.json"))
                val secondJar = DesktopCookieJar(File(tempDir, "copy-manga-second.json"))
                val sender = peer(firstJar)
                val receiver = peer(secondJar)
                val senderCandidate = sender.candidates("space", 1L).single()
                val receiverCandidate = receiver.candidates("space", 1L).single()
                assertTrue(senderCandidate.adapterSupported)
                assertTrue(receiverCandidate.adapterSupported)
                firstJar.receiveSetCookie(official, listOf(tokenHeader, "sessionid=source-private; Path=/; HttpOnly"))
                secondJar.receiveSetCookie(official, listOf("neighbor=preserved; Domain=copy4000.com; Path=/"))
                val outgoing = checkNotNull(sender.capture(senderCandidate))
                assertTrue(outgoing.canPublish)
                assertTrue(outgoing.account is SourceSessionAccountIdentity.Known)
                assertEquals(listOf(CopyMangaWebsiteSession.key), outgoing.cookies.map { it.key })
                val anonymous = checkNotNull(receiver.capture(receiverCandidate))
                assertEquals(SourceSessionAccountIdentity.Unknown, anonymous.account)
                assertTrue(anonymous.cookies.isEmpty())
                val candidate = outgoing.cookies.single()
                assertFalse(candidate.secure)
                assertFalse(candidate.hostOnly)
                assertEquals(
                    PlatformSessionApplyOutcome.Failed("website identity unavailable"),
                    receiver.apply(receiverCandidate, listOf(candidate.copy(value = foreign)), emptyList(), false),
                )
                assertTrue(receiver.apply(receiverCandidate, outgoing.cookies, emptyList(), false) is
                    PlatformSessionApplyOutcome.Applied)
                val applied = checkNotNull(receiver.capture(receiverCandidate))
                assertEquals(outgoing.account, applied.account)
                assertEquals(outgoing.cookies, applied.cookies)
                assertEquals(setOf("token", "neighbor"), secondJar.loadForRequest(official).map { it.name }.toSet())

                val ticket = SourceSessionLogoutTicket(
                    "logout", "space", 1L, applied.canonicalScopeKey, identity, receiverCandidate.catalogRevision,
                    "record", "epoch", "digest", applied.localOperationGeneration, 0L, Long.MAX_VALUE,
                )
                assertEquals(
                    DesktopSourceLogoutResult.Failed,
                    receiver.executeLogout(receiverCandidate, ticket) { true },
                )
                assertEquals(applied.cookies, checkNotNull(receiver.capture(receiverCandidate)).cookies)
                authorizeLogout = true
                assertTrue(receiver.executeLogout(receiverCandidate, ticket) { true } is DesktopSourceLogoutResult.Verified)
                assertEquals(listOf("neighbor"), secondJar.loadForRequest(official).map { it.name })
                assertTrue(checkNotNull(receiver.capture(receiverCandidate)).cookies.isEmpty())
                assertTrue(sender.apply(senderCandidate, emptyList(), outgoing.cookies, true) is
                    PlatformSessionApplyOutcome.Applied)
                assertEquals(listOf("sessionid"), firstJar.loadForRequest(official).map { it.name })
                assertTrue(transport.deniedHosts.isEmpty())
            }
        }

    @Test
    fun `NHentai net production scope shares one secure persistent browser cookie across four aliases`() = runBlocking {
        val origin = "https://nhentai.net:443"
        val owner = "eu.kanade.tachiyomi.extension.all.nhentai"
        val signer = "a5e2027162d4b7294d54fd069af923eee4078cc097765d3a0d84a747d3a8356e"
        val sources = listOf(
            7_309_872_737_163_460_316L,
            3_122_156_392_225_024_195L,
            4_726_175_775_739_752_699L,
            2_203_215_402_871_965_477L,
        ).map { StubHttpSource(it, origin) }
        val url = origin.toHttpUrl()
        val stateFile = File(tempDir, "nhentai-cookie.json")
        val jar = DesktopCookieJar(stateFile)
        var version = 104062L
        val adapter = DesktopSourceSessionPlatformAdapter(
            jar,
            { sources },
            { source ->
                SourceSessionSourceTrust(SourceSessionSourceIdentity(source.id, owner, signer), true, "v1", version)
            },
            contracts = SourceSessionCookieContracts.production(),
        )
        val priorVersion = adapter.candidates("space", 1L).first()
        assertTrue(priorVersion.adapterSupported)
        version = 106001L
        val candidates = adapter.candidates("space", 1L)
        assertEquals(sources.map { it.id }.toSet(), candidates.map { it.scope.source.sourceId }.toSet())
        assertTrue(candidates.all { it.adapterSupported && it.scope.sharingSources.size == 4 })
        assertEquals(setOf(adapter.canonicalScopeKey(priorVersion)), candidates.map(adapter::canonicalScopeKey).toSet())
        assertFalse(adapter.isCandidateCurrent(priorVersion))

        jar.receiveSetCookie(url, listOf("access_token=temporary; Secure; Path=/"))
        assertNull(adapter.capture(candidates.first()))
        jar.receiveSetCookie(url, listOf("access_token=insecure; Path=/; Max-Age=3600"))
        assertNull(adapter.capture(candidates.first()))
        jar.receiveSetCookie(
            url,
            listOf(
                "access_token=fixture-local; Secure; Path=/; SameSite=Lax; Max-Age=3600",
                "access_token=fixture-neighbor; Secure; Path=/other; Max-Age=3600",
                "refresh_token=fixture-stays; Secure; Path=/; Max-Age=3600",
                "cf_clearance=fixture-challenge; Secure; Path=/; Max-Age=3600",
                "api_key=fixture-unmanaged; Secure; Path=/; Max-Age=3600",
            ),
        )
        val exact = checkNotNull(adapter.capture(candidates.first())).cookies.single()
        assertEquals(CookieKey("access_token", "nhentai.net", "/"), exact.key)
        assertTrue(exact.hostOnly && exact.secure)
        assertEquals(
            PlatformSessionApplyOutcome.LocalNewerOrConflict,
            adapter.apply(candidates.last(), listOf(exact.copy(hostOnly = false)), listOf(exact), false),
        )
        assertTrue(
            adapter.apply(candidates.last(), listOf(exact.copy(value = "fixture-remote")), listOf(exact), false)
                is PlatformSessionApplyOutcome.Applied,
        )
        val testPath = url.newBuilder().encodedPath("/other").build()
        val reopened = DesktopCookieJar(stateFile)
        assertTrue(reopened.loadForRequest(testPath).any { it.value == "fixture-remote" })
        val remote = checkNotNull(adapter.capture(candidates.last())).cookies.single()
        assertTrue(
            adapter.apply(candidates.first(), emptyList(), listOf(remote), true) is PlatformSessionApplyOutcome.Applied,
        )
        assertEquals(
            setOf("fixture-neighbor", "fixture-stays", "fixture-challenge", "fixture-unmanaged"),
            jar.loadForRequest(testPath).map { it.value }.toSet(),
        )

        jar.receiveSetCookie(url, listOf("access_token=domain; Domain=nhentai.net; Secure; Path=/; Max-Age=3600"))
        val domainCookie = checkNotNull(adapter.capture(candidates.first())).cookies.single()
        assertFalse(domainCookie.hostOnly)
        val sibling = "https://sibling.nhentai.net/".toHttpUrl()
        assertTrue(jar.loadForRequest(sibling).any { it.value == "domain" })
        assertTrue(
            adapter.apply(
                candidates.last(),
                listOf(domainCookie.copy(value = "domain-remote")),
                listOf(domainCookie),
                false,
            )
                is PlatformSessionApplyOutcome.Applied,
        )
        val domainRemote = checkNotNull(adapter.capture(candidates.last())).cookies.single()
        assertEquals("domain-remote", domainRemote.value)
        assertFalse(domainRemote.hostOnly)
        assertTrue(
            adapter.apply(candidates.first(), emptyList(), listOf(domainRemote), true)
                is PlatformSessionApplyOutcome.Applied,
        )
        assertTrue(jar.loadForRequest(sibling).none { it.name == "access_token" })
        version = 106002L
        assertTrue(adapter.candidates("space", 1L).none { it.adapterSupported })
    }

    @Test
    fun `missing installed package or signer never grants trust`() {
        val source = StubHttpSource(7771L, "https://fixture.example")
        assertFalse(DesktopSourceSessionPlatformAdapter.defaultTrustResolver({ null })(source).trusted)
        assertFalse(
            DesktopSourceSessionPlatformAdapter.defaultTrustResolver({
                "fixtures.sourcesession"
            })(source).trusted,
        )
        assertFalse(
            DesktopSourceSessionPlatformAdapter.defaultTrustResolver({
                "fixtures.sourcesession"
            }, { "0".repeat(64) })(source).trusted,
        )
    }

    @Test
    fun `untrusted and undeclared candidates cannot read or write local cookies`() = runBlocking {
        val source = StubHttpSource(7771L, "https://fixture.example")
        val jar = DesktopCookieJar(File(tempDir, "untrusted.json"))
        val url = source.baseUrl.toHttpUrl()
        jar.receiveSetCookie(url, listOf("sid=local; Path=/; SameSite=Lax; Max-Age=3600"))
        for (resolver in listOf(
            DesktopSourceSessionPlatformAdapter.defaultTrustResolver({ null }),
            DesktopSourceSessionPlatformAdapter.defaultTrustResolver({ "fixtures.sourcesession" }, { SIGNER }),
        )) {
            val adapter = DesktopSourceSessionPlatformAdapter(jar, { listOf(source) }, resolver)
            val candidate = adapter.candidates("space", 1L).single()
            assertFalse(candidate.adapterSupported)
            assertNull(adapter.capture(candidate))
            assertEquals(
                PlatformSessionApplyOutcome.NeedsAdapter,
                adapter.apply(candidate, emptyList(), emptyList(), true),
            )
            assertEquals("local", jar.loadForRequest(url).single().value)
        }
    }

    @Test
    fun `SID exchange preserves unrelated cookies and same name on another path`() = runBlocking {
        val source = StubHttpSource(7771L, "https://fixture.example")
        val jar = DesktopCookieJar(File(tempDir, "patch.json"))
        val url = source.baseUrl.toHttpUrl()
        jar.receiveSetCookie(
            url,
            listOf(
                "sid=local; Path=/; SameSite=Lax; Max-Age=3600",
                "theme=dark; Path=/; SameSite=Lax; Max-Age=3600",
                "sid=other-path; Path=/other; SameSite=Lax; Max-Age=3600",
            ),
        )
        val adapter = adapter(jar, source)
        val candidate = adapter.candidates("space", 1L).single()
        val captured = adapter.capture(candidate)!!
        assertEquals(listOf("sid" to "/"), captured.cookies.map { it.name to it.path })
        assertEquals(captured.cookies, captured.rawPreimageCookies)

        // A concurrent change outside the declared group is retained from the latest authority.
        jar.receiveSetCookie(url, listOf("theme=light; Path=/; SameSite=Lax; Max-Age=3600"))
        assertTrue(
            adapter.apply(
                candidate,
                captured.cookies.map {
                    it.copy(value = "remote")
                },
                captured.rawPreimageCookies,
                false,
            )
                is PlatformSessionApplyOutcome.Applied,
        )
        assertEquals(
            setOf("remote", "other-path", "light"),
            jar.loadForRequest(url.resolve("/other")!!).map {
                it.value
            }.toSet(),
        )

        val updated = adapter.capture(candidate)!!
        assertTrue(
            adapter.apply(
                candidate,
                emptyList(),
                updated.rawPreimageCookies,
                true,
            ) is PlatformSessionApplyOutcome.Applied,
        )
        assertEquals(setOf("other-path", "light"), jar.loadForRequest(url.resolve("/other")!!).map { it.value }.toSet())
    }

    @Test
    fun `declared key changes conflict and foreign path imports are rejected`() = runBlocking {
        val source = StubHttpSource(7771L, "https://fixture.example")
        val jar = DesktopCookieJar(File(tempDir, "concurrent.json"))
        val url = source.baseUrl.toHttpUrl()
        jar.receiveSetCookie(url, listOf("sid=local; Path=/; SameSite=Lax; Max-Age=3600"))
        val adapter = adapter(jar, source)
        val candidate = adapter.candidates("space", 1).single()
        val before = adapter.capture(candidate)!!
        assertEquals(
            PlatformSessionApplyOutcome.NeedsAdapter,
            adapter.apply(candidate, before.cookies.map { it.copy(path = "/other") }, before.rawPreimageCookies, false),
        )
        jar.receiveSetCookie(url, listOf("sid=newer-local; Path=/; SameSite=Lax; Max-Age=3600"))
        assertEquals(
            PlatformSessionApplyOutcome.LocalNewerOrConflict,
            adapter.apply(
                candidate,
                before.cookies.map {
                    it.copy(value = "remote")
                },
                before.rawPreimageCookies,
                false,
            ),
        )
        assertEquals("newer-local", jar.loadForRequest(url).single().value)
    }

    @Test
    fun `signer replacement and legacy adapter candidates cannot reuse scope or read cookies`() = runBlocking {
        val source = StubHttpSource(7771L, "https://fixture.example")
        val jar = DesktopCookieJar(File(tempDir, "identity.json"))
        jar.receiveSetCookie(source.baseUrl.toHttpUrl(), listOf("sid=local; Path=/; SameSite=Lax; Max-Age=3600"))
        var signer = SIGNER
        val contracts = SourceSessionCookieContracts(listOf(contract(source)))
        val adapter = DesktopSourceSessionPlatformAdapter(
            jar,
            { listOf(source) },
            DesktopSourceSessionPlatformAdapter.defaultTrustResolver({
                "fixtures.sourcesession"
            }, { signer }),
            contracts = contracts,
        )
        val old = adapter.candidates("space", 1).single()
        val oldKey = adapter.canonicalScopeKey(old)
        signer = "b".repeat(64)
        val replacement = adapter.candidates("space", 1).single()
        assertNotEquals(oldKey, adapter.canonicalScopeKey(replacement))
        assertFalse(replacement.adapterSupported)
        assertNull(adapter.capture(replacement))
        assertNull(adapter.capture(old))
        assertEquals(PlatformSessionApplyOutcome.NeedsAdapter, adapter.apply(old, emptyList(), emptyList(), true))
        val legacy = replacement.copy(
            scope = SourceSessionScope(
                replacement.scope.source,
                SourceSessionAdapterIdentity("cookie.host.v1", 1),
                replacement.scope.origins,
                replacement.scope.sharingSources,
                true,
                localEpoch = replacement.scope.localEpoch,
            ),
        )
        assertNull(adapter.capture(legacy))
        assertEquals(PlatformSessionApplyOutcome.NeedsAdapter, adapter.apply(legacy, emptyList(), emptyList(), true))
    }

    @Test
    fun `declared aliases have one scope and require every installed identity`() {
        val source = StubHttpSource(7771L, "https://fixture.example")
        val alias = StubHttpSource(7772L, source.baseUrl)
        val jar = DesktopCookieJar(File(tempDir, "aliases.json"))
        var sources = listOf(source, alias)
        val declaration = contract(source, members = setOf(source.id, alias.id))
        val adapter = DesktopSourceSessionPlatformAdapter(
            jar,
            { sources },
            DesktopSourceSessionPlatformAdapter.defaultTrustResolver({ "fixtures.sourcesession" }, { SIGNER }),
            contracts = SourceSessionCookieContracts(listOf(declaration)),
        )
        val candidates = adapter.candidates("space", 1)
        assertEquals(1, candidates.map(adapter::canonicalScopeKey).toSet().size)
        assertEquals(setOf(7771L, 7772L), candidates.first().scope.sharingSources.map { it.sourceId }.toSet())
        sources = listOf(source)
        assertFalse(adapter.candidates("space", 1).single().adapterSupported)
    }

    @Test
    fun `production DI exchanges declared SID with an authenticated Jar`() = runBlocking<Unit> {
        val (signedJar, signer) = signedFixture()
        val preferences = IsolatedDesktopPreferenceStore.create()
        val server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.target) {
                    "/fixture.jar" -> MockResponse.Builder().body(Buffer().write(signedJar.readBytes())).build()
                    "/login" -> MockResponse.Builder()
                        .addHeader("Set-Cookie", "sid=desktop-wired; Path=/; HttpOnly; SameSite=Lax; Max-Age=3600")
                        .addHeader("Set-Cookie", "theme=dark; Path=/; SameSite=Lax; Max-Age=3600")
                        .body("ok").build()
                    "/protected" -> if (request.headers["Cookie"].orEmpty().contains("sid=desktop-wired")) {
                        MockResponse(code = 200, body = "authed")
                    } else {
                        MockResponse(code = 401, body = "denied")
                    }
                    else -> MockResponse(code = 404)
                }
            }
            start()
        }
        try {
            val fixtureSource = StubHttpSource(7771L, "http://127.0.0.1:80")
            val contracts = SourceSessionCookieContracts(listOf(contract(fixtureSource, signer)))
            val backend = object : CredentialBackend {
                override fun save(account: String, secret: CharArray) = Unit
                override fun load(account: String): CharArray? = null
                override fun delete(account: String) = Unit
            }
            val ctx = initDesktopDIForTest(
                appDir = File(tempDir, "profile"),
                preferenceStore = preferences.store,
                credentialBackendFactory = { backend },
                builtInSources = emptyList(),
                sourceSessionCookieContracts = contracts,
            )
            ctx.use {
                assertSame(contracts, Injekt.get<SourceSessionCookieContracts>())
                val manager = Injekt.get<DesktopExtensionManager>()
                val runtime = Injekt.get<SyncRuntime>()
                assertHostSettings(fixtureSource, runtime, supported = false)
                val result = manager.installExtension(
                    ExtensionArtifact(
                        name = "Declared Cookie fixture", packageName = "fixtures.sourcesession", versionName = "1.6.0",
                        versionCode = 1, language = "en", isNsfw = false,
                        sources = listOf(
                            ExtensionSourceDescriptor(7771L, "en", "Declared Cookie fixture", fixtureSource.baseUrl),
                        ),
                        repository = RepositoryIdentity(server.url("/").toString(), "Local fixture", signer),
                        downloadUrl = server.url("/fixture.jar").toString(), iconUrl = "", declaredSha256 = null,
                    ),
                )
                assertTrue(result is ExtensionInstallState.Installed, result.toString())
                assertEquals(signer, manager.sourceSessionTrust(manager.getSource(7771L)!!).identity.signerSha256)
                assertNotNull(Injekt.get<AuthSessionStore>())
                assertNotNull(Injekt.get<SyncRuntime>())
                val port = Injekt.get<AuthSourceSessionExchangePort>()
                val receiver = Injekt.get<SourceSessionPlatformAdapter>()
                val network = Injekt.get<DesktopNetworkHelper>()
                kotlinx.coroutines.withTimeout(5_000) {
                    while (port.candidates("space", 1).none { it.scope.source.sourceId == 7771L }) delay(10)
                }
                val candidate = port.candidates("space", 1).single { it.scope.source.sourceId == 7771L }
                assertEquals(signer, candidate.scope.source.signerSha256)
                assertTrue(candidate.adapterSupported)
                val installedSource = manager.getSource(7771L) as HttpSource
                assertHostSettings(installedSource, runtime, supported = true)
                val base = "http://127.0.0.1:${server.port}"
                fun request(
                    path: String,
                ) = installedSource.client.newCall(Request.Builder().url(base + path).build()).execute().use { it.code }
                assertEquals(401, request("/protected"))
                assertEquals(200, request("/login"))
                val captured = receiver.capture(candidate)!!
                assertEquals(listOf("sid"), captured.cookies.map { it.name })
                val sender = DesktopSourceSessionPlatformAdapter(
                    DesktopCookieJar(File(tempDir, "peer.json")),
                    { listOf(fixtureSource) },
                    DesktopSourceSessionPlatformAdapter.defaultTrustResolver({ "fixtures.sourcesession" }, { signer }),
                    contracts = contracts,
                )
                assertTrue(
                    sender.apply(sender.candidates("space", 1).single(), captured.cookies, emptyList(), false)
                        is PlatformSessionApplyOutcome.Applied,
                )
                assertTrue(
                    receiver.apply(candidate, emptyList(), captured.rawPreimageCookies, true)
                        is PlatformSessionApplyOutcome.Applied,
                )
                assertEquals(401, request("/protected"))
                assertTrue(
                    receiver.apply(candidate, captured.cookies, receiver.capture(candidate)!!.rawPreimageCookies, false)
                        is PlatformSessionApplyOutcome.Applied,
                )
                assertEquals(200, request("/protected"))
                assertTrue(
                    receiver.apply(candidate, emptyList(), receiver.capture(candidate)!!.rawPreimageCookies, true)
                        is PlatformSessionApplyOutcome.Applied,
                )
                assertEquals(401, request("/protected"))
                assertEquals("dark", network.cookieJar.loadForRequest("$base/".toHttpUrl()).single().value)

                val beforeReload = manager.sourceSessionTrust(manager.getSource(7771L)!!)
                manager.loadAll()
                val afterReload = manager.sourceSessionTrust(manager.getSource(7771L)!!)
                assertTrue(afterReload.trusted)
                assertNotEquals(beforeReload.registrationId, afterReload.registrationId)
                assertNull(receiver.capture(candidate))

                // Uninstall/reload invalidates the actual runtime identity, including an outstanding candidate.
                manager.removeExtension(manager.getInstalledExtensions().single())
                assertNull(receiver.capture(candidate))
                assertEquals(
                    PlatformSessionApplyOutcome.NeedsAdapter,
                    receiver.apply(candidate, emptyList(), emptyList(), true),
                )
            }
        } finally {
            server.close()
            preferences.close()
        }
    }

    @OptIn(ExperimentalComposeUiApi::class)
    private suspend fun assertHostSettings(source: HttpSource, runtime: SyncRuntime, supported: Boolean) {
        val connection = SyncConnection(
            spaceId = "space",
            generation = 1,
            repository = SyncRepository("fixture", "sessions", "main"),
            enabled = true,
            protectionMode = "password",
        )
        val mockPanel = mockk<SyncPanel>(relaxed = true) {
            every { state } returns MutableStateFlow(SyncPanelState(connection = connection))
        }
        val uiRuntime = mockk<SyncRuntime>(relaxed = true) {
            every { preferences } returns runtime.preferences
            every { authSourceSessionPort } returns runtime.authSourceSessionPort
            every { panel } returns mockPanel
        }
        val dependencies = mockk<DesktopUiDependencies>(relaxed = true)
        every { dependencies.sourceManager.get(source.id) } returns source
        val previous = Injekt
        val manager = Injekt.get<DesktopExtensionManager>()
        val network = Injekt.get<DesktopNetworkHelper>()
        val sourceManager = Injekt.get<tachiyomi.domain.source.service.SourceManager>()
        patchInjekt()
        Injekt.addSingleton<SyncRuntime>(uiRuntime)
        Injekt.addSingleton(manager)
        Injekt.addSingleton(network)
        Injekt.addSingleton<tachiyomi.domain.source.service.SourceManager>(sourceManager)
        val scene = ImageComposeScene(720, 640, coroutineContext = currentCoroutineContext())
        fun nodes(): List<SemanticsNode> = scene.semanticsOwners.flatMap { owner ->
            fun flatten(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::flatten)
            flatten(owner.rootSemanticsNode)
        }
        try {
            scene.setContent {
                CompositionLocalProvider(LocalDesktopUiDependencies provides dependencies) {
                    Navigator(SourcePreferencesScreen(source.id, source.name)) { CurrentScreen() }
                }
            }
            repeat(100) {
                scene.render()
                if (nodes().any {
                        it.config.contains(SemanticsProperties.TestTag) &&
                            it.config[SemanticsProperties.TestTag] == "source-session-status-${source.id}"
                    }
                ) {
                    return@repeat
                }
                delay(10)
            }
            val status = nodes().single {
                it.config.contains(SemanticsProperties.TestTag) &&
                    it.config[SemanticsProperties.TestTag] == "source-session-status-${source.id}"
            }
            val expected = if (supported) {
                SourceSessionMR.strings.sync_source_sessions_status_ready.localized()
            } else {
                SourceSessionMR.strings.sync_source_sessions_status_needs_adapter.localized()
            }
            assertEquals(expected, status.config[SemanticsProperties.Text].single().text)
            if (supported) {
                val toggle = nodes().single {
                    it.config.contains(SemanticsProperties.TestTag) &&
                        it.config[SemanticsProperties.TestTag] == "source-session-sync-toggle-${source.id}"
                }
                assertTrue(toggle.config[SemanticsActions.OnClick].action!!.invoke())
                val identity = runtime.authSourceSessionPort!!.candidates("space", 1).single {
                    it.scope.source.sourceId ==
                        source.id
                }.scope.source
                val key = SourceSessionPreferences.SourceKey(
                    "space",
                    1,
                    identity.sourceId,
                    identity.ownerPackage,
                    identity.signerSha256,
                )
                assertFalse(runtime.preferences.sourceSessions.source(key).requested)
                runtime.preferences.sourceSessions.setSource(key, true)
            }
        } finally {
            scene.close()
            Injekt = previous
        }
    }

    private fun adapter(jar: DesktopCookieJar, source: StubHttpSource) = DesktopSourceSessionPlatformAdapter(
        jar,
        { listOf(source) },
        DesktopSourceSessionPlatformAdapter.defaultTrustResolver({ "fixtures.sourcesession" }, { SIGNER }),
        contracts = SourceSessionCookieContracts(listOf(contract(source))),
    )

    private fun contract(source: HttpSource, signer: String = SIGNER, members: Set<Long> = setOf(source.id)) =
        SourceSessionCookieContract(
            "loopback-sid",
            1,
            "fixtures.sourcesession",
            signer,
            members,
            SourceSessionScope.canonicalOrigin(source.baseUrl)!!,
            setOf(CookieKey("sid", source.baseUrl.toHttpUrl().host, "/")),
        )

    private fun signedFixture(): Pair<File, String> = fixtures.sourcesession.signedCookieFixture(tempDir)

    private class StubHttpSource(
        override val id: Long,
        override val baseUrl: String,
        private val website: String = baseUrl,
    ) : HttpSource() {
        override fun getMangaUrl(manga: SManga): String = website.trimEnd('/') + manga.url

        override val name = "Declared Cookie stub"
        override val lang = "en"
        override val supportsLatest = false
        override fun popularMangaRequest(page: Int): Request = error("unused")
        override fun popularMangaParse(response: Response): MangasPage = error("unused")
        override fun latestUpdatesRequest(page: Int): Request = error("unused")
        override fun latestUpdatesParse(response: Response): MangasPage = error("unused")
        override fun searchMangaRequest(page: Int, query: String, filters: FilterList): Request = error("unused")
        override fun searchMangaParse(response: Response): MangasPage = error("unused")
        override fun mangaDetailsParse(response: Response): SManga = error("unused")
        override fun chapterListParse(response: Response): List<SChapter> = error("unused")
        override fun chapterPageParse(response: Response): SChapter = error("unused")
        override fun pageListParse(response: Response): List<Page> = error("unused")
        override fun imageUrlParse(response: Response): String = error("unused")
    }

    private companion object {
        val SIGNER = "a".repeat(64)
    }
}
