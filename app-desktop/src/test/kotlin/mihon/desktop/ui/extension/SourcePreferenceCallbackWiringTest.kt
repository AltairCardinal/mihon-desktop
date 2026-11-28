package mihon.desktop.ui.extension

import android.content.Context
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.AnnotatedString
import androidx.preference.CheckBoxPreference
import androidx.preference.EditTextPreference
import androidx.preference.ListPreference
import androidx.preference.MultiSelectListPreference
import androidx.preference.Preference
import androidx.preference.SwitchPreferenceCompat
import cafe.adriel.voyager.navigator.CurrentScreen
import cafe.adriel.voyager.navigator.Navigator
import eu.kanade.tachiyomi.source.ConfigurableSource
import eu.kanade.tachiyomi.source.Source
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import mihon.desktop.DesktopUiDependencies
import mihon.desktop.LocalDesktopUiDependencies
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.DesktopPreferenceStore
import java.awt.EventQueue
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.prefs.Preferences
import tachiyomi.i18n.session.SourceSessionMR

@OptIn(ExperimentalComposeUiApi::class)
class SourcePreferenceCallbackWiringTest {
    @Test
    fun `Android click invokes original HTTP and refreshes metadata`() = runBlocking<Unit> {
        val server = MockWebServer()
        server.enqueue(MockResponse.Builder().body("accepted").build())
        server.start()
        val calls = AtomicInteger()
        val semanticThread = Thread.currentThread().id
        val source = LegacySource(newId()) { screen ->
            screen.addPreference(
                Preference(screen.context).apply {
                    key = "action"
                    title = "Request authentication"
                    setOnPreferenceClickListener { original ->
                        calls.incrementAndGet()
                        assertFalse(EventQueue.isDispatchThread())
                        assertNotEquals(
                            semanticThread,
                            Thread.currentThread().id,
                            "callback must leave the semantic event thread",
                        )
                        OkHttpClient().newCall(Request.Builder().url(server.url("/login")).build()).execute().use {
                            assertEquals(200, it.code)
                        }
                        original.summary = "Authentication requested"
                        false
                    }
                },
            )
            screen.addPreference(
                CustomAndroidDialogPreference(screen.context).apply {
                    key = "custom_android_dialog"
                    title = "Custom Android dialog"
                },
            )
        }
        try {
            withScene(source) { scene ->
                click(scene, "Request authentication")
                await(scene, "HTTPFalse metadata") { calls.get() == 1 && text(scene, "Authentication requested") }
                assertEquals(1, server.requestCount)
                assertEquals("/login", server.takeRequest(2, TimeUnit.SECONDS)?.url?.encodedPath)
                click(scene, "Custom Android dialog")
                await(scene, "UnknownDialog Unavailable", diagnostic = {
                    val feedback = listOf(
                        SourceSessionMR.strings.desktop_source_preferences_action_unavailable.localized(),
                        SourceSessionMR.strings.desktop_source_preferences_action_failed.localized(),
                        SourceSessionMR.strings.desktop_source_preferences_action_busy.localized(),
                    ).filter { text(scene, it) }
                    "calls=${calls.get()}, http=${server.requestCount}, safeFeedback=$feedback"
                }) {
                    text(scene, SourceSessionMR.strings.desktop_source_preferences_action_unavailable.localized())
                }
                assertEquals(1, calls.get(), "unsupported Android UI must not redispatch the original listener")
                assertEquals(1, server.requestCount)
                assertTrue(
                    text(scene, "Authentication requested"),
                    "a false click result must retain its real side effects",
                )
            }
        } finally {
            server.close()
            clean(source)
        }
    }

    @Test
    fun `checkbox list and multiselect execute original bindings and cancel discards draft`() = runBlocking<Unit> {
        val calls = AtomicInteger()
        val source = LegacySource(newId()) { screen ->
            screen.addPreference(
                CheckBoxPreference(screen.context).apply {
                    key = "checkbox"
                    title = "Checkbox action"
                    setDefaultValue(true)
                    setOnPreferenceChangeListener { original, _ ->
                        calls.incrementAndGet()
                        original.summary = "Checkbox action ran"
                        false
                    }
                },
            )
            screen.addPreference(
                ListPreference(screen.context).apply {
                    key = "list"
                    title = "Language list"
                    entries = arrayOf("A list", "B list")
                    entryValues = arrayOf("a", "b")
                    setOnPreferenceChangeListener { _, _ ->
                        calls.incrementAndGet()
                        true
                    }
                },
            )
            screen.addPreference(
                MultiSelectListPreference(screen.context).apply {
                    key = "many"
                    title = "Multiple languages"
                    entries = arrayOf("A many", "B many")
                    entryValues = arrayOf("a", "b")
                    setOnPreferenceChangeListener { _, _ ->
                        calls.incrementAndGet()
                        true
                    }
                },
            )
        }
        val store = Context().getSharedPreferences("source_${source.id}", 0)
        val coreStore = DesktopPreferenceStore(Preferences.userRoot().node("/mihon/source_${source.id}"))
        store.edit().putString("list", "a").commit()
        coreStore.getStringSet("many").set(setOf("a"))
        assertEquals(setOf("a"), store.getStringSet("many", null))
        try {
            withScene(source) { scene ->
                await(scene) { clickable(scene, "Checkbox action").isNotEmpty() }
                assertEquals(
                    ToggleableState.On,
                    nodes(scene).single { it.config.contains(SemanticsProperties.ToggleableState) }
                        .config[SemanticsProperties.ToggleableState],
                    "only the explicit Android default should be displayed for an absent value",
                )
                click(scene, "Checkbox action")
                await(scene, "checkbox original callback summary") { text(scene, "Checkbox action ran") }
                assertFalse(store.getBoolean("checkbox", false))
                click(scene, "Language list")
                click(scene, "B list")
                await(scene, "list original callback persistence") { store.getString("list", null) == "b" }
                click(scene, "Multiple languages")
                click(scene, "B many")
                click(scene, "Cancel", last = true)
                assertEquals(setOf("a"), store.getStringSet("many", null))
                assertEquals(2, calls.get())
                click(scene, "Multiple languages")
                click(scene, "OK", last = true)
                await(scene, "multi unchanged confirmation original callback") { calls.get() == 3 }
                assertEquals(setOf("a"), store.getStringSet("many", null), "cancel must not retain draft")
                click(scene, "Multiple languages")
                click(scene, "B many")
                click(scene, "OK", last = true)
                await(scene, "multi changed confirmation original callback") { calls.get() >= 4 }
                assertEquals(4, calls.get())
                await(scene, "multi changed confirmation persistence") {
                    store.getStringSet("many", null) ==
                        setOf("a", "b")
                }
                assertEquals(setOf("a", "b"), store.getStringSet("many", null))
                assertEquals(
                    setOf("a", "b"),
                    coreStore.getStringSet("many").get(),
                    "core and original callbacks must share one set encoding",
                )
            }
        } finally {
            clean(source)
        }
    }

    @Test
    fun `setup failure renders safe feedback without original secret`() = runBlocking<Unit> {
        val secret = "setup-secret-${UUID.randomUUID()}"
        val renderThread = Thread.currentThread().id
        val setupThread = java.util.concurrent.atomic.AtomicLong(-1)
        val source = LegacySource(newId()) {
            setupThread.set(Thread.currentThread().id)
            throw IllegalStateException(secret)
        }
        try {
            withScene(source) { scene ->
                await(scene) {
                    text(scene, tachiyomi.i18n.MR.strings.desktop_source_preferences_setup_failed.localized()) ||
                        nodes(scene).any { it.config.toString().contains(secret) }
                }
                assertFalse(nodes(scene).any { it.config.toString().contains(secret) })
                assertTrue(text(scene, tachiyomi.i18n.MR.strings.desktop_source_preferences_setup_failed.localized()))
                assertNotEquals(renderThread, setupThread.get(), "setup callback must leave the render thread")
            }
        } finally {
            clean(source)
        }
    }

    @Test
    fun `clearing another token refreshes metadata without restoring credentials`() = runBlocking<Unit> {
        val calls = AtomicInteger()
        val oldToken = "token-before-clear-${UUID.randomUUID()}"
        val source = LegacySource(newId()) { screen ->
            val token = EditTextPreference(screen.context).apply {
                key = "token"
                title = "Stored token"
                setDefaultValue("")
            }
            screen.addPreference(token)
            screen.addPreference(
                Preference(screen.context).apply {
                    key = "clear_token"
                    title = "Clear extension token"
                    setOnPreferenceClickListener { original ->
                        calls.incrementAndGet()
                        original.getSharedPreferences()!!.edit().remove("token").commit()
                        token.summary = "Credential removed"
                        true
                    }
                },
            )
        }
        val store = Context().getSharedPreferences("source_${source.id}", 0)
        store.edit().putString("token", oldToken).commit()
        try {
            withScene(source) { scene ->
                await(scene) { text(scene, oldToken) }
                click(scene, "Clear extension token")
                await(scene) { text(scene, "Credential removed") }
                assertEquals(null, store.getString("token", null))
                assertFalse(text(scene, oldToken))
                click(scene, "Stored token")
                val input = nodes(scene).single { it.config.contains(SemanticsActions.SetText) }
                assertEquals("", input.config[SemanticsProperties.EditableText].text)
                click(scene, "OK", last = true)
                await(scene) { nodes(scene).none { it.config.contains(SemanticsActions.SetText) } }
                assertTrue(
                    store.getString("token", null).isNullOrEmpty(),
                    "confirming empty text must never restore the old credential",
                )
                assertEquals(1, calls.get())
            }
        } finally {
            clean(source)
        }
    }

    @Test
    fun `original veto and self written values keep the source namespace`() = runBlocking<Unit> {
        val calls = AtomicInteger()
        val sourceId = newId()
        val tokenKey = "token_$sourceId"
        val source = LegacySource(sourceId) { screen ->
            screen.addPreference(
                SwitchPreferenceCompat(screen.context).apply {
                    key = "enabled"
                    title = "Authenticate switch"
                    setOnPreferenceChangeListener { original, _ ->
                        calls.incrementAndGet()
                        original.getSharedPreferences()!!.edit().putString(tokenKey, "saved-by-listener").commit()
                        original.summary = "Token retained"
                        false
                    }
                },
            )
            screen.addPreference(
                EditTextPreference(screen.context).apply {
                    key = "endpoint"
                    title = "Endpoint"
                    setOnPreferenceChangeListener { original, value ->
                        calls.incrementAndGet()
                        if (value == "reject") {
                            false
                        } else {
                            original.getSharedPreferences()!!.edit().putString("endpoint", "canonical").commit()
                            original.summary = "Canonical endpoint"
                            true
                        }
                    }
                },
            )
        }
        val store = Context().getSharedPreferences("source_${source.id}", 0)
        store.edit().clear().putString("endpoint", "old").commit()
        try {
            withScene(source) { scene ->
                click(scene, "Authenticate switch")
                await(scene) { text(scene, "Token retained") }
                assertFalse(store.getBoolean("enabled", false))
                assertEquals("saved-by-listener", store.getString(tokenKey, null))
                click(scene, "Endpoint")
                replace(scene, "reject")
                click(scene, "OK", last = true)
                await(scene) { calls.get() == 2 }
                assertEquals("old", store.getString("endpoint", null))
                // A veto can retain the dialog. Reuse it if still open.
                if (nodes(scene).none { it.config.contains(SemanticsActions.SetText) }) click(scene, "Endpoint")
                replace(scene, "accept")
                click(scene, "OK", last = true)
                await(scene) { text(scene, "Canonical endpoint") }
                assertEquals(
                    "canonical",
                    store.getString("endpoint", null),
                    "host must not overwrite callback-owned value",
                )
                assertEquals(3, calls.get())
                if (Preferences.userRoot().nodeExists("/mihon/source_prefs")) {
                    assertEquals(null, Preferences.userRoot().node("/mihon/source_prefs").get(tokenKey, null))
                }
            }
        } finally {
            clean(source)
        }
    }

    @Test
    fun `replaced source cannot invoke stale original preference callback`() = runBlocking<Unit> {
        val calls = AtomicInteger()
        val source = LegacySource(newId()) { screen ->
            screen.addPreference(
                SwitchPreferenceCompat(screen.context).apply {
                    key = "stale"
                    title = "Old source action"
                    setOnPreferenceChangeListener { _, _ ->
                        calls.incrementAndGet()
                        true
                    }
                },
            )
        }
        var current: Source = source
        try {
            withScene(source, current = { current }) { scene ->
                await(scene) { clickable(scene, "Old source action").isNotEmpty() }
                current = LegacySource(source.id) {}
                click(scene, "Old source action")
                repeat(10) {
                    scene.render()
                    delay(10)
                }
                assertEquals(0, calls.get())
                assertFalse(Context().getSharedPreferences("source_${source.id}", 0).getBoolean("stale", false))
            }
        } finally {
            clean(source)
        }
    }

    @Test
    fun `password binding masks input and cancellation invokes no original listener`() = runBlocking<Unit> {
        val calls = AtomicInteger()
        val secret = "fixture-secret-${UUID.randomUUID()}"
        val source = LegacySource(newId()) { screen ->
            screen.addPreference(
                EditTextPreference(screen.context).apply {
                    key = "password"
                    title = "Account password"
                    setOnBindEditTextListener { it.inputType = 0x81 }
                    setOnPreferenceChangeListener { _, _ ->
                        calls.incrementAndGet()
                        true
                    }
                },
            )
        }
        val store = Context().getSharedPreferences("source_${source.id}", 0)
        store.edit().putString("password", secret).commit()
        try {
            withScene(source) { scene ->
                await(scene) { clickable(scene, "Account password").isNotEmpty() }
                assertFalse(text(scene, secret), "password must not be the row summary")
                click(scene, "Account password")
                assertTrue(
                    nodes(scene).any {
                        it.config.contains(SemanticsProperties.Password)
                    },
                    "password input must be masked",
                )
                replace(scene, "draft")
                click(scene, "Cancel", last = true)
                assertEquals(secret, store.getString("password", null))
                assertEquals(0, calls.get())
            }
        } finally {
            clean(source)
        }
    }

    @Test
    fun `callback exception is isolated and never renders original secret message`() = runBlocking<Unit> {
        val calls = AtomicInteger()
        val secret = "exception-secret-${UUID.randomUUID()}"
        val source = LegacySource(newId()) { screen ->
            screen.addPreference(
                SwitchPreferenceCompat(screen.context).apply {
                    key = "failure"
                    title = "Failing action"
                    setOnPreferenceChangeListener { _, _ ->
                        calls.incrementAndGet()
                        throw IllegalStateException(secret)
                    }
                },
            )
        }
        try {
            withScene(source) { scene ->
                click(scene, "Failing action")
                await(scene) {
                    text(scene, SourceSessionMR.strings.desktop_source_preferences_action_failed.localized())
                }
                assertEquals(1, calls.get())
                assertFalse(nodes(scene).any { it.config.toString().contains(secret) })
                assertFalse(Context().getSharedPreferences("source_${source.id}", 0).getBoolean("failure", false))
            }
        } finally {
            clean(source)
        }
    }

    @Test
    fun `busy dispatch rejects duplicates and replaced sources cannot write`() = runBlocking<Unit> {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = AtomicInteger()
        val source = LegacySource(newId()) { screen ->
            screen.addPreference(
                SwitchPreferenceCompat(screen.context).apply {
                    key = "slow"
                    title = "Slow action"
                    setOnPreferenceChangeListener { _, _ ->
                        calls.incrementAndGet()
                        entered.countDown()
                        assertTrue(release.await(3, TimeUnit.SECONDS), "bounded callback release")
                        true
                    }
                },
            )
        }
        var current: Source = source
        try {
            withScene(source, current = { current }) { scene ->
                await(scene) { clickable(scene, "Slow action").isNotEmpty() }
                val originalClick = nodes(scene).first {
                    it.config.contains(SemanticsActions.OnClick) && it.config.contains(SemanticsProperties.Text) &&
                        it.config[SemanticsProperties.Text].any { text -> text.text == "Slow action" }
                }.config[SemanticsActions.OnClick].action!!
                assertTrue(originalClick.invoke())
                await(scene) { entered.count == 0L }
                originalClick.invoke()
                scene.render()
                assertEquals(1, calls.get())
                assertTrue(text(scene, SourceSessionMR.strings.desktop_source_preferences_action_busy.localized()))
                current = LegacySource(source.id) {}
                release.countDown()
                await(scene) {
                    text(scene, SourceSessionMR.strings.desktop_source_preferences_action_unavailable.localized())
                }
                assertFalse(Context().getSharedPreferences("source_${source.id}", 0).getBoolean("slow", false))
            }
        } finally {
            release.countDown()
            clean(source)
        }
    }

    private suspend fun withScene(
        source: LegacySource,
        current: () -> Source = { source },
        action: suspend (ImageComposeScene) -> Unit,
    ) {
        val dependencies = mockk<DesktopUiDependencies>(relaxed = true)
        every { dependencies.sourceManager.get(source.id) } answers { current() }
        val scene = ImageComposeScene(720, 640, coroutineContext = currentCoroutineContext())
        try {
            scene.setContent {
                CompositionLocalProvider(LocalDesktopUiDependencies provides dependencies) {
                    Navigator(SourcePreferencesScreen(source.id, source.name)) { CurrentScreen() }
                }
            }
            scene.render()
            action(scene)
        } finally {
            scene.close()
        }
    }

    private suspend fun await(
        scene: ImageComposeScene,
        label: String = "original callback result must be rendered",
        diagnostic: () -> String = { "" },
        condition: () -> Boolean,
    ) {
        repeat(200) {
            scene.render()
            if (condition()) return
            delay(10)
        }
        assertTrue(condition(), "$label ${diagnostic()}")
    }

    private fun text(scene: ImageComposeScene, value: String) = nodes(scene).any {
        it.config.contains(SemanticsProperties.Text) &&
            it.config[SemanticsProperties.Text].any { text -> text.text == value }
    }

    private fun clickable(scene: ImageComposeScene, label: String): List<SemanticsNode> = nodes(scene).filter {
        it.config.contains(SemanticsActions.OnClick) &&
            !it.config.contains(SemanticsProperties.Disabled) &&
            it.config.contains(SemanticsProperties.Text) &&
            it.config[SemanticsProperties.Text].any { text -> text.text == label }
    }

    private suspend fun click(scene: ImageComposeScene, label: String, last: Boolean = false) {
        await(scene, "clickable preference: $label") { clickable(scene, label).isNotEmpty() }
        val candidates = clickable(scene, label)
        assertTrue(candidates.isNotEmpty(), "missing clickable preference: $label")
        val node = if (last) candidates.last() else candidates.first()
        assertTrue(requireNotNull(node.config[SemanticsActions.OnClick].action).invoke())
        scene.render()
    }

    private fun replace(scene: ImageComposeScene, value: String) {
        val node = nodes(scene).single { it.config.contains(SemanticsActions.SetText) }
        assertTrue(requireNotNull(node.config[SemanticsActions.SetText].action).invoke(AnnotatedString(value)))
        scene.render()
    }

    private fun nodes(scene: ImageComposeScene): List<SemanticsNode> = scene.semanticsOwners.flatMap { owner ->
        fun flatten(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::flatten)
        flatten(owner.rootSemanticsNode)
    }

    private fun clean(source: Source) {
        Preferences.userRoot().node("/mihon/source_${source.id}").removeNode()
    }

    private fun newId(): Long {
        while (true) {
            val candidate = UUID.randomUUID().mostSignificantBits and Long.MAX_VALUE
            if (!Preferences.userRoot().nodeExists("/mihon/source_$candidate")) return candidate
        }
    }

    class CustomAndroidDialogPreference(context: Context) : androidx.preference.DialogPreference(context)

    class LegacySource(
        override val id: Long,
        private val setup: (androidx.preference.PreferenceScreen) -> Unit,
    ) : ConfigurableSource {
        override val name = "Legacy callback fixture"
        override fun setupPreferenceScreen(screen: eu.kanade.tachiyomi.source.PreferenceScreen) = Unit
        fun setupPreferenceScreen(screen: androidx.preference.PreferenceScreen) = setup(screen)
    }
}
