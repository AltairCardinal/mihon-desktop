package mihon.desktop.network

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import eu.kanade.tachiyomi.network.CookieScope
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import mihon.desktop.DesktopUiDependencies
import mihon.desktop.LocalDesktopUiDependencies
import mihon.desktop.di.inMemoryDesktopPreferenceStore
import mihon.desktop.platform.browser.DesktopSourceBrowserClearConfirmation
import mihon.desktop.platform.browser.DesktopSourceBrowserController
import mihon.desktop.platform.browser.DesktopSourceBrowserFailure
import mihon.desktop.platform.browser.DesktopSourceBrowserRelatedSource
import mihon.desktop.platform.browser.DesktopSourceBrowserSession
import mihon.desktop.settings.DesktopAppPreferences
import mihon.desktop.ui.browser.SourceBrowserWindowBody
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tachiyomi.i18n.session.SourceSessionMR

@OptIn(ExperimentalComposeUiApi::class)
class SourceBrowserClearControlsTest {
    @Test
    fun `window root receives the same shortcut handler before a toolbar has focus`() = runBlocking {
        val fixture = Fixture()
        fixture.phase.value = DesktopSourceBrowserSession.State(DesktopSourceBrowserSession.Phase.Opening)
        var bound: ((androidx.compose.ui.input.key.KeyEvent) -> Boolean)? = null
        fixture.scene(coroutineContext) { bound = it }.useScene { scene ->
            fixture.render(scene)
            assertTrue(
                checkNotNull(bound) { "Production content must bind its shortcut handler to the owning Window" }(
                    key(KeyEventType.KeyDown, Key.Escape, false),
                ),
            )
            verify(exactly = 1) { fixture.session.returnToApp() }
        }
    }

    @Test
    fun `compensated clear failure can close without clearing a later login`() = runBlocking {
        val fixture = Fixture()
        coEvery { fixture.controller.confirmClear(fixture.confirmation) } answers {
            fixture.phase.value = DesktopSourceBrowserSession.State(DesktopSourceBrowserSession.Phase.Closed)
            fixture.feedback.value = DesktopSourceBrowserFailure.CommitFailed
            fixture.canDismiss.value = true
            Result.failure(IllegalStateException("controlled failed clear"))
        }
        every { fixture.controller.dismissClearFailure(fixture.session) } returns true
        fixture.scene(coroutineContext).useScene { scene ->
            fixture.render(scene)
            fixture.click(scene, "source-browser-clear")
            fixture.await(scene) { fixture.tag(scene, "source-browser-clear-confirm") != null }
            fixture.click(scene, "source-browser-clear-confirm")
            fixture.await(scene) { fixture.canDismiss.value }
            fixture.render(scene)
            fixture.click(scene, "source-browser-clear-dismiss-failure")
            verify(exactly = 1) { fixture.controller.dismissClearFailure(fixture.session) }
            verify(exactly = 0) { fixture.controller.retry() }
            coVerify(exactly = 1) { fixture.controller.confirmClear(fixture.confirmation) }
        }
    }

    @Test
    fun `confirmation fixes the scope cancels without deletion and confirms only once`() = runBlocking {
        val fixture = Fixture()
        fixture.scene(coroutineContext).useScene { scene ->
            fixture.render(scene)
            fixture.click(scene, "source-browser-clear")
            fixture.await(scene) { fixture.tag(scene, "source-browser-clear-confirm") != null }
            val text = fixture.nodes(scene).flatMap {
                it.config.getOrElse(SemanticsProperties.Text) { emptyList() }
            }.joinToString { it.text }
            assertTrue(text.contains("reader.example.org"))
            assertTrue(text.contains("Shared source"))
            coVerify(exactly = 0) { fixture.controller.confirmClear(any()) }
            fixture.click(scene, "source-browser-clear-dismiss")
            fixture.render(scene)
            assertFalse(fixture.tag(scene, "source-browser-clear-confirm") != null)
            coVerify(exactly = 0) { fixture.controller.confirmClear(any()) }
            fixture.click(scene, "source-browser-clear")
            fixture.await(scene) { fixture.tag(scene, "source-browser-clear-confirm") != null }
            val confirm =
                checkNotNull(
                    checkNotNull(
                        fixture.tag(scene, "source-browser-clear-confirm"),
                    ).config[SemanticsActions.OnClick].action,
                )
            confirm.invoke()
            confirm.invoke()
            fixture.await(scene) { fixture.confirmations == 1 }
            assertEquals(1, fixture.confirmations)
            coVerify(exactly = 2) { fixture.controller.prepareClear(fixture.session) }
            coVerify(exactly = 1) { fixture.controller.confirmClear(fixture.confirmation) }
            verify(exactly = 0) { fixture.session.returnToApp() }
        }
    }

    @Test
    fun `toolbar Alt Left consumes one press and a clear in progress disables navigation`() = runBlocking {
        val fixture = Fixture()
        fixture.scene(coroutineContext).useScene { scene ->
            fixture.render(scene)
            val back = checkNotNull(fixture.tag(scene, "source-browser-back"))
            checkNotNull(back.config[SemanticsActions.RequestFocus].action).invoke()
            fixture.render(scene)
            scene.sendKeyEvent(key(KeyEventType.KeyDown))
            scene.sendKeyEvent(key(KeyEventType.KeyDown))
            scene.sendKeyEvent(key(KeyEventType.KeyUp))
            fixture.render(scene)
            verify(exactly = 1) { fixture.session.backOrReturn() }
            fixture.clearing.value = true
            fixture.render(scene)
            for (tag in listOf(
                "source-browser-back",
                "source-browser-return",
                "source-browser-clear",
                "source-browser-cancel",
            )) {
                assertTrue(checkNotNull(fixture.tag(scene, tag)).config.contains(SemanticsProperties.Disabled), tag)
            }
            scene.sendKeyEvent(key(KeyEventType.KeyDown))
            scene.sendKeyEvent(key(KeyEventType.KeyUp))
            fixture.render(scene)
            verify(exactly = 1) { fixture.session.backOrReturn() }
            verify(exactly = 0) { fixture.session.returnToApp() }
        }
    }

    @Test
    fun `verification status replaces the guide and disappears when the cookie is no longer present`() = runBlocking {
        val fixture = Fixture()
        val guide = SourceSessionMR.strings.desktop_challenge_verification_return_to_source.localized()
        val received = SourceSessionMR.strings.desktop_challenge_verification_cookie_present.localized()
        fixture.scene(coroutineContext, showVerificationGuide = true).useScene { scene ->
            fun text() = fixture.nodes(scene).flatMap {
                it.config.getOrElse(SemanticsProperties.Text) { emptyList() }
            }.map { it.text }
            fixture.render(scene)
            assertTrue(guide in text())
            assertFalse(received in text())

            fixture.phase.value = fixture.phase.value.copy(verificationCookiesPresent = true)
            fixture.await(scene) { received in text() }
            assertFalse(guide in text())

            fixture.phase.value = fixture.phase.value.copy(verificationCookiesPresent = false)
            fixture.await(scene) { guide in text() }
            assertFalse(received in text())
        }
    }

    private class Fixture {
        val phase = MutableStateFlow(DesktopSourceBrowserSession.State(DesktopSourceBrowserSession.Phase.Ready))
        val clearing = MutableStateFlow(false)
        val canDismiss = MutableStateFlow(false)
        val feedback = MutableStateFlow<DesktopSourceBrowserFailure?>(null)
        val session = mockk<DesktopSourceBrowserSession>(relaxed = true) {
            every { state } returns phase
            every { displayHost } returns "reader.example.org"
        }
        val confirmation = DesktopSourceBrowserClearConfirmation(
            "reader.example.org",
            setOf("reader.example.org"),
            listOf(DesktopSourceBrowserRelatedSource(7, "Shared source")),
            Any(),
            CookieScope("scope", setOf("reader.example.org")),
            1,
            "epoch",
            DesktopSourceBrowserSession.Phase.Ready,
        )
        var confirmations = 0
        val controller = mockk<DesktopSourceBrowserController>(relaxed = true) {
            every { this@mockk.feedback } returns this@Fixture.feedback
            every { this@mockk.clearing } returns this@Fixture.clearing
            every { clearCanDismiss } returns this@Fixture.canDismiss
            coEvery { prepareClear(session) } returns Result.success(confirmation)
            coEvery { confirmClear(confirmation) } answers {
                confirmations++
                Result.success(Unit)
            }
        }
        private val dependencies = mockk<DesktopUiDependencies>(relaxed = true) {
            every { appPreferences } returns DesktopAppPreferences(inMemoryDesktopPreferenceStore())
        }
        fun scene(
            context: kotlin.coroutines.CoroutineContext,
            showVerificationGuide: Boolean = false,
            bind: ((androidx.compose.ui.input.key.KeyEvent) -> Boolean) -> Unit = {},
        ) = ImageComposeScene(960, 720, coroutineContext = context) {
            CompositionLocalProvider(LocalDesktopUiDependencies provides dependencies) {
                SourceBrowserWindowBody(
                    session,
                    controller,
                    bindShortcuts = bind,
                    showVerificationGuide = showVerificationGuide,
                    page = {},
                )
            }
        }
        suspend fun render(scene: ImageComposeScene) {
            scene.render()
            yield()
        }
        suspend fun await(scene: ImageComposeScene, condition: () -> Boolean) = withTimeout(5_000) {
            while (!condition()) render(scene)
        }
        fun nodes(scene: ImageComposeScene): List<SemanticsNode> {
            fun flatten(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::flatten)
            return scene.semanticsOwners.flatMap { flatten(it.rootSemanticsNode) }
        }
        fun tag(scene: ImageComposeScene, tag: String) = nodes(scene).firstOrNull {
            it.config.getOrElse(SemanticsProperties.TestTag) { "" } == tag
        }
        fun click(scene: ImageComposeScene, tag: String) {
            val node = checkNotNull(tag(scene, tag)) { "Missing production control $tag" }
            assertTrue(checkNotNull(node.config[SemanticsActions.OnClick].action).invoke())
        }
    }

    private fun key(
        type: KeyEventType,
        key: Key = Key.DirectionLeft,
        alt: Boolean = true,
    ): androidx.compose.ui.input.key.KeyEvent {
        val events = Class.forName("androidx.compose.ui.input.key.KeyEvent_desktopKt")
        val kind = Class.forName("androidx.compose.ui.input.key.KeyEventType")
            .getMethod(if (type == KeyEventType.KeyDown) "access\$getKeyDown\$cp" else "access\$getKeyUp\$cp")
            .invoke(null)
        val factory = events.declaredMethods.single {
            it.name.startsWith("KeyEvent-") && !it.name.endsWith("\$default")
        }
        return androidx.compose.ui.input.key.KeyEvent(
            factory.invoke(null, key.keyCode, kind, 0, false, false, alt, false, null),
        )
    }
}

private suspend fun ImageComposeScene.useScene(block: suspend (ImageComposeScene) -> Unit) {
    try {
        block(this)
    } finally {
        close()
    }
}
