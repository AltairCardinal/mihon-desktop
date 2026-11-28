package mihon.desktop.network

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.window.launchApplication
import eu.kanade.tachiyomi.core.security.SecurityPreferences
import eu.kanade.tachiyomi.network.CookieScope
import eu.kanade.tachiyomi.source.online.HttpSource
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import mihon.desktop.DesktopUiDependencies
import mihon.desktop.LocalDesktopUiDependencies
import mihon.desktop.di.inMemoryDesktopPreferenceStore
import mihon.desktop.di.initDesktopDIForTest
import mihon.desktop.platform.DesktopNetworkHelper
import mihon.desktop.platform.browser.DesktopSourceBrowserController
import mihon.desktop.platform.browser.DesktopSourceBrowserSession
import mihon.desktop.security.DesktopAppLock
import mihon.desktop.settings.DesktopAppPreferences
import mihon.desktop.settings.GlobalNetworkMode
import mihon.desktop.ui.browser.DesktopSourceBrowserRuntimeHost
import mihon.desktop.ui.cloudflare.DesktopChallengeHomeAction
import mihon.desktop.ui.cloudflare.DesktopChallengeLoginController
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.Request
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.Isolated
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.awt.Frame
import java.awt.event.WindowEvent
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.swing.SwingUtilities

@Tag("native-window")
@EnabledOnOs(OS.WINDOWS)
@Isolated
class WindowsIsolatedSourceBrowseTest {
    @Test
    fun `mounted custom source can browse but its browser never shares the managed session`(@TempDir root: File) =
        runBlocking<Unit> {
            MockWebServer().apply { start(InetAddress.getByName("127.0.0.1"), 0) }.use { server ->
                val target = server.url("/document")
                val documents = LinkedBlockingQueue<RecordedRequest>()
                server.dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        if (request.url != target) return MockResponse(code = 404)
                        documents.add(request)
                        return MockResponse.Builder().code(200).addHeader("Content-Type", "text/html")
                            .addHeader("Cache-Control", "no-store")
                            .addHeader("Set-Cookie", "website=isolated; Path=/; Max-Age=3600")
                            .body("<!doctype html><title>Isolated fixture</title>").build()
                    }
                }
                withMountedSource(root, target) { source, entry, controller ->
                    val jar = Injekt.get<DesktopNetworkHelper>().cookieJar
                    val cookieScope = CookieScope("fixture", setOf(target.host))
                    jar.receiveSetCookie(target, listOf("managed=app; Path=/; Max-Age=3600; SameSite=Lax"))
                    val before = jar.snapshot(cookieScope)
                    repeat(2) { attempt ->
                        val result = withTimeout(30_000) { entry.open(source.id, source, target.toString()) }
                        assertTrue(result.isSuccess, "Browser entry failed: ${result.exceptionOrNull()}")
                        val document = checkNotNull(documents.poll(4, TimeUnit.SECONDS))
                        assertNull(document.headers["Authorization"])
                        assertEquals(if (attempt == 0) null else "website=isolated", document.headers["Cookie"])
                        val session = checkNotNull(controller.activeSession.value)
                        assertTrue(controller.prepareClear(session).isFailure)
                        controller.returnToApp()
                        withTimeout(20_000) { controller.activeSession.first { it == null } }
                        assertEquals(before.cookies, jar.snapshot(cookieScope).cookies)
                        assertEquals(before.revision, jar.snapshot(cookieScope).revision)
                    }
                }
            }
        }

    @Test
    fun `challenge opens the installed extension mirror in an isolated window and can bring it forward`(
        @TempDir root: File,
    ) = runBlocking<Unit> {
        MockWebServer().apply { start(InetAddress.getByName("127.0.0.1"), 0) }.use { server ->
            val sourceRequests = LinkedBlockingQueue<RecordedRequest>()
            val step = AtomicInteger()
            val cookieSent = CompletableDeferred<Unit>()
            val crossed = CompletableDeferred<Unit>()
            val documents = LinkedBlockingQueue<RecordedRequest>()
            val pollVerificationStep = """
                <script>
                  setInterval(async () => {
                    const reply = await fetch('/verification-step', {cache: 'no-store'});
                    const next = await reply.text();
                    if (next) location.href = next;
                  }, 150);
                </script>
            """.trimIndent()
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.url.encodedPath) {
                    "/catalog" -> MockResponse.Builder().code(403)
                        .addHeader("Server", "cloudflare")
                        .body("""<h1 id="challenge-error-title">Verify</h1>""")
                        .build().also { sourceRequests.add(request) }
                    "/" -> MockResponse.Builder().code(200)
                        .addHeader("Content-Type", "text/html")
                        .addHeader("Set-Cookie", "website=isolated; Path=/; Max-Age=3600")
                        .body("<!doctype html><title>Verification fixture</title>$pollVerificationStep")
                        .build().also { documents.add(request) }
                    "/verification-step" -> MockResponse.Builder().code(200).apply {
                        if (request.headers["Cookie"]?.contains("cf_clearance=fixture") == true) {
                            cookieSent.complete(Unit)
                        }
                        when (step.get()) {
                            1 -> addHeader("Set-Cookie", "cf_clearance=fixture; Path=/; HttpOnly; Max-Age=60")
                            2 -> if (request.url.host == "127.0.0.1") {
                                body(server.url("/other-site").newBuilder().host("localhost").build().toString())
                            }
                            3 -> if (request.url.host == "localhost") body(server.url("/").toString())
                        }
                    }.build()
                    "/other-site" -> MockResponse.Builder().code(200)
                        .addHeader("Content-Type", "text/html")
                        .body("<!doctype html><title>Other site</title>$pollVerificationStep")
                        .build().also { crossed.complete(Unit) }
                    else -> MockResponse(code = 404)
                }
            }
            val site = server.url("/")
            // The alternate host belongs to one registered extension; it is not its configured home.
            val alternate = site.newBuilder().host("localhost").build()
            withMountedSource(root, alternate, visible = true) { source, entry, controller ->
                val helper = Injekt.get<DesktopNetworkHelper>()
                val packageName = "fixture.mirror"
                helper.bindSourceOwner { id -> packageName.takeIf { id == source.id } }
                val client = helper.clientForSource(source.id).newBuilder()
                    .addInterceptor { it.proceed(it.request()) }.build()
                every { source.client } returns client
                val cookieScope = CookieScope("fixture", setOf(site.host))
                helper.cookieJar.receiveSetCookie(site, listOf("managed=app; Path=/; Max-Age=3600; SameSite=Lax"))
                val before = helper.cookieJar.snapshot(cookieScope)
                val manager = Injekt.get<CloudflareChallengeManager>()
                val emitted = async(start = CoroutineStart.UNDISPATCHED) { manager.challenges.first() }
                val request = async(Dispatchers.IO) {
                    runCatching {
                        client.newCall(Request.Builder().url(server.url("/catalog?private=query")).build())
                            .execute().close()
                    }
                }
                val challenge = withTimeout(8_000) { emitted.await() }
                assertEquals(packageName, challenge.requestingExtension)
                val windowOpened = withTimeout(30_000) {
                    DesktopChallengeLoginController(manager).execute(
                        { challenge },
                        challenge,
                        DesktopChallengeHomeAction.OpenInApp,
                    )
                }
                assertTrue(windowOpened.dismiss, "Opening failed: ${challenge.state.value}")
                val native = checkNotNull(controller.activeSession.value)
                assertTrue(native.isolatedBrowse)
                assertTrue(native.verificationPage)
                val document = checkNotNull(documents.poll(4, TimeUnit.SECONDS))
                assertNull(document.headers["Authorization"])
                assertNull(document.headers["Cookie"])
                assertInstanceOf(IOException::class.java, request.await().exceptionOrNull())

                lateinit var window: Frame
                SwingUtilities.invokeAndWait {
                    window = Frame.getFrames().single { it.isShowing && it.title.endsWith(" — ${site.host}") }
                    window.extendedState = window.extendedState or Frame.ICONIFIED
                }
                suspend fun awaitIconified(expected: Boolean) = withTimeout(5_000) {
                    while (true) {
                        var iconified = false
                        SwingUtilities.invokeAndWait { iconified = (window.extendedState and Frame.ICONIFIED) != 0 }
                        if (iconified == expected) break
                        delay(25)
                    }
                }
                awaitIconified(true)
                entry.openVerificationPage(challenge).getOrThrow()
                awaitIconified(false)
                assertSame(native, controller.activeSession.value)
                assertEquals(1L, native.foregroundRequest.value)
                assertEquals(1, sourceRequests.size)

                assertFalse(native.state.value.verificationCookiesPresent)
                step.set(1)
                withTimeout(5_000) {
                    cookieSent.await()
                    native.state.first { it.verificationCookiesPresent }
                }
                step.set(2)
                withTimeout(5_000) {
                    crossed.await()
                    native.state.first { !it.verificationCookiesPresent }
                }

                step.set(3)
                withTimeout(8_000) { native.state.first { it.verificationCookiesPresent } }
                SwingUtilities.invokeAndWait {
                    window.dispatchEvent(WindowEvent(window, WindowEvent.WINDOW_CLOSING))
                }
                withTimeout(20_000) { controller.activeSession.first { it == null } }
                assertEquals(before.cookies, helper.cookieJar.snapshot(cookieScope).cookies)
                assertEquals(before.revision, helper.cookieJar.snapshot(cookieScope).revision)
                assertEquals(1, sourceRequests.size)

                val repeatedPrompt = async(start = CoroutineStart.UNDISPATCHED) { manager.challenges.first() }
                val repeat = async(Dispatchers.IO) {
                    runCatching {
                        client.newCall(Request.Builder().url(server.url("/catalog?afterClose=1")).build())
                            .execute().close()
                    }
                }
                try {
                    withTimeout(8_000) {
                        select<Unit> {
                            repeat.onAwait { assertInstanceOf(IOException::class.java, it.exceptionOrNull()) }
                            repeatedPrompt.onAwait {
                                manager.recover(it, ChallengeRecoveryIntent.Cancel)
                                throw AssertionError(
                                    "The source opened another verification prompt after the browser closed",
                                )
                            }
                        }
                    }
                } finally {
                    repeatedPrompt.cancel()
                }
                assertEquals(2, sourceRequests.size)
                assertEquals("/catalog?afterClose=1", sourceRequests.last().target)
                assertEquals("managed=app", sourceRequests.last().headers["Cookie"])
            }
        }
    }

    @Test
    fun `parsed page is ready while an image is still loading`(@TempDir root: File) = runBlocking<Unit> {
        val releaseImage = CountDownLatch(1)
        val requestedImage = CompletableDeferred<Unit>()
        val parsed = CompletableDeferred<Unit>()
        MockWebServer().apply { start(InetAddress.getByName("127.0.0.1"), 0) }.use { server ->
            val target = server.url("/document")
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.url.encodedPath) {
                    "/document" -> MockResponse.Builder().code(200).addHeader("Content-Type", "text/html")
                        .body(
                            """
                            <!doctype html><title>Slow image fixture</title>
                            <script>document.addEventListener('DOMContentLoaded', () => fetch('/parsed'));</script>
                            <img src="/held-image.png">
                            """.trimIndent(),
                        ).build()
                    "/held-image.png" -> {
                        requestedImage.complete(Unit)
                        releaseImage.await(12, TimeUnit.SECONDS)
                        MockResponse(code = 204)
                    }
                    "/parsed" -> {
                        parsed.complete(Unit)
                        MockResponse(code = 204)
                    }
                    else -> MockResponse(code = 404)
                }
            }
            withMountedSource(root, target) { source, entry, controller ->
                val opening = async { entry.open(source.id, source, target.toString()) }
                try {
                    withTimeout(8_000) {
                        parsed.await()
                        requestedImage.await()
                    }
                    val ready = withTimeoutOrNull(2_500) { opening.await() }?.isSuccess
                    assertTrue(ready == true, "The document is parsed but the source browser still waits for the image")
                    assertEquals(DesktopSourceBrowserSession.Phase.Ready, controller.activeSession.value?.state?.value?.phase)
                    assertEquals(1L, releaseImage.count)
                } finally {
                    releaseImage.countDown()
                    opening.join()
                }
            }
        }
    }

    @Test
    fun `document timeout retains a failed browser that can retry`(@TempDir root: File) = runBlocking<Unit> {
        val releaseResponse = CountDownLatch(1)
        MockWebServer().apply { start(InetAddress.getByName("127.0.0.1"), 0) }.use { server ->
            val target = server.url("/document")
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.url != target) return MockResponse(code = 404)
                    releaseResponse.await(35, TimeUnit.SECONDS)
                    return MockResponse.Builder().code(200).addHeader("Content-Type", "text/html")
                        .body("<!doctype html><title>Recovered document</title>").build()
                }
            }
            withMountedSource(root, target) { source, entry, controller ->
                try {
                    val failed = withTimeout(30_000) { entry.open(source.id, source, target.toString()) }
                    assertTrue(failed.isFailure)
                    val session = checkNotNull(controller.activeSession.value)
                    assertEquals(DesktopSourceBrowserSession.Phase.Failed, session.state.value.phase)
                    releaseResponse.countDown()
                    controller.retry()
                    withTimeout(12_000) { session.state.first { it.phase == DesktopSourceBrowserSession.Phase.Ready } }
                } finally {
                    releaseResponse.countDown()
                }
            }
        }
    }

    private suspend fun withMountedSource(
        root: File,
        target: HttpUrl,
        visible: Boolean = false,
        exercise: suspend (HttpSource, DesktopSourceBrowserEntryRuntime, DesktopSourceBrowserController) -> Unit,
    ) {
        val source = mockk<HttpSource>(relaxed = true) {
            every { id } returns 71L
            every { name } returns "Browser fixture"
            every { lang } returns "en"
            every { baseUrl } returns target.resolve("/")!!.toString()
            every { headers } returns Headers.headersOf("Authorization", "Bearer should-stay-in-app")
        }
        val preferences = inMemoryDesktopPreferenceStore()
        DesktopAppPreferences(preferences).globalNetworkMode.set(GlobalNetworkMode.DIRECT)
        val owner = initDesktopDIForTest(root, preferences, builtInSources = listOf(source))
        val network = Injekt.get<DesktopNetworkHelper>()
        val custom = network.clientForSource(source.id).newBuilder()
            .addInterceptor { it.proceed(it.request()) }.build()
        every { source.client } returns custom
        val controller = Injekt.get<DesktopSourceBrowserController>()
        val entry = Injekt.get<DesktopSourceBrowserEntryRuntime>()
        val dependencies = DesktopUiDependencies.fromInjekt()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val app = scope.launchApplication {
            CompositionLocalProvider(LocalDesktopUiDependencies provides dependencies) {
                DesktopSourceBrowserRuntimeHost(
                    controller,
                    Injekt.get<DesktopAppLock>(),
                    Injekt.get<SecurityPreferences>(),
                    Injekt.get<DesktopAppPreferences>(),
                    visible = visible,
                )
            }
        }
        try {
            exercise(source, entry, controller)
        } finally {
            controller.closeAndJoin()
            app.cancel()
            withTimeout(10_000) { app.join() }
            scope.cancel()
            owner.closeAndJoin()
        }
    }
}
