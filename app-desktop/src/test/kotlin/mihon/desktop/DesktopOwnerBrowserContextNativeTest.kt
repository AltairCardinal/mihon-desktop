package mihon.desktop

import androidx.compose.material3.Text
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.awt.ComposeWindow
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.launchApplication
import androidx.compose.ui.window.rememberWindowState
import com.sun.net.httpserver.HttpServer
import eu.kanade.domain.ui.model.ThemeMode
import eu.kanade.tachiyomi.source.Source
import io.mockk.every
import io.mockk.spyk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mihon.desktop.di.inMemoryDesktopPreferenceStore
import mihon.desktop.di.initDesktopDIForTest
import mihon.desktop.network.SourceBrowserContextResult
import mihon.desktop.platform.DesktopNetworkHelper
import mihon.desktop.settings.DesktopAppPreferences
import mihon.desktop.settings.GlobalNetworkMode
import mihon.desktop.test.http.SourceBrowserTestFixture
import mihon.desktop.ui.browse.DesktopSourceLoginController
import mihon.desktop.ui.browse.DesktopSourceRecoveryIntent
import mihon.desktop.ui.browse.SourceBrowseQueryCoordinator
import mihon.desktop.ui.theme.DesktopTheme
import mihon.desktop.ui.theme.LocalDesktopDarkTheme
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.Isolated
import tachiyomi.domain.source.service.SourceLoginState
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.source.service.SourceMangaSearchService
import tachiyomi.domain.source.service.SourceQuery
import tachiyomi.domain.source.service.SourceQueryState
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.Callable
import java.util.concurrent.FutureTask
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.swing.SwingUtilities

@Tag("native-window")
@Isolated
@OptIn(ExperimentalComposeUiApi::class)
class DesktopOwnerBrowserContextNativeTest {
    @Test
    fun `production owner mount provides its dependencies to the real browser window and preserves return`(
        @TempDir root: File,
    ) = runBlocking {
        val previous = Injekt
        val store = inMemoryDesktopPreferenceStore()
        DesktopAppPreferences(store).globalNetworkMode.set(GlobalNetworkMode.DIRECT)
        val context = initDesktopDIForTest(root.resolve("profile"), store)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val bytes = "<!doctype html><title>owner context</title>fixture".toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        val dependencies = DesktopUiDependencies.fromInjekt()
        val preferences = spyk(dependencies.appPreferences)
        val themeReads = AtomicInteger()
        every { preferences.themeMode } answers {
            themeReads.incrementAndGet()
            callOriginal()
        }
        preferences.themeMode.set(ThemeMode.DARK)
        val ownedDependencies = dependencies.copy(appPreferences = preferences)
        val owner = DesktopOwnerStartup(
            DesktopOwnerIngressDependencies(Injekt.get(), ownedDependencies),
            Injekt.get(),
            Injekt.get(),
        )
        val controller = requireNotNull(ownedDependencies.sourceBrowserController)
        val helper = Injekt.get<DesktopNetworkHelper>()
        val primary = CompletableDeferred<ComposeWindow>()
        val primaryDark = AtomicBoolean()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val app = scope.launchApplication {
            Window(
                onCloseRequest = {},
                visible = true,
                title = "isolated owner context",
                state = rememberWindowState(position = WindowPosition.Absolute((-20_000).dp, (-20_000).dp)),
            ) {
                SideEffect {
                    window.focusableWindowState = false
                    window.isAutoRequestFocus = false
                }
                // This is Main's production owner mount, without a test-supplied provider.
                DesktopOwnerUiContent(owner, sourceBrowserVisible = false) {
                    val actual = LocalDesktopUiDependencies.current
                    DesktopTheme {
                        val dark = LocalDesktopDarkTheme.current
                        SideEffect {
                            assertSame(ownedDependencies, actual)
                            primaryDark.set(dark)
                            primary.complete(window)
                        }
                        Text("Owner content")
                    }
                }
            }
        }
        try {
            val primaryWindow = withTimeout(10_000) { primary.await() }
            assertTrue(primaryDark.get())
            val initialThemeReads = themeReads.get()
            val url = "http://127.0.0.1:${server.address.port}/".toHttpUrl()
            val network = assertInstanceOf(
                SourceBrowserContextResult.Ready::class.java,
                helper.browserNetworkContext(71, helper.client, okhttp3.Headers.headersOf(), url),
            ).context
            val source = object : Source {
                override val id = 71L
                override val name = "Owner window context"
            }
            assertTrue(withTimeout(20_000) { controller.open(71, source, url, network) }.isSuccess)
            val browser = withTimeout(15_000) {
                var result: ComposeWindow? = null
                while (result == null) {
                    result = edt {
                        java.awt.Window.getWindows().filterIsInstance<ComposeWindow>().singleOrNull {
                            it.isDisplayable && it !== primaryWindow && returnButton(it) != null
                        }
                    }
                    if (result == null) delay(20)
                }
                result
            }
            assertTrue(
                themeReads.get() > initialThemeReads,
                "The browser DesktopTheme must read this exact owner's preferences",
            )
            preferences.themeMode.set(ThemeMode.LIGHT)
            withTimeout(5_000) { while (primaryDark.get()) delay(20) }
            assertTrue(edt { returnButton(browser) != null && browser.isDisplayable })
            edt {
                val action = requireNotNull(returnButton(browser)).config[SemanticsActions.OnClick].action
                assertTrue(requireNotNull(action).invoke())
            }
            withTimeout(20_000) { while (controller.activeSession.value != null) delay(20) }
            withTimeout(5_000) { while (edt { browser.isDisplayable }) delay(20) }
            assertTrue(edt { primaryWindow.isDisplayable }, "Returning must retain the primary owner window")
            assertFalse(edt { browser.isDisplayable })
            assertEquals(0, controller.feedback.value?.let { 1 } ?: 0)
        } finally {
            try {
                controller.closeAndJoin()
            } finally {
                app.cancel()
                withTimeout(10_000) { app.join() }
                scope.cancel()
                context.closeAndJoin()
                server.stop(0)
                Injekt = previous
            }
        }
    }

    @Test
    fun `production packaged login retries its original unauthorized query`(
        @TempDir root: File,
    ) = runBlocking {
        val nativeOverride = System.getProperty("mihon.sourceBrowser.resources.dir")
        val applicationResources = System.getProperty("compose.application.resources.dir")
        System.clearProperty("mihon.sourceBrowser.resources.dir")
        System.setProperty(
            "compose.application.resources.dir",
            requireNotNull(System.getProperty("mihon.sourceBrowser.packagedResources.dir")),
        )
        val previous = Injekt
        val store = inMemoryDesktopPreferenceStore()
        DesktopAppPreferences(store).globalNetworkMode.set(GlobalNetworkMode.DIRECT)
        val context = initDesktopDIForTest(root.resolve("profile"), store)
        val pageCalls = AtomicInteger()
        val allowed = AtomicInteger()
        val rejected = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val catalog = exchange.requestURI.path.endsWith("/catalog")
            val authenticated = exchange.requestHeaders.getFirst(
                "Cookie",
            ).orEmpty().contains("rs02_fixture=local-session-only")
            val code = if (catalog && !authenticated) 401 else 200
            if (catalog) {
                if (authenticated) allowed.incrementAndGet() else rejected.incrementAndGet()
            } else {
                pageCalls.incrementAndGet()
                exchange.responseHeaders.add(
                    "Set-Cookie",
                    "rs02_fixture=local-session-only; Path=/test/source-browser/site; Max-Age=3600; HttpOnly; SameSite=Lax",
                )
            }
            val body = if (catalog) {
                """{"items":[{"url":"/manga/fixture","title":"restored"}]}"""
            } else {
                "<!doctype html><title>fixed local authentication completed</title>fixture"
            }
            val bytes = body.toByteArray()
            exchange.sendResponseHeaders(code, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        val helper = Injekt.get<DesktopNetworkHelper>()
        val fixture = SourceBrowserTestFixture(
            root,
            helper,
            "http://127.0.0.1:${server.address.port}",
            verifyProfile = {},
        )
        fixture.prepare()
        val dependencies = DesktopUiDependencies.fromInjekt()
        val owner =
            DesktopOwnerStartup(DesktopOwnerIngressDependencies(Injekt.get(), dependencies), Injekt.get(), Injekt.get())
        val controller = requireNotNull(dependencies.sourceBrowserController)
        val source = fixture.source
        assertSame(source, Injekt.get<SourceManager>().get(source.id))
        assertInstanceOf(
            SourceBrowserContextResult.Ready::class.java,
            helper.browserNetworkContext(source.id, source.client, source.headers, source.baseUrl.toHttpUrl()),
        )
        val query = SourceBrowseQueryCoordinator(SourceMangaSearchService())
        query.load(source, 1, SourceQuery.Popular)
        assertInstanceOf(SourceQueryState.Failure::class.java, query.state)
        val intent = assertInstanceOf(DesktopSourceRecoveryIntent.OpenLogin::class.java, query.recoveryIntent(source))
        val loginController = DesktopSourceLoginController(dependencies.sourceLoginSessionFactory, query)
        val primary = CompletableDeferred<ComposeWindow>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val app = scope.launchApplication {
            Window(
                onCloseRequest = {},
                title = "isolated full login chain",
                state = rememberWindowState(position = WindowPosition.Absolute((-20_000).dp, (-20_000).dp)),
            ) {
                SideEffect {
                    window.focusableWindowState = false
                    window.isAutoRequestFocus = false
                }
                DesktopOwnerUiContent(owner, sourceBrowserVisible = false) {
                    SideEffect { primary.complete(window) }
                    DesktopTheme { Text("Production source login") }
                }
            }
        }
        try {
            val primaryWindow = withTimeout(10_000) { primary.await() }
            val login = async { loginController.login(source, intent) }
            withTimeout(25_000) {
                while (pageCalls.get() == 0 && !login.isCompleted) delay(20)
            }
            assertTrue(
                pageCalls.get() > 0,
                "Production factory must reach native navigation; " +
                    "result=${if (login.isCompleted) login.await() else null}, " +
                    "controllerFailure=${controller.feedback.value}, jar=${helper.cookieJar.status.value}",
            )
            val browser = withTimeout(10_000) {
                var result: ComposeWindow? = null
                while (result == null) {
                    result = edt {
                        java.awt.Window.getWindows().filterIsInstance<ComposeWindow>().singleOrNull {
                            it.isDisplayable && it !== primaryWindow && returnButton(it) != null
                        }
                    }
                    if (result == null) delay(20)
                }
                result
            }
            withTimeout(10_000) {
                while (controller.activeSession.value?.state?.value?.phase !=
                    mihon.desktop.platform.browser.DesktopSourceBrowserSession.Phase.Ready
                ) {
                    delay(20)
                }
            }
            edt {
                assertTrue(
                    requireNotNull(
                        requireNotNull(returnButton(browser)).config[SemanticsActions.OnClick].action,
                    ).invoke(),
                )
            }
            assertInstanceOf(SourceLoginState.Authenticated::class.java, withTimeout(20_000) { login.await() })
            assertInstanceOf(SourceQueryState.Content::class.java, query.state)
            assertEquals(1, rejected.get())
            assertEquals(1, allowed.get())
            withTimeout(10_000) { while (controller.activeSession.value != null) delay(20) }
        } finally {
            controller.closeAndJoin()
            app.cancel()
            withTimeout(10_000) { app.join() }
            scope.cancel()
            fixture.close()
            server.stop(0)
            context.closeAndJoin()
            Injekt = previous
            if (nativeOverride == null) {
                System.clearProperty("mihon.sourceBrowser.resources.dir")
            } else {
                System.setProperty("mihon.sourceBrowser.resources.dir", nativeOverride)
            }
            if (applicationResources == null) {
                System.clearProperty("compose.application.resources.dir")
            } else {
                System.setProperty("compose.application.resources.dir", applicationResources)
            }
        }
    }

    private fun returnButton(window: ComposeWindow): SemanticsNode? {
        fun flatten(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::flatten)
        return window.semanticsOwners.flatMap { flatten(it.rootSemanticsNode) }.singleOrNull {
            it.config.getOrNull(SemanticsProperties.TestTag) == "source-browser-return"
        }
    }

    private fun <T> edt(action: () -> T): T {
        val task = FutureTask(Callable(action))
        SwingUtilities.invokeAndWait(task)
        return task.get()
    }
}
