package mihon.desktop.network

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.window.launchApplication
import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.NativeLibrary
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mihon.desktop.DesktopUiDependencies
import mihon.desktop.LocalDesktopUiDependencies
import mihon.desktop.di.inMemoryDesktopPreferenceStore
import mihon.desktop.di.initDesktopDIForTest
import mihon.desktop.platform.DesktopPlatformPaths
import mihon.desktop.platform.browser.DesktopSourceBrowserSession
import mihon.desktop.ui.browser.DesktopSourceBrowserWindow
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.jupiter.api.Assertions.assertAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.function.Executable
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.Isolated
import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@Tag("native-window")
@Isolated
class WindowsSourceBrowserNetworkFailureNativeTest {
    @Test
    fun `real policy COM failures close the engine before requests escape and release the profile`(
        @TempDir root: File,
    ) {
        val resources = File(checkNotNull(System.getProperty("mihon.sourceBrowser.testFixtures.dir")), "network-fault")
        val api = Native.load(resources.resolve("mihon-source-browser.dll").absolutePath, NetworkFaultProbe::class.java)
        val production = NativeLibrary.getInstance(
            File(
                checkNotNull(System.getProperty("mihon.sourceBrowser.resources.dir")),
                "mihon-source-browser.dll",
            ).absolutePath,
        )
        for (name in listOf("sb_test_network_fault", "sb_test_network_fault_calls")) {
            assertThrows(UnsatisfiedLinkError::class.java) { production.getFunction(name) }
        }
        assertAll(
            (1..2).map { kind ->
                Executable {
                    runBlocking {
                        val requests = AtomicInteger()
                        val requestPaths = CopyOnWriteArrayList<String>()
                        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
                        server.createContext("/") { exchange ->
                            requests.incrementAndGet()
                            requestPaths += exchange.requestURI.path
                            exchange.responseHeaders.add("Content-Type", "text/plain")
                            exchange.sendResponseHeaders(200, -1)
                            exchange.close()
                        }
                        server.start()
                        val paths = paths(root.resolve("profile-$kind"))
                        val url = "http://127.0.0.1:${server.address.port}/policy-$kind".toHttpUrl()
                        val context = SourceBrowserNetworkContext(
                            "SB03 failure fixture/1",
                            Headers.headersOf("X-Source", "BOUND"),
                            setOf(url),
                            SourceBrowserRoute.Direct,
                        )
                        var session: DesktopSourceBrowserSession? = null
                        var engine: WindowsSourceBrowserHost? = null
                        var engineState: WindowsSourceBrowserHost.State? = null
                        var sessionState: DesktopSourceBrowserSession.State? = null
                        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                        val owner = if (kind == 2) {
                            initDesktopDIForTest(root.resolve("di"), inMemoryDesktopPreferenceStore())
                        } else {
                            null
                        }
                        var application: kotlinx.coroutines.Job? = null
                        try {
                            if (kind == 1) {
                                engine = opened(paths, resources, context)
                                assertTrue(engine.state().ready, "Real engine must be ready before arming")
                                assertEquals(0, api.sb_test_network_fault(kind))
                                engine.navigate(url)
                            } else {
                                val captured = AtomicReference<WindowsSourceBrowserHost>()
                                session = DesktopSourceBrowserSession.createWindowsFixture(
                                    paths,
                                    url,
                                    resourceDirectory = resources,
                                    networkContext = context,
                                    prepareNavigation = { host ->
                                        assertTrue(
                                            host.state().ready,
                                            "Real Session engine must be ready before arming",
                                        )
                                        captured.set(host)
                                        check(api.sb_test_network_fault(kind) == 0)
                                    },
                                ) { }
                                val currentSession = session
                                val dependencies = DesktopUiDependencies.fromInjekt()
                                application = scope.launchApplication {
                                    CompositionLocalProvider(LocalDesktopUiDependencies provides dependencies) {
                                        DesktopSourceBrowserWindow(currentSession, visible = false) {
                                            exitApplication()
                                        }
                                    }
                                }
                                withTimeout(20_000) { while (captured.get() == null) delay(20) }
                                engine = captured.get()
                            }
                            withTimeout(10_000) {
                                while (api.sb_test_network_fault_calls(if (kind == 1) 2 else 3) < 1) delay(20)
                            }
                            assertTrue(
                                api.sb_test_network_fault_calls(1) > 0,
                                "Actual request Headers.SetHeader must fail",
                            )
                            assertTrue(api.sb_test_network_fault_calls(5) > 0, "Actual registered handler must run")
                            withTimeout(10_000) {
                                while (requests.get() == 0 && !engine!!.state().policyFailed) delay(20)
                            }
                            // Leave time for an already released request and the real Session monitor.
                            repeat(50) {
                                if (session == null ||
                                    session.state.value.phase == DesktopSourceBrowserSession.Phase.Failed
                                ) {
                                    delay(10)
                                } else {
                                    delay(100)
                                }
                            }
                            engineState = engine!!.state()
                            sessionState = session?.state?.value
                        } finally {
                            if (session != null) session.closeAndJoin() else engine?.close()
                            application?.let { withTimeout(10_000) { it.join() } }
                            scope.cancel()
                            owner?.closeAndJoin()
                            server.stop(0)
                        }
                        // Exercise actual profile release even when the subsequent assertions fail.
                        val reopened = opened(paths, resources, context)
                        try {
                            assertTrue(reopened.state().ready, "The same profile must reopen after close")
                        } finally {
                            reopened.close()
                        }
                        assertAll(
                            {
                                assertEquals(
                                    0,
                                    requests.get(),
                                    "Fault branch $kind must send zero real HTTP requests; paths=$requestPaths",
                                )
                            },
                            {
                                assertTrue(
                                    api.sb_test_network_fault_calls(4) > 0,
                                    "Real GetDeferral must protect the failed request",
                                )
                            },
                            {
                                assertTrue(
                                    api.sb_test_network_fault_calls(6) > 0,
                                    "The actual request URI must be neutralized",
                                )
                            },
                            {
                                assertTrue(
                                    checkNotNull(engineState).policyFailed,
                                    "Host must expose terminal policy failure",
                                )
                            },
                            { assertFalse(checkNotNull(engineState).ready, "Failed engine must not remain ready") },
                            {
                                if (kind == 2) {
                                    assertEquals(DesktopSourceBrowserSession.Phase.Failed, sessionState?.phase)
                                    assertEquals(
                                        SourceBrowserOpenFailure.NetworkContextUnsupported,
                                        sessionState?.openReason,
                                    )
                                }
                            },
                        )
                    }
                }
            },
        )
    }

    private suspend fun opened(
        paths: DesktopPlatformPaths,
        resources: File,
        context: SourceBrowserNetworkContext,
    ) = assertInstanceOf(
        WindowsSourceBrowserHost.OpenResult.Opened::class.java,
        WindowsSourceBrowserHost.open(paths, visible = false, resourceDirectory = resources, networkContext = context),
    ).host

    private fun paths(root: File) = DesktopPlatformPaths.resolve(
        "Windows",
        root.path,
        mapOf("APPDATA" to root.path, "LOCALAPPDATA" to root.path),
    )

    @Suppress("ktlint:standard:function-naming") // Test-only native export spelling.
    private interface NetworkFaultProbe : Library {
        fun sb_test_network_fault(kind: Int): Int
        fun sb_test_network_fault_calls(kind: Int): Int
    }
}
