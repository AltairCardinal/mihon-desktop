package mihon.desktop.extension

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.window.launchApplication
import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.net.httpserver.HttpServer
import eu.kanade.tachiyomi.core.security.SecurityPreferences
import eu.kanade.tachiyomi.network.CookieApplyResult
import eu.kanade.tachiyomi.network.CookieProjectionResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mihon.desktop.DesktopUiDependencies
import mihon.desktop.LocalDesktopUiDependencies
import mihon.desktop.di.inMemoryDesktopPreferenceStore
import mihon.desktop.di.initDesktopDIForTest
import mihon.desktop.network.SourceBrowserNetworkContext
import mihon.desktop.network.SourceBrowserRoute
import mihon.desktop.network.WindowsSourceBrowserHost
import mihon.desktop.platform.CredentialBackend
import mihon.desktop.platform.DesktopNetworkHelper
import mihon.desktop.platform.DesktopPlatformPaths
import mihon.desktop.platform.browser.DesktopSourceBrowserController
import mihon.desktop.platform.browser.DesktopSourceCookieClearer
import mihon.desktop.security.DesktopAppLock
import mihon.desktop.settings.DesktopAppPreferences
import mihon.desktop.ui.browser.DesktopSourceBrowserRuntimeHost
import mihon.desktop.ui.browser.SourceBrowserWindowBody
import mihon.domain.sync.security.SyncSecureStore
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.Isolated
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger

@Tag("native-window")
@Isolated
class CreativeComicClearRecoveryNativeTest {
    @Test
    fun `confirmed clear resumes after partial native deletion and profile reopen`(@TempDir root: File) =
        runBlocking<Unit> {
            Sb07RealExtensionFixture.isolatePreferences()
            val previous = Injekt
            val backend = testCredentials()
            val resources = File(checkNotNull(System.getProperty("mihon.sourceBrowser.testFixtures.dir")), "browser")
            val probe = Native.load(resources.resolve("mihon-source-browser.dll").absolutePath, ClearProbe::class.java)
            val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            server.createContext("/") { exchange ->
                val document = if (exchange.requestURI.path == "/seed") {
                    """<script>
                        localStorage.setItem("accessToken", "old-access");
                        localStorage.setItem("refreshToken", "old-refresh");
                        localStorage.setItem("userId", "old-account");
                        localStorage.setItem("isTaskSign", "true");
                        localStorage.setItem("keep", "preserved");
                    </script>
                    """.trimIndent()
                } else {
                    "<p>Observe</p>"
                }.encodeToByteArray()
                exchange.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
                exchange.sendResponseHeaders(200, document.size.toLong())
                exchange.responseBody.use { it.write(document) }
            }
            server.start()
            val fixture = "http://127.0.0.1:${server.address.port}/".toHttpUrl()
            val scope = CreativeComicSessionRuntime.CLEAR_SCOPE
            val participant = CreativeComicSessionRuntime.CLEAR_PARTICIPANT_ID
            val tokenKey = CreativeComicBrowserStorage.RECORD_KEY
            val sourceUrl = CreativeComicBrowserStorage.BROWSER_ORIGIN
            val operation = "confirmed-ccc-clear"
            try {
                val initial = initDesktopDIForTest(root, inMemoryDesktopPreferenceStore(), credentialBackendFactory = {
                    backend
                })
                try {
                    installSignedCreativeComicFixture(root)
                    Injekt.get<DesktopExtensionManager>().loadAll()
                    val paths = Injekt.get<DesktopPlatformPaths>()
                    val helper = Injekt.get<DesktopNetworkHelper>()
                    val secure = Injekt.get<SyncSecureStore>()
                    val runtime = Injekt.get<CreativeComicSessionRuntime>()
                    assertTrue(secure.compareAndSet(tokenKey, null, "old-app-token"))
                    helper.cookieJar.receiveSetCookie(sourceUrl, listOf("sid=old; Max-Age=3600; SameSite=Lax; Path=/"))
                    val base = helper.cookieJar.snapshot(scope)
                    val browser = open(paths, resources)
                    try {
                        browser.load(checkNotNull(fixture.resolve("/seed")))
                        assertEquals("old-access", probe.entries(fixture)["accessToken"])
                        val applier = helper.sourceSessionApplier
                        applier.bindProjection(
                            creativeComicTestProjection(root, CookieProjectionResult.RetryableFailure),
                        )
                            .use {
                                applier.bindMaterialParticipant(participant) { _, _ ->
                                    error("Projection must precede material settlement")
                                }.use {
                                    assertInstanceOf(
                                        CookieApplyResult.Pending::class.java,
                                        applier.clearWithMaterial(
                                            operation,
                                            scope,
                                            base.revision,
                                            base.epoch,
                                            emptySet(),
                                            participant,
                                            stage = { runtime.stageClear(operation) },
                                            tryClaim = { true },
                                        ),
                                    )
                                }
                            }
                        Memory(1024L * Native.WCHAR_SIZE).use {
                            assertEquals(0, probe.sb_test_site_storage(fixture.port, 2, it, 1024))
                        }
                        assertEquals("old-refresh", probe.entries(fixture)["refreshToken"])
                        assertEquals("old-app-token", secure.read(tokenKey))
                        assertThrows(IOException::class.java) { helper.cookieJar.get(sourceUrl) }
                    } finally {
                        browser.close()
                    }
                } finally {
                    initial.closeAndJoin()
                }

                val reopened = initDesktopDIForTest(root, inMemoryDesktopPreferenceStore(), credentialBackendFactory = {
                    backend
                })
                try {
                    val paths = Injekt.get<DesktopPlatformPaths>()
                    val helper = Injekt.get<DesktopNetworkHelper>()
                    val manager = Injekt.get<DesktopExtensionManager>()
                    val runtime = Injekt.get<CreativeComicSessionRuntime>()
                    val before = checkNotNull(manager.getSource(CreativeComicBrowserStorage.SOURCE_ID))
                    val clearer = DesktopSourceCookieClearer(paths, helper, runtime, operation) {
                        WindowsSourceBrowserHost.openCreativeComicClear(paths, resources).also {
                            if (it is WindowsSourceBrowserHost.OpenResult.Opened) {
                                try {
                                    assertEquals(0, probe.sb_test_site_storage_clear_origin(fixture.port))
                                } catch (failure: AssertionError) {
                                    it.host.close()
                                    throw failure
                                }
                            }
                        }
                    }
                    try {
                        assertTrue(helper.sourceSessionApplier.isMaterialRecoveryPending(participant))
                        val restored = assertInstanceOf(
                            CookieApplyResult.Applied::class.java,
                            clearer.resumeCreativeComic { true },
                        )
                        assertTrue(restored.committed)
                        assertEquals(null, Injekt.get<SyncSecureStore>().read(tokenKey))
                        assertTrue(helper.cookieJar.get(sourceUrl).isEmpty())
                        assertNotSame(before, manager.getSource(CreativeComicBrowserStorage.SOURCE_ID))
                    } finally {
                        clearer.close()
                    }
                    val browser = open(paths, resources)
                    try {
                        browser.load(fixture)
                        assertEquals(mapOf("keep" to "preserved"), probe.entries(fixture))
                    } finally {
                        browser.close()
                    }
                } finally {
                    reopened.closeAndJoin()
                }
            } finally {
                server.stop(0)
                Injekt = previous
            }
        }

    @OptIn(ExperimentalComposeUiApi::class)
    @Test
    fun `signed CCC clear controls preserve data on cancel and settle confirmed account removal`(@TempDir root: File) =
        runBlocking<Unit> {
            Sb07RealExtensionFixture.isolatePreferences()
            val previous = Injekt
            val target = "http://www.creative-comic.tw/ccc-clear-fixture".toHttpUrl()
            val requests = AtomicInteger()
            val proxy = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            proxy.createContext("/") { exchange ->
                // The normal host navigates only through this isolated proxy. It never forwards.
                val allowed = exchange.requestMethod == "GET" && exchange.requestURI.toString() == target.toString()
                if (allowed) {
                    requests.incrementAndGet()
                    val body = "<p>Offline CCC clear fixture</p>".encodeToByteArray()
                    exchange.responseHeaders.set("Content-Type", "text/html; charset=utf-8")
                    exchange.sendResponseHeaders(200, body.size.toLong())
                    exchange.responseBody.use { it.write(body) }
                } else {
                    exchange.sendResponseHeaders(403, -1)
                    exchange.close()
                }
            }
            proxy.start()
            try {
                val credentials = testCredentials()
                val profile = initDesktopDIForTest(root, inMemoryDesktopPreferenceStore(), credentialBackendFactory = {
                    credentials
                })
                try {
                    installSignedCreativeComicFixture(root)
                    val manager = Injekt.get<DesktopExtensionManager>()
                    manager.loadAll()
                    val sourceId = CreativeComicBrowserStorage.SOURCE_ID
                    val source = checkNotNull(manager.getSource(sourceId))
                    val helper = Injekt.get<DesktopNetworkHelper>()
                    val secure = Injekt.get<SyncSecureStore>()
                    val controller = Injekt.get<DesktopSourceBrowserController>()
                    val dependencies = DesktopUiDependencies.fromInjekt()
                    val tokenKey = CreativeComicBrowserStorage.RECORD_KEY
                    val origin = CreativeComicBrowserStorage.BROWSER_ORIGIN
                    val scope = CreativeComicSessionRuntime.CLEAR_SCOPE
                    assertTrue(secure.compareAndSet(tokenKey, null, "old-app-token"))
                    helper.cookieJar.receiveSetCookie(
                        origin,
                        listOf("sid=old; Max-Age=3600; Secure; SameSite=Lax; Path=/"),
                    )
                    val before = helper.cookieJar.snapshot(scope)
                    val application = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                    val mounted = application.launchApplication {
                        CompositionLocalProvider(LocalDesktopUiDependencies provides dependencies) {
                            DesktopSourceBrowserRuntimeHost(
                                controller,
                                Injekt.get<DesktopAppLock>(),
                                Injekt.get<SecurityPreferences>(),
                                Injekt.get<DesktopAppPreferences>(),
                                visible = false,
                            )
                        }
                    }
                    try {
                        val mode = SourceBrowserNetworkContext(
                            "CCC clear fixture",
                            Headers.headersOf(),
                            setOf(target),
                            SourceBrowserRoute.HttpProxy("127.0.0.1", proxy.address.port),
                        )
                        controller.open(sourceId, source, target, mode, isCurrentSource = {
                            manager.getSource(sourceId) === source
                        }).getOrThrow()
                        val session = checkNotNull(controller.activeSession.value)
                        assertEquals(1, requests.get())
                        val scene = ImageComposeScene(960, 720, coroutineContext = coroutineContext) {
                            CompositionLocalProvider(LocalDesktopUiDependencies provides dependencies) {
                                SourceBrowserWindowBody(session, controller, page = {})
                            }
                        }
                        try {
                            scene.await { scene.control("source-browser-clear") != null }
                            scene.click("source-browser-clear")
                            scene.await { scene.control("source-browser-clear-confirm") != null }
                            val text = scene.browserNodes().flatMap { node ->
                                node.config.getOrElse(SemanticsProperties.Text) { emptyList() }
                            }
                            assertTrue(
                                text.any {
                                    it.text.contains("CCC sign-in data") || it.text.contains("本机的 CCC 登录数据")
                                },
                            )
                            scene.click("source-browser-clear-dismiss")
                            scene.await { scene.control("source-browser-clear-confirm") == null }
                            val afterCancel = helper.cookieJar.snapshot(scope)
                            assertEquals(before, afterCancel.copy(capturedAtMillis = before.capturedAtMillis))
                            assertEquals("old-app-token", secure.read(tokenKey))
                            assertTrue(manager.getSource(sourceId) === source)

                            scene.click("source-browser-clear")
                            scene.await { scene.control("source-browser-clear-confirm") != null }
                            scene.click("source-browser-clear-confirm")
                            scene.await { controller.activeSession.value == null && !controller.clearing.value }
                            assertNull(controller.feedback.value)
                            assertTrue(helper.cookieJar.get(origin).isEmpty())
                            assertNull(secure.read(tokenKey))
                            assertNotSame(source, manager.getSource(sourceId))
                            assertEquals(1, requests.get(), "Clear opens no document through the original proxy")
                        } finally {
                            scene.close()
                        }
                    } finally {
                        controller.closeAndJoin()
                        mounted.cancel()
                        withTimeout(10_000) { mounted.join() }
                        application.cancel()
                    }
                } finally {
                    profile.closeAndJoin()
                }
            } finally {
                proxy.stop(0)
                Injekt = previous
            }
        }

    @OptIn(ExperimentalComposeUiApi::class)
    private fun ImageComposeScene.browserNodes(): List<SemanticsNode> {
        fun flatten(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::flatten)
        return semanticsOwners.flatMap { flatten(it.rootSemanticsNode) }
    }

    @OptIn(ExperimentalComposeUiApi::class)
    private fun ImageComposeScene.control(tag: String) = browserNodes().firstOrNull {
        it.config.getOrElse(SemanticsProperties.TestTag) { "" } == tag
    }

    @OptIn(ExperimentalComposeUiApi::class)
    private fun ImageComposeScene.click(tag: String) {
        val node = checkNotNull(control(tag)) { "Missing production control $tag" }
        assertTrue(checkNotNull(node.config[SemanticsActions.OnClick].action).invoke())
    }

    @OptIn(ExperimentalComposeUiApi::class)
    private suspend fun ImageComposeScene.await(until: () -> Boolean) = withTimeout(30_000) {
        while (!until()) {
            render()
            delay(20)
        }
    }

    private fun testCredentials(): CredentialBackend = object : CredentialBackend {
        private val values = mutableMapOf<String, CharArray>()
        override fun load(account: String): CharArray? = values[account]?.copyOf()
        override fun save(account: String, secret: CharArray) {
            values[account] = secret.copyOf()
        }
        override fun delete(account: String) {
            values.remove(account)?.fill('\u0000')
        }
    }

    private suspend fun open(paths: DesktopPlatformPaths, resources: File): WindowsSourceBrowserHost = assertInstanceOf(
        WindowsSourceBrowserHost.OpenResult.Opened::class.java,
        WindowsSourceBrowserHost.open(paths, visible = false, resourceDirectory = resources),
    ).host

    private suspend fun WindowsSourceBrowserHost.load(url: HttpUrl) {
        val before = state().navigations
        navigate(url)
        withTimeout(10_000) { while (state().navigations <= before) delay(20) }
    }

    private fun ClearProbe.entries(url: HttpUrl): Map<String, String> =
        Memory(2048L * Native.WCHAR_SIZE).use {
            assertEquals(0, sb_test_site_storage(url.port, 0, it, 2048))
            val rows = Json.parseToJsonElement(it.getWideString(0)).jsonObject.getValue("entries").jsonArray
            rows.associate { row -> row.jsonArray[0].jsonPrimitive.content to row.jsonArray[1].jsonPrimitive.content }
        }

    @Suppress("ktlint:standard:function-naming") // Test DLL export names.
    private interface ClearProbe : Library {
        fun sb_test_site_storage_clear_origin(port: Int): Int
        fun sb_test_site_storage(port: Int, operation: Int, output: Pointer, capacity: Int): Int
    }
}
