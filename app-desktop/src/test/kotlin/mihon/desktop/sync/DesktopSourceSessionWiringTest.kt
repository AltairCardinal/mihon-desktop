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
import fixtures.sourcesession.DeclaredCookieFixtureSource
import io.mockk.every
import io.mockk.mockk
import jdk.security.jarsigner.JarSigner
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
import mihon.data.sync.session.PlatformSessionApplyOutcome
import mihon.data.sync.session.SourceSessionPlatformAdapter
import mihon.desktop.DesktopUiDependencies
import mihon.desktop.LocalDesktopUiDependencies
import mihon.desktop.di.initDesktopDIForTest
import mihon.desktop.extension.DesktopExtensionManager
import mihon.desktop.extension.IsolatedDesktopPreferenceStore
import mihon.desktop.platform.CredentialBackend
import mihon.desktop.platform.DesktopNetworkHelper
import mihon.desktop.ui.extension.SourcePreferencesScreen
import mihon.domain.extension.model.ExtensionArtifact
import mihon.domain.extension.model.ExtensionSourceDescriptor
import mihon.domain.extension.model.RepositoryIdentity
import mihon.domain.extension.service.ExtensionInstallState
import mihon.domain.sync.runtime.SourceSessionPreferences
import mihon.domain.sync.session.SourceSessionAdapterIdentity
import mihon.domain.sync.session.SourceSessionCookieContract
import mihon.domain.sync.session.SourceSessionCookieContracts
import mihon.domain.sync.session.SourceSessionScope
import mihon.domain.sync.transport.SyncRepository
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.HttpUrl.Companion.toHttpUrl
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
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.addSingleton
import uy.kohesive.injekt.api.get
import java.io.File
import java.security.KeyStore
import java.security.MessageDigest
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import java.util.zip.ZipFile

@Isolated
class DesktopSourceSessionWiringTest {
    @TempDir
    lateinit var tempDir: File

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
                tachiyomi.i18n.MR.strings.sync_source_sessions_status_ready.localized()
            } else {
                tachiyomi.i18n.MR.strings.sync_source_sessions_status_needs_adapter.localized()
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

    private fun signedFixture(): Pair<File, String> {
        val raw = File(tempDir, "fixture-unsigned.jar")
        JarOutputStream(raw.outputStream()).use { output ->
            val name = DeclaredCookieFixtureSource::class.java.name.replace('.', '/') + ".class"
            output.putNextEntry(JarEntry(name))
            DeclaredCookieFixtureSource::class.java.classLoader.getResourceAsStream(name)!!.use { it.copyTo(output) }
            output.closeEntry()
            output.putNextEntry(JarEntry("META-INF/services/eu.kanade.tachiyomi.source.Source"))
            output.write(DeclaredCookieFixtureSource::class.java.name.encodeToByteArray())
            output.closeEntry()
        }
        val store = KeyStore.getInstance("PKCS12").apply {
            DesktopSourceSessionWiringTest::class.java.getResourceAsStream(
                "/extensions/real/sb07-loopback-fixture.p12",
            )!!.use {
                load(it, "sb07-public-test-fixture".toCharArray())
            }
        }
        val entry = store.getEntry("fixture", KeyStore.PasswordProtection("sb07-public-test-fixture".toCharArray()))
            as KeyStore.PrivateKeyEntry
        val signed = File(tempDir, "fixture-signed.jar")
        ZipFile(raw).use { zip -> signed.outputStream().use { JarSigner.Builder(entry).build().sign(zip, it) } }
        val fingerprint = MessageDigest.getInstance("SHA-256").digest(entry.certificate.encoded).joinToString("") {
            "%02x".format(it)
        }
        return signed to fingerprint
    }

    private class StubHttpSource(override val id: Long, override val baseUrl: String) : HttpSource() {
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
