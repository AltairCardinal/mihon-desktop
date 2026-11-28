package mihon.desktop.ui.extension

import android.content.Context
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import cafe.adriel.voyager.core.screen.Screen
import cafe.adriel.voyager.navigator.CurrentScreen
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.Navigator
import cafe.adriel.voyager.navigator.currentOrThrow
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.online.HttpSource
import eu.kanade.tachiyomi.source.preference.JvmPreferenceBinding
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mihon.desktop.DesktopUiDependencies
import mihon.desktop.LocalDesktopUiDependencies
import mihon.desktop.di.initDesktopDIForTest
import mihon.desktop.extension.DesktopZaimanhuaSessionAuthority
import mihon.desktop.extension.Sb07LoopbackTransport
import mihon.desktop.extension.Sb07RealExtensionFixture
import mihon.desktop.extension.withSignedZaimanhuaSessionFixture
import okhttp3.Request
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.Isolated
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import tachiyomi.core.common.preference.DesktopPreferenceStore
import tachiyomi.i18n.MR
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.io.IOException
import java.net.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@Isolated
@Tag("real-source-account")
@OptIn(ExperimentalComposeUiApi::class)
class ChineseSourcePreferencesUiLifecycleTest {
    @Test
    fun `the original Zaimanhua settings callback holds receive admission through its persisted edit`(
        @TempDir root: File,
    ) =
        runBlocking<Unit> {
            Sb07RealExtensionFixture.isolatePreferences()
            val previous = Injekt
            val profile = initDesktopDIForTest(root.resolve("profile"), DesktopPreferenceStore())
            val callbackStarted = CountDownLatch(1)
            val releaseCallback = CountDownLatch(1)
            try {
                withSignedZaimanhuaSessionFixture(root.resolve("extensions")) { _, source ->
                    val preferences = Context().getSharedPreferences("source_${source.id}", Context.MODE_PRIVATE)
                    preferences.edit().clear().putString("USERNAME", "fixture-account-a")
                        .putString("TOKEN", "fixture-token-a").commit()
                    withSettingsScene(
                        source,
                        beforeChange = {
                            callbackStarted.countDown()
                            check(releaseCallback.await(10, TimeUnit.SECONDS)) { "Synthetic callback was not released" }
                        },
                    ) { scene ->
                        click(scene, OPEN)
                        click(scene, "用户名")
                        replace(scene, "fixture-account-b")
                        click(scene, MR.strings.action_ok.localized(), last = true)
                        try {
                            assertTrue(withContext(Dispatchers.IO) { callbackStarted.await(5, TimeUnit.SECONDS) })
                            assertFalse(
                                DesktopZaimanhuaSessionAuthority.requestGate.closeAndAwait(200),
                                "Receive admission must cover the original callback and its subsequent preference write",
                            )
                        } finally {
                            releaseCallback.countDown()
                            DesktopZaimanhuaSessionAuthority.requestGate.resumeUnchanged()
                            await(scene, "the original accepted preference must finish persisting") {
                                preferences.getString("USERNAME", null) == "fixture-account-b" &&
                                    preferences.getString("TOKEN", null) == ""
                            }
                        }
                    }
                    preferences.edit().clear().commit()
                }
            } finally {
                releaseCallback.countDown()
                DesktopZaimanhuaSessionAuthority.requestGate.resumeUnchanged()
                profile.closeAndJoin()
                Injekt = previous
            }
        }

    @Test
    fun `installed Zaimanhua settings reopen and cancel preserve the authenticated state`(@TempDir root: File) =
        runBlocking<Unit> {
            Sb07RealExtensionFixture.isolatePreferences()
            val previous = Injekt
            val context = initDesktopDIForTest(File(root, "profile"), DesktopPreferenceStore())
            try {
                Sb07LoopbackTransport(setOf("v4api.zaimanhua.com", "account-api.zaimanhua.com")) {
                    Sb07LoopbackTransport.Response(500, "settings must not request authentication")
                }.use { transport ->
                    val client = transport.client(Injekt.get<NetworkHelper>().client)
                    Sb07RealExtensionFixture.bindNetworkClient(client)
                    val loaded = Sb07RealExtensionFixture.loadHistorical("zaimanhua", File(root, "extension"))
                    try {
                        val source = loaded.first().source
                        val preferences = Context().getSharedPreferences("source_${source.id}", Context.MODE_PRIVATE)
                        preferences.edit().clear().putString("USERNAME", "fixture-user-a")
                            .putString("PASSWORD", "fixture-password").putString("TOKEN", "fixture-token-a").commit()
                        val changes = AtomicInteger()
                        val setups = AtomicInteger()
                        withSettingsScene(source, changes, setups) { scene ->
                            click(scene, OPEN)
                            await(scene, "original authenticated settings") { textContains(scene, "已登录") }
                            assertEquals("fixture-token-a", preferences.getString("TOKEN", null))
                            click(scene, "用户名")
                            assertDraft(scene, "fixture-user-a")
                            replace(scene, "fixture-discarded-draft")
                            click(scene, MR.strings.action_cancel.localized(), last = true)
                            await(scene, "cancel must close the original edit dialog") { !hasEditor(scene) }
                            assertEquals(0, changes.get())
                            assertEquals("fixture-user-a", preferences.getString("USERNAME", null))
                            assertEquals("fixture-token-a", preferences.getString("TOKEN", null))
                            toolbarBack(scene)
                            click(scene, OPEN)
                            await(scene, "reopened original authenticated settings") {
                                setups.get() == 2 && textContains(scene, "已登录")
                            }
                            click(scene, "用户名")
                            assertDraft(scene, "fixture-user-a")
                            assertEquals(0, changes.get())
                            assertEquals("fixture-token-a", preferences.getString("TOKEN", null))
                            replace(scene, "fixture-user-b")
                            click(scene, MR.strings.action_ok.localized(), last = true)
                            await(scene, "positive control must invoke the original clear-token callback") {
                                preferences.getString("USERNAME", null) == "fixture-user-b" &&
                                    preferences.getString("TOKEN", null) == ""
                            }
                            assertEquals(1, changes.get())
                            assertTrue(transport.requests.isEmpty(), "Settings and cancellation must not authenticate")
                            assertTrue(transport.deniedHosts.isEmpty() && transport.deniedSocketRoutes.isEmpty())
                        }
                    } finally {
                        loaded.map {
                            it.classLoader
                        }.distinct().filterIsInstance<AutoCloseable>().forEach { it.close() }
                        client.connectionPool.evictAll()
                    }
                }
            } finally {
                context.closeAndJoin()
                Injekt = previous
            }
        }

    @ParameterizedTest(name = "Pica UI recovery historical={0}")
    @ValueSource(booleans = [false, true])
    fun `Pica original password dialog recovers a failed login on the next request`(
        historical: Boolean,
        @TempDir root: File,
    ) = runBlocking<Unit> {
        Sb07RealExtensionFixture.isolatePreferences()
        val previous = Injekt
        val context = initDesktopDIForTest(File(root, "profile"), DesktopPreferenceStore())
        val logins = AtomicInteger()
        try {
            Sb07LoopbackTransport(setOf("picaapi.picacomic.com", "127.0.0.1", "68.183.234.72")) { request ->
                when (request.path.substringBefore('?')) {
                    "/init" -> Sb07LoopbackTransport.Response(body = """{"status":"ok","addresses":["127.0.0.1"]}""")
                    "/auth/sign-in" -> {
                        logins.incrementAndGet()
                        val payload = Json.parseToJsonElement(request.body).jsonObject
                        val accepted = payload["email"]?.jsonPrimitive?.content == "fixture-user" &&
                            payload["password"]?.jsonPrimitive?.content == "fixture-password"
                        if (!accepted) {
                            Sb07LoopbackTransport.Response(401, """{"message":"fixture rejected"}""")
                        } else {
                            Sb07LoopbackTransport.Response(body = """{"data":{"token":"fixture-token-b"}}""")
                        }
                    }
                    "/fixture/ready" -> Sb07LoopbackTransport.Response(
                        code = if (request.headers["Authorization"] == "fixture-token-a") 200 else 401,
                    )
                    "/fixture/recover" -> Sb07LoopbackTransport.Response(
                        code = if (request.headers["Authorization"] == "fixture-token-b") 200 else 401,
                    )
                    else -> Sb07LoopbackTransport.Response(404, "fixture refuses undeclared path")
                }
            }.use { transport ->
                val fixtureClient = transport.client(Injekt.get<NetworkHelper>().client)
                Sb07RealExtensionFixture.bindNetworkClient(fixtureClient)
                fun load(directory: String) = if (historical) {
                    Sb07RealExtensionFixture.loadHistorical("picacomic", File(root, directory))
                } else {
                    Sb07RealExtensionFixture.load("picacomic", File(root, directory))
                }
                var loaded = load("identity-probe")
                try {
                    val id = loaded.first().source.id
                    val preferences = Context().getSharedPreferences("source_$id", Context.MODE_PRIVATE)
                    preferences.edit().clear().putString("USERNAME", "fixture-user")
                        .putString("PASSWORD", "fixture-password").putString("TOKEN", "fixture-token-a")
                        .putString("APP_CHANNEL", "2").putString("APP_CHANNEL_URL", "http://127.0.0.1/init").commit()
                    loaded.map { it.classLoader }.distinct().filterIsInstance<AutoCloseable>().forEach { it.close() }
                    loaded = load("seeded-extension")
                    val source = loaded.first().source as HttpSource
                    val actualClient = source.client
                    assertSame(fixtureClient.socketFactory, actualClient.socketFactory)
                    assertSame(fixtureClient.sslSocketFactory, actualClient.sslSocketFactory)
                    assertEquals(Proxy.NO_PROXY, actualClient.proxy)
                    suspend fun status(path: String) = withContext(Dispatchers.IO) {
                        actualClient.newCall(
                            Request.Builder().url("https://picaapi.picacomic.com$path").build(),
                        ).execute().use { it.code }
                    }
                    assertEquals(200, status("/fixture/ready"))
                    assertEquals(0, logins.get(), "The original source must use its seeded token")
                    withSettingsScene(source) { scene ->
                        click(scene, OPEN)
                        click(scene, "密码")
                        assertDraft(scene, "fixture-password", allowPasswordMask = true)
                        replace(scene, "fixture-wrong")
                        click(scene, MR.strings.action_ok.localized(), last = true)
                        await(scene, "original password preference must persist before the request") {
                            preferences.getString("PASSWORD", null) == "fixture-wrong" && !hasEditor(scene)
                        }
                        assertEquals("fixture-token-a", preferences.getString("TOKEN", null))
                        val failure = runCatching { status("/fixture/recover") }.exceptionOrNull()
                        assertTrue(
                            failure is IOException,
                            "Wrong credentials must fail through the original interceptor",
                        )
                        assertEquals(1, logins.get())
                        assertEquals("fixture-token-a", preferences.getString("TOKEN", null))
                        click(scene, "密码")
                        replace(scene, "fixture-password")
                        click(scene, MR.strings.action_ok.localized(), last = true)
                        await(scene, "corrected password must persist before retry") {
                            preferences.getString("PASSWORD", null) == "fixture-password" && !hasEditor(scene)
                        }
                        assertEquals(200, status("/fixture/recover"))
                        assertEquals(2, logins.get())
                        assertEquals("fixture-token-b", preferences.getString("TOKEN", null))
                        assertEquals(
                            listOf("fixture-token-a", "fixture-token-a", "fixture-token-b"),
                            transport.requests.filter { it.path == "/fixture/recover" }
                                .map { it.headers["Authorization"] },
                        )
                        assertTrue(transport.deniedHosts.isEmpty() && transport.deniedSocketRoutes.isEmpty())
                    }
                } finally {
                    loaded.map { it.classLoader }.distinct().filterIsInstance<AutoCloseable>().forEach { it.close() }
                    fixtureClient.connectionPool.evictAll()
                }
            }
        } finally {
            context.closeAndJoin()
            Injekt = previous
        }
    }

    private suspend fun withSettingsScene(
        source: Source,
        changes: AtomicInteger? = null,
        setups: AtomicInteger = AtomicInteger(),
        beforeChange: (() -> Unit)? = null,
        action: suspend (ImageComposeScene) -> Unit,
    ) {
        val dependencies = mockk<DesktopUiDependencies>(relaxed = true)
        every { dependencies.sourceManager.get(source.id) } returns source
        val resolver: (Source?) -> SourcePreferencesState = { current ->
            resolveSourcePreferencesState(current).also { result ->
                setups.incrementAndGet()
                if ((changes != null || beforeChange != null) && result is SourcePreferencesState.Content) {
                    result.items.filter { it.key == "USERNAME" }.forEach { item ->
                        val original = requireNotNull(item.binding)
                        item.binding = object : JvmPreferenceBinding by original {
                            override fun change(value: Any?): Boolean {
                                beforeChange?.invoke()
                                changes?.incrementAndGet()
                                return original.change(value)
                            }
                        }
                    }
                }
            }
        }
        val scene = ImageComposeScene(760, 900, coroutineContext = currentCoroutineContext())
        try {
            scene.setContent {
                CompositionLocalProvider(
                    LocalDesktopUiDependencies provides dependencies,
                    LocalSourcePreferencesStateResolver provides resolver,
                ) {
                    Navigator(FixtureHome(source.id, source.name)) { CurrentScreen() }
                }
            }
            action(scene)
        } finally {
            scene.close()
        }
    }

    private data class FixtureHome(val id: Long, val title: String) : Screen {
        @Composable
        override fun Content() {
            val navigator = LocalNavigator.currentOrThrow
            Button(onClick = { navigator.pushSourcePreferences(id, title) }) { Text(OPEN) }
        }
    }

    private suspend fun toolbarBack(scene: ImageComposeScene) {
        val description = MR.strings.action_bar_up_description.localized()
        await(scene, "production settings toolbar back") {
            nodes(scene).any { node ->
                node.config.contains(SemanticsActions.OnClick) &&
                    flatten(node).any { child ->
                        child.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(description) == true
                    }
            }
        }
        val node = nodes(scene).first { node ->
            node.config.contains(SemanticsActions.OnClick) && flatten(node).any { child ->
                child.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(description) == true
            }
        }
        assertTrue(requireNotNull(node.config[SemanticsActions.OnClick].action).invoke())
        scene.render()
        await(scene, "settings must return to their previous route") { clickable(scene, OPEN).isNotEmpty() }
    }

    private suspend fun click(scene: ImageComposeScene, label: String, last: Boolean = false) {
        await(scene, "clickable production preference: $label") { clickable(scene, label).isNotEmpty() }
        val matches = clickable(scene, label)
        val node = if (last) matches.last() else matches.first()
        assertTrue(requireNotNull(node.config[SemanticsActions.OnClick].action).invoke())
        scene.render()
    }

    private fun replace(scene: ImageComposeScene, value: String) {
        val editor = nodes(scene).single { it.config.contains(SemanticsActions.SetText) }
        assertTrue(requireNotNull(editor.config[SemanticsActions.SetText].action).invoke(AnnotatedString(value)))
        scene.render()
    }

    private fun assertDraft(scene: ImageComposeScene, value: String, allowPasswordMask: Boolean = false) {
        val editor = nodes(scene).single { it.config.contains(SemanticsActions.SetText) }
        val actual = editor.config[SemanticsProperties.EditableText].text
        val masked = editor.config.contains(SemanticsProperties.Password) && actual.length == value.length &&
            actual.isNotEmpty() && actual.all { it == '\u2022' || it == '*' }
        assertTrue(
            actual == value || (allowPasswordMask && masked),
            "Dialog must read the committed value: expectedLength=${value.length}, actualLength=${actual.length}, " +
                "password=${editor.config.contains(SemanticsProperties.Password)}, " +
                "allMasked=${actual.isNotEmpty() && actual.all { it == '\u2022' || it == '*' }}",
        )
    }

    private fun hasEditor(scene: ImageComposeScene) = nodes(scene).any { it.config.contains(SemanticsActions.SetText) }

    private fun clickable(scene: ImageComposeScene, text: String) = nodes(scene).filter { node ->
        node.config.contains(SemanticsActions.OnClick) && !node.config.contains(SemanticsProperties.Disabled) &&
            node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } == true
    }

    private fun textContains(scene: ImageComposeScene, value: String) = nodes(scene).any { node ->
        node.config.getOrNull(SemanticsProperties.Text)?.any { it.text.contains(value) } == true
    }

    private suspend fun await(scene: ImageComposeScene, label: String, condition: () -> Boolean) {
        repeat(500) {
            scene.render()
            if (condition()) return
            delay(10)
        }
        assertTrue(condition(), label)
    }

    private fun flatten(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::flatten)

    private fun nodes(scene: ImageComposeScene) = scene.semanticsOwners.flatMap { flatten(it.rootSemanticsNode) }

    private companion object {
        const val OPEN = "Open fixture source settings"
    }
}
