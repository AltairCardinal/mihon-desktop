package mihon.desktop.extension

import eu.kanade.tachiyomi.network.CookieScope
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import mihon.data.sync.session.CreativeComicAccessSnapshot
import mihon.data.sync.session.CreativeComicVerifiedAccess
import mihon.data.sync.session.PlatformSessionApplyOutcome
import mihon.desktop.di.inMemoryDesktopPreferenceStore
import mihon.desktop.di.initDesktopDIForTest
import mihon.desktop.platform.CredentialBackend
import mihon.desktop.platform.DesktopNetworkHelper
import mihon.desktop.sync.DesktopSourceSessionPlatformAdapter
import mihon.domain.sync.runtime.SourceSessionPreferences
import mihon.domain.sync.security.SyncSecureStore
import okhttp3.Request
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.Isolated
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File

@Isolated
@Tag("real-source-account")
@EnabledOnOs(OS.WINDOWS)
class CreativeComicAccessAuthorityTest {
    @Test
    fun `cancelling a remote replacement drain preserves admission for the unchanged original source`(@TempDir root: File) =
        runBlocking<Unit> {
            withFixture(root) { source, manager, runtime, store, _, adapter ->
                val authority = checkNotNull(runtime.accessAuthority(source))
                val before = checkNotNull(authority.snapshot())
                val candidate = adapter.candidates("fixture-space", 1).single { it.scope.source.sourceId == source.id }
                val permit = zaimanhuaReceivePermit(adapter, candidate, before.generation)
                val gate = Injekt.get<CreativeComicRequestGate>()
                Sb07LoopbackTransport(setOf("api.creative-comic.tw")) {
                    Sb07LoopbackTransport.Response(body = "held-original-response")
                }.use { transport ->
                    val client = transport.client(source.client)
                    val request = Request.Builder().url("https://api.creative-comic.tw/book/137/info").build()
                    // Keep a real original-client response body open while replacement drains its gate.
                    val held = withContext(Dispatchers.IO) { client.newCall(request).execute() }
                    val replacing = launch {
                        authority.replace(
                            before,
                            CreativeComicVerifiedAccess("synthetic-access", "synthetic-account", Long.MAX_VALUE),
                            permit,
                        ) { true }
                    }
                    try {
                        withTimeout(2_000) {
                            while (true) {
                                val probe = runCatching { gate.enter { true } }.getOrNull() ?: break
                                probe.close()
                                delay(5)
                            }
                        }
                        withTimeout(2_000) { replacing.cancelAndJoin() }
                        assertTrue(replacing.isCancelled)
                        assertSame(source, manager.getSource(source.id))
                        assertNull(store.read(CreativeComicBrowserStorage.RECORD_KEY))
                        assertNull(store.read(CreativeComicSessionRuntime.ACCESS_PUBLICATION_KEY))
                        assertEquals(before.generation, checkNotNull(authority.snapshot()).generation)
                        // The earlier response is deliberately still owned here: unchanged admission must resume.
                        val resumed = withContext(Dispatchers.IO) {
                            runCatching { client.newCall(request).execute().use { it.code } }
                        }
                        assertTrue(resumed.isSuccess, "Cancelled unchanged replacement must reopen original admission")
                        assertEquals(200, resumed.getOrNull())
                        assertEquals(2, transport.requests.size)
                    } finally {
                        withTimeout(2_000) { replacing.cancelAndJoin() }
                        held.close()
                    }
                }
            }
        }

    @Test
    fun `remote authority replacement retains cookies and retires the original cached client`(@TempDir root: File) =
        runBlocking<Unit> {
            withFixture(root) { source, manager, runtime, store, helper, adapter ->
                val authority = checkNotNull(runtime.accessAuthority(source))
                val before = checkNotNull(authority.snapshot())
                val cookieScope = CookieScope("ccc-fixture", setOf("www.creative-comic.tw"))
                helper.cookieJar.receiveSetCookie(
                    "https://www.creative-comic.tw/".toHttpUrl(),
                    listOf("neighbor=retained; Max-Age=3600; SameSite=Lax; Path=/local"),
                )
                val cookies = helper.cookieJar.snapshot(cookieScope)
                val cachedClient = source.client.newBuilder().addInterceptor {
                    error("Offline source reached the denied transport")
                }.build()
                val candidate = adapter.candidates("fixture-space", 1).single { it.scope.source.sourceId == source.id }
                val permit = zaimanhuaReceivePermit(adapter, candidate, before.generation)
                val result = authority.replace(
                    before,
                    CreativeComicVerifiedAccess("synthetic-valid-access", "synthetic-account", Long.MAX_VALUE),
                    permit,
                    { true },
                )
                assertInstanceOf(PlatformSessionApplyOutcome.Applied::class.java, result)
                assertEquals("synthetic-valid-access", store.read(CreativeComicBrowserStorage.RECORD_KEY))
                val replacement = checkNotNull(manager.getSource(source.id)) as HttpSource
                assertNotSame(source, replacement)
                val state = checkNotNull(runtime.accessAuthority(replacement)?.snapshot())
                assertEquals("synthetic-valid-access", state.token)
                assertTrue(state.generation > before.generation)
                assertNull(authority.snapshot())
                val retained = helper.cookieJar.snapshot(cookieScope)
                assertEquals(cookies.cookies, retained.cookies)
                assertEquals(cookies.revision, retained.revision)
                assertEquals(cookies.epoch, retained.epoch)
                val rejected = runCatching {
                    cachedClient.newCall(
                        Request.Builder().url("https://api.creative-comic.tw/book/137/info").build(),
                    ).execute().close()
                }.exceptionOrNull()
                assertInstanceOf(java.io.IOException::class.java, rejected)
                assertNull(store.read(CreativeComicSessionRuntime.ACCESS_PUBLICATION_KEY))
            }
        }

    @Test
    fun `a withdrawn grant and stale generation preserve the old encrypted authority`(@TempDir root: File) =
        runBlocking<Unit> {
            withFixture(root) { source, manager, runtime, store, _, adapter ->
                val authority = checkNotNull(runtime.accessAuthority(source))
                val before = checkNotNull(authority.snapshot())
                val candidate = adapter.candidates("fixture-space", 1).single { it.scope.source.sourceId == source.id }
                val policy = SourceSessionPreferences(inMemoryDesktopPreferenceStore())
                val permit = zaimanhuaReceivePermit(adapter, candidate, before.generation, policy)
                policy.setGlobal(false)
                val target = CreativeComicVerifiedAccess("synthetic-access", "synthetic-account", Long.MAX_VALUE)
                assertEquals(
                    PlatformSessionApplyOutcome.LocalNewerOrConflict,
                    authority.replace(before, target, permit) { true },
                )
                assertNull(store.read(CreativeComicBrowserStorage.RECORD_KEY))
                assertSame(source, manager.getSource(source.id))
                assertNull(store.read(CreativeComicSessionRuntime.ACCESS_PUBLICATION_KEY))
                assertEquals(
                    PlatformSessionApplyOutcome.LocalNewerOrConflict,
                    authority.replace(CreativeComicAccessSnapshot(null, before.generation + 1), null, null) { true },
                )
                assertSame(source, manager.getSource(source.id))
            }
        }

    @Test
    fun `publication recovery rebuilds the current authority without restoring an old token`(@TempDir root: File) =
        runBlocking<Unit> {
            withFixture(root) { source, manager, runtime, store, _, _ ->
                assertTrue(store.compareAndSet(CreativeComicBrowserStorage.RECORD_KEY, null, "synthetic-current"))
                assertTrue(
                    store.compareAndSet(
                        CreativeComicSessionRuntime.ACCESS_PUBLICATION_KEY,
                        null,
                        "ccc-access-00000000-0000-0000-0000-000000000001",
                    ),
                )
                assertTrue(runtime.recoverAccessPublication())
                assertEquals("synthetic-current", store.read(CreativeComicBrowserStorage.RECORD_KEY))
                assertNotSame(source, manager.getSource(source.id))
                assertNull(store.read(CreativeComicSessionRuntime.ACCESS_PUBLICATION_KEY))
            }
        }

    private suspend fun withFixture(
        root: File,
        action: suspend (
            HttpSource,
            DesktopExtensionManager,
            CreativeComicSessionRuntime,
            SyncSecureStore,
            DesktopNetworkHelper,
            DesktopSourceSessionPlatformAdapter,
        ) -> Unit,
    ) {
        Sb07RealExtensionFixture.isolatePreferences()
        val previous = Injekt
        val values = mutableMapOf<String, CharArray>()
        val backend = object : CredentialBackend {
            override fun save(account: String, secret: CharArray) {
                values.put(account, secret.copyOf())?.fill(' ')
            }
            override fun load(account: String) = values[account]?.copyOf()
            override fun delete(account: String) {
                values.remove(account)?.fill(' ')
            }
        }
        val profile = initDesktopDIForTest(
            root,
            inMemoryDesktopPreferenceStore(),
            credentialBackendFactory = { backend },
            builtInSources = emptyList(),
        )
        try {
            installSignedCreativeComicFixture(root)
            val manager = Injekt.get<DesktopExtensionManager>()
            manager.loadAll()
            action(
                manager.getSource(CreativeComicBrowserStorage.SOURCE_ID) as HttpSource,
                manager,
                Injekt.get(),
                Injekt.get(),
                Injekt.get(),
                Injekt.get<mihon.data.sync.session.SourceSessionPlatformAdapter>() as DesktopSourceSessionPlatformAdapter,
            )
        } finally {
            profile.closeAndJoin()
            Injekt = previous
            values.values.forEach { it.fill(' ') }
            values.clear()
        }
    }
}
