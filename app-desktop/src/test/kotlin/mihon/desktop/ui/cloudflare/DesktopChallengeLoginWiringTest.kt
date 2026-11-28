package mihon.desktop.ui.cloudflare

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.AbstractApplier
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Composition
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import eu.kanade.tachiyomi.network.DesktopCookieJar
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import mihon.desktop.network.ChallengeRecoveryAction
import mihon.desktop.network.ChallengeRecoveryIntent
import mihon.desktop.network.ChallengeRecoveryState
import mihon.desktop.network.ChallengeRecoveryTerminal
import mihon.desktop.network.CloudflareChallenge
import mihon.desktop.network.CloudflareChallengeManager
import mihon.desktop.network.CloudflareInterceptor
import mihon.desktop.network.DesktopAuthenticatedSessionCommitter
import mihon.desktop.network.DesktopBrowserOpener
import mihon.desktop.network.DesktopChallengeBrowserLoginBridge
import mihon.desktop.network.DesktopRequestingExtension
import mihon.desktop.network.FlareSolverrClient
import mihon.desktop.settings.DesktopAppPreferences
import mihon.desktop.ui.settings.FlareSolverrSettingsSectionContent
import mihon.desktop.ui.settings.FlareSolverrSwitchItem
import mihon.desktop.ui.settings.FlareSolverrUrlError
import mihon.desktop.ui.settings.FlareSolverrUrlItem
import mihon.desktop.ui.settings.cloudflareCookieImportedFeedback
import mihon.desktop.ui.settings.flareSolverrSettingsSection
import mihon.desktop.ui.settings.flareSolverrSettingsState
import mihon.desktop.ui.settings.updateFlareSolverrEnabled
import mihon.desktop.ui.settings.updateFlareSolverrUrl
import mihon.desktop.ui.source.desktopSourceErrorMessage
import mihon.domain.error.AppError
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.DesktopPreferenceStore
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.domain.source.service.AuthenticatedCookie
import tachiyomi.domain.source.service.AuthenticatedSession
import tachiyomi.domain.source.service.SourceLoginRequest
import tachiyomi.domain.source.service.toSourceAppError
import tachiyomi.i18n.MR
import tachiyomi.i18n.session.SourceSessionMR
import java.io.IOException
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.prefs.Preferences

@OptIn(ExperimentalCoroutinesApi::class)
class DesktopChallengeLoginWiringTest {
    @Test
    fun `verification prompt is published from headers without waiting for the body`() = runBlocking<Unit> {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(
                MockResponse.Builder().code(403)
                    .addHeader("Server", "cloudflare")
                    .addHeader("Cf-Mitigated", "challenge")
                    .body("""<h1 id="challenge-error-title">Verify</h1>""")
                    .bodyDelay(4, TimeUnit.SECONDS)
                    .build(),
            )
            val manager = CloudflareChallengeManager()
            val client = OkHttpClient.Builder().addInterceptor(CloudflareInterceptor(manager)).build()
            val emitted = async(start = CoroutineStart.UNDISPATCHED) { manager.challenges.first() }
            val call = client.newCall(Request.Builder().url(server.url("/catalog")).build())
            val response = async(Dispatchers.IO) { runCatching { call.execute().close() } }
            try {
                val challenge = withTimeout(2_000) { emitted.await() }
                assertEquals(
                    ChallengeRecoveryState.Cancelled,
                    manager.recover(challenge, ChallengeRecoveryIntent.Cancel),
                )
                assertInstanceOf(IOException::class.java, response.await().exceptionOrNull())
            } finally {
                emitted.cancel()
                call.cancel()
            }
        }
    }

    @Test
    fun `only challenges for the opened verification site and extension stop reopening the prompt`() = runBlocking {
        MockWebServer().use { server ->
            val secondaryStarted = CountDownLatch(1)
            val releaseSecondary = CountDownLatch(1)
            val challengeResponse = MockResponse.Builder().code(403)
                .addHeader("Server", "cloudflare")
                .body("""<h1 id="challenge-error-title">Verify</h1>""")
                .build()
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.target == "/secondary") {
                        secondaryStarted.countDown()
                        check(releaseSecondary.await(10, TimeUnit.SECONDS))
                    }
                    return if (request.target == "/ok") MockResponse.Builder().code(200).build() else challengeResponse
                }
            }
            server.start()
            val manager = CloudflareChallengeManager(openVerificationPage = { _, _ -> true })
            val client = OkHttpClient.Builder().addInterceptor(CloudflareInterceptor(manager)).build()
            val challenges = Channel<CloudflareChallenge>(2)
            val collect = launch(start = CoroutineStart.UNDISPATCHED) {
                manager.challenges.collect { challenges.send(it) }
            }
            fun load(url: HttpUrl, extension: String? = "fixture.reader") = async(Dispatchers.IO) {
                val request = Request.Builder().url(url)
                    .tag(DesktopRequestingExtension::class.java, extension?.let(::DesktopRequestingExtension))
                    .build()
                runCatching { client.newCall(request).execute().use { it.code } }
            }
            val secondary = load(server.url("/secondary"))
            try {
                assertTrue(secondaryStarted.await(5, TimeUnit.SECONDS))
                val original = load(server.url("/catalog"))
                val challenge = withTimeout(5_000) { challenges.receive() }
                val controller = DesktopChallengeLoginController(manager, Locale.ENGLISH)
                assertTrue(controller.execute({ challenge }, challenge, DesktopChallengeHomeAction.OpenInApp).dismiss)
                assertInstanceOf(IOException::class.java, original.await().exceptionOrNull())

                releaseSecondary.countDown()
                withTimeout(5_000) {
                    select<Unit> {
                        challenges.onReceive {
                            manager.recover(it, ChallengeRecoveryIntent.Cancel)
                            throw AssertionError("A request already loading showed another verification prompt")
                        }
                        secondary.onAwait { assertInstanceOf(IOException::class.java, it.exceptionOrNull()) }
                    }
                }

                val fresh = load(server.url("/fresh"))
                val failure = withTimeout(5_000) {
                    select {
                        challenges.onReceive {
                            manager.recover(it, ChallengeRecoveryIntent.Cancel)
                            throw AssertionError("A new request to the opened site showed another verification prompt")
                        }
                        fresh.onAwait { checkNotNull(it.exceptionOrNull()) }
                    }
                }
                val error = assertInstanceOf(AppError.Challenge::class.java, failure.toSourceAppError())
                assertEquals(
                    "网站仍在阻止图源请求。可点击图源页面顶部的网页图标访问网站。",
                    desktopSourceErrorMessage(error, Locale.SIMPLIFIED_CHINESE),
                )

                assertEquals(200, load(server.url("/ok")).await().getOrThrow())
                val otherOwner = load(server.url("/other-owner"), extension = "fixture.other")
                val otherOwnerChallenge = withTimeout(5_000) { challenges.receive() }
                assertEquals("fixture.other", otherOwnerChallenge.requestingExtension)
                manager.recover(otherOwnerChallenge, ChallengeRecoveryIntent.Cancel)
                assertInstanceOf(IOException::class.java, otherOwner.await().exceptionOrNull())
                val untagged = load(server.url("/untagged"), extension = null)
                val untaggedChallenge = withTimeout(5_000) { challenges.receive() }
                assertNull(untaggedChallenge.requestingExtension)
                manager.recover(untaggedChallenge, ChallengeRecoveryIntent.Cancel)
                assertInstanceOf(IOException::class.java, untagged.await().exceptionOrNull())
                assertEquals(6, server.requestCount, "Each request must be sent exactly once")

                MockWebServer().use { otherServer ->
                    otherServer.start()
                    otherServer.enqueue(challengeResponse)
                    val otherOrigin = load(otherServer.url("/other-origin"))
                    val otherOriginChallenge = withTimeout(5_000) { challenges.receive() }
                    assertEquals(otherServer.url("/"), otherOriginChallenge.verificationSite)
                    manager.recover(otherOriginChallenge, ChallengeRecoveryIntent.Cancel)
                    assertInstanceOf(IOException::class.java, otherOrigin.await().exceptionOrNull())
                    assertEquals(1, otherServer.requestCount)
                }
            } finally {
                releaseSecondary.countDown()
                collect.cancel()
            }
        }
    }

    @Test
    fun `a challenged HTTP request releases without retry after the verification page opens`() = runTest {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(
                MockResponse.Builder().code(403)
                    .addHeader("Server", "cloudflare")
                    .body("""<h1 id="challenge-error-title">Verify</h1>""")
                    .build(),
            )
            val requested = server.url("/catalog?private=query")
            val opened = CompletableDeferred<String>()
            val manager = CloudflareChallengeManager(openVerificationPage = { challenge, external ->
                assertFalse(external)
                opened.complete(challenge.verificationSite.toString())
                true
            })
            val client = OkHttpClient.Builder().addInterceptor(CloudflareInterceptor(manager)).build()
            val emitted = async(start = CoroutineStart.UNDISPATCHED) { manager.challenges.first() }
            val response = async(Dispatchers.IO) {
                runCatching { client.newCall(Request.Builder().url(requested).build()).execute().use { it.code } }
            }
            val challenge = emitted.await()
            val controller = DesktopChallengeLoginController(manager, Locale.ENGLISH)
            assertEquals(requested.host, controller.uiState(challenge).targetHost)

            val result = controller.execute({ challenge }, challenge, DesktopChallengeHomeAction.OpenInApp)

            assertTrue(result.dismiss)
            assertEquals(
                SourceSessionMR.strings.desktop_challenge_verification_opened_internal.localized(Locale.ENGLISH),
                result.feedback,
            )
            assertEquals(server.url("/").toString(), opened.await())
            assertEquals(ChallengeRecoveryTerminal.BrowserOpened, challenge.terminal)
            val failure = checkNotNull(response.await().exceptionOrNull())
            assertInstanceOf(IOException::class.java, failure)
            assertInstanceOf(AppError.Challenge::class.java, failure.toSourceAppError())
            assertEquals(1, server.requestCount, "Opening a page must not replay the source request")
        }
    }

    @Test
    fun `failed opening can be retried in the app`() = runTest {
        val attempts = mutableListOf<Boolean>()
        val manager = CloudflareChallengeManager(openVerificationPage = { _, external ->
            attempts += external
            attempts.size == 2
        })
        val controller = DesktopChallengeLoginController(manager, Locale.ENGLISH)
        val challenge = manager.publish(request())

        val failed = controller.execute({ challenge }, challenge, DesktopChallengeHomeAction.OpenInApp)
        assertFalse(failed.dismiss)
        assertFalse(controller.uiState(challenge).opening)
        assertEquals(
            SourceSessionMR.strings.desktop_challenge_verification_open_failed.localized(Locale.ENGLISH),
            controller.uiState(challenge).feedback,
        )
        assertEquals(listOf(false), attempts)

        val retry = controller.execute({ challenge }, challenge, DesktopChallengeHomeAction.OpenInApp)
        assertTrue(retry.dismiss)
        assertEquals(
            SourceSessionMR.strings.desktop_challenge_verification_opened_internal.localized(Locale.ENGLISH),
            retry.feedback,
        )
        assertEquals(listOf(false, false), attempts)
    }

    @Test
    fun `dismiss cancels an opening and stale actions do not open another browser`() = runTest {
        val blocked = CompletableDeferred<Boolean>()
        val manager = CloudflareChallengeManager(openVerificationPage = { _, _ -> blocked.await() })
        val challenge = manager.publish(request())
        val controller = DesktopChallengeLoginController(manager)
        val opening = async { controller.execute({ challenge }, challenge, DesktopChallengeHomeAction.OpenInApp) }
        runCurrent()
        assertTrue(controller.uiState(challenge).opening)
        assertTrue(controller.execute({ challenge }, challenge, DesktopChallengeHomeAction.Dismiss).dismiss)
        assertEquals(ChallengeRecoveryState.Cancelled, challenge.state.value)
        assertTrue(opening.isCancelled)

        val fresh = manager.publish(request())
        val stale = controller.execute({ fresh }, challenge, DesktopChallengeHomeAction.OpenInApp)
        assertFalse(stale.dismiss)
        assertNull(stale.feedback)
        assertEquals(ChallengeRecoveryState.AwaitingUserAction, fresh.state.value)
    }

    @Test
    fun `timed out Home action offers pure close without dispatching another recovery`() = runTest {
        val manager = CloudflareChallengeManager()
        val controller = DesktopChallengeLoginController(manager)
        val challenge = manager.publish(request(timeoutMillis = 1))
        Thread.sleep(5)
        val timedOut = controller.execute({ challenge }, challenge, DesktopChallengeHomeAction.OpenInApp)
        assertEquals(ChallengeRecoveryState.TimedOut, challenge.state.value)
        assertFalse(timedOut.dismiss)
        assertTrue(controller.uiState(challenge).timedOut)

        val close = controller.execute({ challenge }, challenge, DesktopChallengeHomeAction.Dismiss)
        assertTrue(close.dismiss)
        assertNull(close.feedback)
        assertEquals(ChallengeRecoveryState.TimedOut, challenge.state.value)
    }

    @Test
    fun `challenge dialog shows the approved Chinese website prompt`() {
        val controller = DesktopChallengeLoginController(CloudflareChallengeManager(), Locale.ENGLISH)
        val state = controller.uiState(CloudflareChallenge(request()))
        assertEquals(
            "请在浏览器窗口中完成网站验证并继续浏览。验证仅在该窗口内生效。",
            MR.strings.desktop_challenge_description.localized(Locale.SIMPLIFIED_CHINESE),
        )
        assertEquals("打开网站", MR.strings.desktop_challenge_open_browser.localized(Locale.SIMPLIFIED_CHINESE))
        assertNull(state.feedback)
    }

    @OptIn(ExperimentalComposeUiApi::class)
    @Test
    fun `mounted verification dialog routes primary and cancel and disables opening twice`() = runBlocking {
        val controller = DesktopChallengeLoginController(CloudflareChallengeManager())
        val challenge = CloudflareChallenge(request())
        val state = mutableStateOf(controller.uiState(challenge))
        val actions = mutableListOf<DesktopChallengeHomeAction>()
        val scene = ImageComposeScene(640, 480, coroutineContext = coroutineContext) {}
        try {
            scene.setContent {
                MaterialTheme {
                    CloudflareBypassDialog(state.value) { action -> actions.add(action) }
                }
            }
            fun nodes() = scene.semanticsOwners.flatMap { it.rootSemanticsNode.flatten() }
            fun primary() = nodes().single {
                it.config.getOrElse(SemanticsProperties.TestTag) { "" } == "challenge-open-in-app"
            }
            scene.render()
            assertEquals(2, nodes().count { it.config.contains(SemanticsActions.OnClick) })
            val open = primary()
            assertFalse(open.config.contains(SemanticsProperties.Disabled))
            assertTrue(checkNotNull(open.config[SemanticsActions.OnClick].action).invoke())
            assertEquals(listOf(DesktopChallengeHomeAction.OpenInApp), actions)

            state.value = controller.uiState(challenge, ChallengeRecoveryState.Running(ChallengeRecoveryAction.Browser))
            scene.render()
            assertTrue(primary().config.contains(SemanticsProperties.Disabled))
            val cancel = nodes().single { node ->
                node.config.contains(SemanticsActions.OnClick) &&
                    node.config.getOrElse(SemanticsProperties.Text) { emptyList() }
                        .any { it.text == MR.strings.desktop_challenge_cancel.localized() }
            }
            assertFalse(cancel.config.contains(SemanticsProperties.Disabled))
            assertTrue(checkNotNull(cancel.config[SemanticsActions.OnClick].action).invoke())
            assertEquals(listOf(DesktopChallengeHomeAction.OpenInApp, DesktopChallengeHomeAction.Dismiss), actions)
        } finally {
            scene.close()
        }
    }

    private fun SemanticsNode.flatten(): List<SemanticsNode> = listOf(this) + children.flatMap { it.flatten() }

    @Test
    fun `base challenge resources resolve through MR`() {
        val resolved = listOf(
            MR.strings.desktop_challenge_title,
            MR.strings.desktop_challenge_open_browser,
            MR.strings.desktop_challenge_manual_cookie,
            MR.strings.desktop_challenge_manual_submit,
            MR.strings.desktop_challenge_solver_disabled,
            MR.strings.desktop_challenge_timed_out,
            MR.strings.desktop_challenge_recovered,
            MR.strings.desktop_settings_cloudflare_title,
            MR.strings.desktop_settings_cloudflare_description,
            MR.strings.desktop_settings_cloudflare_solver_title,
            MR.strings.desktop_settings_cloudflare_solver_url,
            MR.strings.desktop_settings_cloudflare_solver_explicit_only,
            MR.strings.desktop_settings_cloudflare_solver_url_required,
            MR.strings.desktop_settings_cloudflare_solver_url_invalid,
            MR.strings.desktop_settings_cloudflare_domain,
            MR.strings.desktop_settings_cloudflare_invalid_domain,
            MR.strings.desktop_settings_cloudflare_cookie_required,
            MR.strings.desktop_settings_cloudflare_domain_parse_failed,
            MR.strings.desktop_settings_cloudflare_cookie_imported,
            MR.strings.pref_clear_cookies,
            MR.strings.cookies_cleared,
            MR.strings.desktop_settings_clear_cookies_summary,
            MR.strings.desktop_settings_clear_cookies_warning,
            MR.strings.desktop_settings_clear_cookies_confirm,
            MR.strings.action_cancel,
        ).map { it.localized(Locale.ENGLISH) }
        assertTrue(resolved.all(String::isNotBlank))
    }

    @Test
    fun `advanced production section uses resource identity tokens and routes both preference callbacks`() = runTest {
        val preferences = DesktopAppPreferences(InMemoryPreferenceStore())
        var state = flareSolverrSettingsState(preferences)
        lateinit var renderedSwitch: FlareSolverrSwitchItem
        lateinit var renderedUrl: FlareSolverrUrlItem
        val tokens = mapOf(
            MR.strings.desktop_settings_cloudflare_title to "cloudflare-title",
            MR.strings.desktop_settings_cloudflare_description to "cloudflare-description",
            MR.strings.desktop_settings_cloudflare_solver_title to "solver-title",
            MR.strings.desktop_settings_cloudflare_solver_explicit_only to "solver-subtitle",
            MR.strings.desktop_settings_cloudflare_solver_url to "solver-url",
            MR.strings.desktop_settings_cloudflare_solver_url_required to "solver-required",
            MR.strings.desktop_settings_cloudflare_solver_url_invalid to "solver-invalid",
            MR.strings.desktop_settings_cloudflare_domain to "manual-domain",
            MR.strings.desktop_challenge_manual_cookie to "manual-cookie",
            MR.strings.desktop_settings_cloudflare_invalid_domain to "manual-invalid-domain",
            MR.strings.desktop_settings_cloudflare_cookie_required to "manual-cookie-required",
            MR.strings.desktop_settings_cloudflare_domain_parse_failed to "manual-domain-parse-failed",
            MR.strings.desktop_challenge_manual_submit to "manual-submit",
            MR.strings.pref_clear_cookies to "clear-title",
            MR.strings.desktop_settings_clear_cookies_summary to "clear-summary",
            MR.strings.cookies_cleared to "clear-feedback",
            MR.strings.desktop_settings_clear_cookies_warning to "clear-warning",
            MR.strings.desktop_settings_clear_cookies_confirm to "clear-confirm",
            MR.strings.action_cancel to "clear-cancel",
        )
        val text = { resource: dev.icerock.moko.resources.StringResource -> tokens.getValue(resource) }
        lateinit var copyTokens: List<String>
        val frameClock = BroadcastFrameClock()
        val recomposer = Recomposer(coroutineContext + frameClock)
        val composition = Composition(UnitTestApplier(), recomposer)
        val recomposerJob = launch(frameClock, start = CoroutineStart.UNDISPATCHED) {
            recomposer.runRecomposeAndApplyChanges()
        }
        suspend fun render(frame: Long) {
            composition.setContent {
                val section = flareSolverrSettingsSection(preferences, state, text) { state = it }
                copyTokens = section.copy.run {
                    listOf(
                        title, description, domainLabel, cookieLabel, invalidDomain, cookieRequired,
                        domainParseFailed, submit, clearTitle, clearSummary, clearedFeedback,
                        clearWarning, clearConfirm, cancel,
                    )
                }
                FlareSolverrSettingsSectionContent(
                    section = section,
                    renderSwitch = { renderedSwitch = it },
                    renderUrl = { renderedUrl = it },
                )
            }
            runCurrent()
            frameClock.sendFrame(frame)
            recomposer.awaitIdle()
        }
        render(0L)
        assertEquals(tokens.values.take(2) + tokens.values.drop(7), copyTokens)
        assertEquals("solver-title", renderedSwitch.title)
        assertEquals("solver-url", renderedUrl.label)
        renderedSwitch.onCheckedChange(true)
        render(1L)
        assertTrue(preferences.flareSolverrEnabled.get())
        assertEquals("solver-required", renderedUrl.error)
        renderedUrl.onValueChange("ftp://invalid")
        render(2L)
        assertEquals("solver-invalid", renderedUrl.error)
        renderedUrl.onValueChange("https://solver.example/base/")
        render(3L)
        assertNull(renderedUrl.error)
        assertTrue(preferences.flareSolverrRuntimeConfig() != null)
        renderedSwitch.onCheckedChange(false)
        render(4L)
        assertEquals("https://solver.example/base/", preferences.flareSolverrUrl.get())
        assertNull(preferences.flareSolverrRuntimeConfig())
        composition.dispose()
        recomposer.close()
        recomposerJob.cancelAndJoin()
    }

    @Test
    fun `manual cookie success feedback contains only the canonical domain`() {
        val feedback = cloudflareCookieImportedFeedback(
            "xn--fsqu00a.xn--0zwm56d",
            Locale.ENGLISH,
        )
        assertEquals("Cookie imported for xn--fsqu00a.xn--0zwm56d", feedback)
        assertFalse(feedback.contains("private"))
        assertFalse(feedback.contains("cookie-secret"))
    }

    @Test
    fun `advanced solver settings write real preferences and share runtime availability`() {
        val node = Preferences.userRoot().node("/mihon-test/${UUID.randomUUID()}")
        try {
            val preferences = DesktopAppPreferences(DesktopPreferenceStore(node), node)
            assertEquals(
                listOf(false, "", false, null),
                flareSolverrSettingsState(preferences).let {
                    listOf(it.enabled, it.url, it.solverAvailable, it.urlError)
                },
            )

            val missing = updateFlareSolverrEnabled(preferences, true)
            assertEquals(FlareSolverrUrlError.Required, missing.urlError)
            assertEquals(missing.solverAvailable, preferences.flareSolverrRuntimeConfig() != null)

            listOf("not a URL", "/relative", "ftp://solver.example", "http:///missing-host").forEach { url ->
                val invalid = updateFlareSolverrUrl(preferences, url)
                assertEquals(FlareSolverrUrlError.Invalid, invalid.urlError, url)
                assertEquals(invalid.solverAvailable, preferences.flareSolverrRuntimeConfig() != null, url)
            }

            val valid = updateFlareSolverrUrl(preferences, "HTTPS://solver.example/base/")
            assertNull(valid.urlError)
            assertTrue(valid.solverAvailable)
            assertEquals(valid.solverAvailable, preferences.flareSolverrRuntimeConfig() != null)
            val disabled = updateFlareSolverrEnabled(preferences, false)
            assertEquals("HTTPS://solver.example/base/", disabled.url)
            assertFalse(disabled.solverAvailable)
            assertNull(disabled.urlError)
            assertNull(preferences.flareSolverrRuntimeConfig())

            val reconstructed = DesktopAppPreferences(DesktopPreferenceStore(node), node)
            assertFalse(reconstructed.flareSolverrEnabled.get())
            assertEquals("HTTPS://solver.example/base/", reconstructed.flareSolverrUrl.get())
            val restored = updateFlareSolverrEnabled(reconstructed, true)
            assertTrue(restored.solverAvailable)
            assertEquals(restored.solverAvailable, reconstructed.flareSolverrRuntimeConfig() != null)
        } finally {
            node.removeNode()
        }
    }

    @Test
    fun `FlareSolverr preferences persist and resolve only enabled absolute http URLs dynamically`() {
        val node = Preferences.userRoot().node("/mihon-test/${UUID.randomUUID()}")
        try {
            val first = DesktopAppPreferences(DesktopPreferenceStore(node), node)
            assertEquals(listOf(false, "", null), listOf(first.flareSolverrEnabled.get(), first.flareSolverrUrl.get(), first.flareSolverrRuntimeConfig()))
            first.flareSolverrEnabled.set(true)
            listOf("", "not a url", "/relative", "ftp://solver.example", "http:///missing-host").forEach {
                first.flareSolverrUrl.set(it)
                assertNull(first.flareSolverrRuntimeConfig(), it)
            }
            first.flareSolverrUrl.set("HTTPS://solver.example/base/")
            val restored = DesktopAppPreferences(DesktopPreferenceStore(node), node)
            assertEquals(listOf(true, "https://solver.example/base/"), listOf(restored.flareSolverrEnabled.get(), restored.flareSolverrRuntimeConfig()?.baseUrl.toString()))
            restored.flareSolverrUrl.set("https://例子.测试/")
            assertEquals("https://xn--fsqu00a.xn--0zwm56d/", restored.flareSolverrRuntimeConfig()?.baseUrl.toString())
            restored.flareSolverrEnabled.set(false)
            assertNull(restored.flareSolverrRuntimeConfig())
        } finally {
            node.removeNode()
        }
    }

    @Test
    fun `dynamic solver provider is observed only by explicit solver intent and disabled invalid settings send no HTTP`() =
        runTest {
            MockWebServer().use { server ->
                server.start()
                val preferences = DesktopAppPreferences(InMemoryPreferenceStore())
                val providerCalls = AtomicInteger()
                val jar = DesktopCookieJar()
                val manager = CloudflareChallengeManager(
                    committer = DesktopAuthenticatedSessionCommitter(jar),
                    flareSolverrClientProvider = {
                        providerCalls.incrementAndGet()
                        preferences.flareSolverrRuntimeConfig()?.let {
                            FlareSolverrClient(it.baseUrl.toString(), OkHttpClient())
                        }
                    },
                )
                assertEquals(ChallengeRecoveryState.AwaitingUserAction, manager.recover(manager.publish(request()), ChallengeRecoveryIntent.Retry))
                manager.recover(
                    manager.publish(request()),
                    ChallengeRecoveryIntent.SubmitManualCookies(session("manual-secret")),
                )
                manager.recover(manager.publish(request()), ChallengeRecoveryIntent.OpenBrowser)
                assertEquals(listOf(0, 0), listOf(providerCalls.get(), server.requestCount))
                assertEquals(
                    ChallengeRecoveryState.RecoverableFailure(mihon.desktop.network.ChallengeRecoveryFailure.SolverUnavailable),
                    manager.recover(manager.publish(request()), ChallengeRecoveryIntent.UseFlareSolverr),
                )
                preferences.flareSolverrEnabled.set(true)
                preferences.flareSolverrUrl.set("ftp://invalid")
                manager.recover(manager.publish(request()), ChallengeRecoveryIntent.UseFlareSolverr)
                assertEquals(listOf(2, 0), listOf(providerCalls.get(), server.requestCount))
                server.enqueue(solvedResponse())
                preferences.flareSolverrUrl.set(server.url("/").toString())
                assertTrue(
                    manager.recover(manager.publish(request()), ChallengeRecoveryIntent.UseFlareSolverr) is
                        ChallengeRecoveryState.Recovered,
                )
                assertEquals(listOf(3, 1), listOf(providerCalls.get(), server.requestCount))
                assertEquals("solver-secret", jar.get(request().url).single().value)
            }
        }

    @Test
    fun `same URL challenges own separate opaque browser tickets and reject cross late or duplicate completion`() = runTest {
        val opened = AtomicInteger()
        val bridge = DesktopChallengeBrowserLoginBridge(
            browserOpener = DesktopBrowserOpener { _, _ -> opened.incrementAndGet(); true },
        )
        val jar = DesktopCookieJar()
        val manager = CloudflareChallengeManager(
            browserAdapterProvider = bridge::adapterFor,
            committer = DesktopAuthenticatedSessionCommitter(jar),
        )
        val first = manager.publish(request())
        val second = manager.publish(request())
        val firstRecovery = async { manager.recover(first, ChallengeRecoveryIntent.OpenBrowser) }
        val secondRecovery = async { manager.recover(second, ChallengeRecoveryIntent.OpenBrowser) }
        runCurrent()
        val unbound = CloudflareChallenge(request())
        assertFalse(bridge.complete(unbound, session("cross-secret")))
        assertTrue(bridge.complete(second, session("second-secret", "second")))
        assertTrue(bridge.complete(first, session("first-secret", "first")))
        assertTrue(firstRecovery.await() is ChallengeRecoveryState.Recovered)
        assertTrue(secondRecovery.await() is ChallengeRecoveryState.Recovered)
        assertEquals(2, opened.get())
        assertFalse(bridge.complete(first, session("late-secret")))
        assertFalse(bridge.complete(second, session("duplicate-secret")))
        assertEquals("DesktopChallengeBrowserLoginBridge(pending=0)", bridge.toString())
        assertFalse(first.state.value.toString().contains("first-secret"))
        assertFalse(second.state.value.toString().contains("second-secret"))
    }

    @Test
    fun `browser cancel and timeout remove pending challenge tickets before late completion`() = runTest {
        val bridge = DesktopChallengeBrowserLoginBridge(
            browserOpener = DesktopBrowserOpener { _, _ -> true },
        )
        val manager = CloudflareChallengeManager(
            browserAdapterProvider = bridge::adapterFor,
            committer = DesktopAuthenticatedSessionCommitter(DesktopCookieJar()),
        )
        val cancelled = manager.publish(request())
        val cancelRecovery = async { manager.recover(cancelled, ChallengeRecoveryIntent.OpenBrowser) }
        runCurrent()
        assertTrue(bridge.cancel(cancelled))
        assertEquals(ChallengeRecoveryState.Cancelled, cancelRecovery.await())
        assertFalse(bridge.complete(cancelled, session("late-cancel-secret")))
        assertEquals("DesktopChallengeBrowserLoginBridge(pending=0)", bridge.toString())
        val timedOut = manager.publish(request(timeoutMillis = 10_000))
        val timeoutRecovery = async { manager.recover(timedOut, ChallengeRecoveryIntent.OpenBrowser) }
        runCurrent()
        advanceTimeBy(10_001)
        runCurrent()
        assertEquals(ChallengeRecoveryState.TimedOut, timeoutRecovery.await())
        assertFalse(bridge.complete(timedOut, session("late-timeout-secret")))
        assertEquals("DesktopChallengeBrowserLoginBridge(pending=0)", bridge.toString())
    }

    private fun request(timeoutMillis: Long = 30_000) = SourceLoginRequest(
        url = "https://reader.example.com/chapter".toHttpUrl(),
        requiredCookieNames = setOf("cf_clearance"),
        timeoutMillis = timeoutMillis,
    )

    private fun session(value: String, name: String = "cf_clearance") = AuthenticatedSession(
        listOf(
            AuthenticatedCookie(name, value, "reader.example.com", true, "/", null, true, true),
            AuthenticatedCookie("cf_clearance", value, "reader.example.com", true, "/", null, true, true),
        ).distinctBy { it.name },
    )

    private fun solvedResponse() = MockResponse(
        body = """{"status":"ok","solution":{"userAgent":"solver-agent","cookies":[{"name":"cf_clearance","value":"solver-secret","domain":"reader.example.com","secure":true}]}}""",
    )

    private class UnitTestApplier : AbstractApplier<Unit>(Unit) {
        override fun insertBottomUp(index: Int, instance: Unit) = Unit
        override fun insertTopDown(index: Int, instance: Unit) = Unit
        override fun move(from: Int, to: Int, count: Int) = Unit
        override fun onClear() = Unit
        override fun remove(index: Int, count: Int) = Unit
    }
}
