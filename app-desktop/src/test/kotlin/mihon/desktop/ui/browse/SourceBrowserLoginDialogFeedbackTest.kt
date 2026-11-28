package mihon.desktop.ui.browse

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tachiyomi.domain.source.service.BrowserFailureReason
import tachiyomi.domain.source.service.SourceLoginState
import tachiyomi.i18n.session.SourceSessionMR

@OptIn(ExperimentalComposeUiApi::class)
class SourceBrowserLoginDialogFeedbackTest {
    @Test
    fun `actual login dialog shows safe native network and runtime rejection feedback`() = runBlocking {
        val actions = DesktopSourceLoginUiActions({ _, _ -> false }, { true })
        val attempt = DesktopSourceLoginAttempt()
        val opened = actions.open(attempt, "https://example.com/")
        val copy = desktopSourceLoginCopy { it.localized() }
        for ((reason, expected) in listOf(
            BrowserFailureReason.NetworkContextUnsupported to
                SourceSessionMR.strings.desktop_source_browser_network_unsupported.localized(),
            BrowserFailureReason.RuntimeMissing to SourceSessionMR.strings.desktop_source_browser_runtime_missing.localized(),
        )) {
            val rejected = requireNotNull(actions.complete(opened, attempt, SourceLoginState.BrowserRejected(reason)))
            val scene = ImageComposeScene(800, 600, coroutineContext = coroutineContext) {}
            try {
                scene.setContent {
                    MaterialTheme {
                        SourceLoginDialogHost(rejected, { rejected }, copy, actions, {})
                    }
                }
                scene.render()
                val nodes = scene.semanticsOwners.flatMap { flatten(it.rootSemanticsNode) }
                val text = nodes.flatMap {
                    if (it.config.contains(
                            SemanticsProperties.Text,
                        )
                    ) {
                        it.config[SemanticsProperties.Text]
                    } else {
                        emptyList()
                    }
                }.joinToString { it.text }
                assertTrue(
                    text.contains(expected),
                    "The production dialog must expose the specific safe native failure",
                )
                assertFalse(text.contains("Source browser unavailable"))
            } finally {
                scene.close()
            }
        }
    }

    private fun flatten(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::flatten)
}
