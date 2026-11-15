package mihon.desktop.extension

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.text.AnnotatedString
import androidx.preference.Preference
import cafe.adriel.voyager.navigator.CurrentScreen
import cafe.adriel.voyager.navigator.Navigator
import eu.kanade.tachiyomi.source.Source
import fixture.extension.JvmSourcePreferenceNamespaceSource
import fixture.extension.NamespaceAction
import fixture.extension.NamespaceCategory
import fixture.extension.NamespaceChangeListener
import fixture.extension.NamespaceClickListener
import fixture.extension.NamespaceEdit
import fixture.extension.SourcePreferenceNamespaceSource
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import mihon.desktop.DesktopUiDependencies
import mihon.desktop.LocalDesktopUiDependencies
import mihon.desktop.ui.extension.SourcePreferencesScreen
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.jupiter.api.Assertions.assertAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.Isolated
import java.io.File
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType
import java.util.UUID
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import java.util.prefs.Preferences

@Isolated
@OptIn(ExperimentalComposeUiApi::class)
class SourcePreferenceNamespaceIntegrationTest {
    @Test
    fun `production loaded preference callbacks preserve the original source store and raw setter`(
        @TempDir root: File,
    ) =
        assertAll(
            { runBlocking<Unit> { scenario(root.resolve("same-value").also { it.mkdirs() }, remove = false) } },
            { runBlocking<Unit> { scenario(root.resolve("remove").also { it.mkdirs() }, remove = true) } },
        )

    private suspend fun scenario(root: File, remove: Boolean) {
        fixture(root, remove = remove) { source, preferences, server ->
            preferences.edit().putString("endpoint", "canonical").commit()
            val dependencies = mockk<DesktopUiDependencies>(relaxed = true)
            every { dependencies.sourceManager.get(source.id) } returns source
            val scene = ImageComposeScene(760, 700, coroutineContext = currentCoroutineContext())
            try {
                scene.setContent {
                    CompositionLocalProvider(LocalDesktopUiDependencies provides dependencies) {
                        Navigator(SourcePreferencesScreen(source.id, source.name)) { CurrentScreen() }
                    }
                }
                scene.render()
                click(scene, "Canonical endpoint")
                val field = nodes(scene).single { it.config.contains(SemanticsActions.SetText) }
                assertTrue(field.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString("candidate")))
                click(scene, "OK")
                await(scene) {
                    (
                        if (remove) {
                            !preferences.contains("endpoint")
                        } else {
                            preferences.getString("endpoint", null) ==
                                "canonical"
                        }
                        ) &&
                        preferences.getString("token", null) == "owned-token"
                }
                assertEquals("owned-token", preferences.getString("token", null))
                click(scene, "Bound HTTP action")
                await(scene) {
                    server.requestCount == 1 && nodes(scene).any {
                        it.config.contains(SemanticsProperties.Text) &&
                            it.config[SemanticsProperties.Text].any { text ->
                                text.text ==
                                    "Original callback complete"
                            }
                    }
                }
                assertEquals("original", preferences.getString("callback-${source.id}", null))
                assertFalse(
                    Preferences.userRoot().node("/mihon/source_prefs").keys().contains("callback-${source.id}"),
                )
            } finally {
                scene.close()
            }
        }
    }

    @Test
    fun `Android void performClick invokes the original loaded listener`(@TempDir root: File) = runBlocking<Unit> {
        fixture(root, SourcePreferenceNamespaceSource::class.java) { source, preferences, server ->
            val preference = source.javaClass.getMethod("newAction", Context::class.java)
                .invoke(source, Context()) as Preference
            preference.bindDesktopSharedPreferences(preferences)
            val perform = MethodHandles.publicLookup().findVirtual(
                Preference::class.java,
                "performClick",
                MethodType.methodType(Void.TYPE),
            )
            perform.invokeWithArguments(preference)
            assertEquals(1, server.requestCount, "The actual void ABI call must execute the original listener")
            assertEquals("original", preferences.getString("callback-${source.id}", null))
        }
    }

    private suspend fun fixture(
        root: File,
        provider: Class<out Source> = JvmSourcePreferenceNamespaceSource::class.java,
        remove: Boolean = false,
        action: suspend (Source, SharedPreferences, MockWebServer) -> Unit,
    ) {
        val id = generateSequence { UUID.randomUUID().mostSignificantBits and Long.MAX_VALUE }
            .first { !Preferences.userRoot().nodeExists("/mihon/source_$it") }
        val previousId = System.getProperty("mihon.sb06.namespace.id")
        val previousUrl = System.getProperty("mihon.sb06.namespace.url")
        val previousRemove = System.getProperty("mihon.sb06.namespace.remove")
        val server = MockWebServer().also { it.start() }
        server.enqueue(MockResponse.Builder().body("ok").build())
        System.setProperty("mihon.sb06.namespace.id", id.toString())
        System.setProperty("mihon.sb06.namespace.url", server.url("/callback").toString())
        System.setProperty("mihon.sb06.namespace.remove", remove.toString())
        val loaded = mutableListOf<LoadedExtension>()
        try {
            val jar = root.resolve("fixture.namespace.jar")
            JarOutputStream(jar.outputStream()).use { output ->
                listOf(
                    SourcePreferenceNamespaceSource::class.java,
                    NamespaceCategory::class.java,
                    JvmSourcePreferenceNamespaceSource::class.java,
                    NamespaceEdit::class.java,
                    NamespaceAction::class.java,
                    NamespaceChangeListener::class.java,
                    NamespaceClickListener::class.java,
                ).forEach { type ->
                    val path = type.name.replace('.', '/') + ".class"
                    output.putNextEntry(JarEntry(path))
                    type.classLoader.getResourceAsStream(path)!!.use { it.copyTo(output) }
                    output.closeEntry()
                }
                output.putNextEntry(JarEntry("META-INF/services/${Source::class.java.name}"))
                output.write(provider.name.toByteArray())
                output.closeEntry()
            }
            val loader = DesktopExtensionLoader(root)
            loaded += loader.loadFromSingleJar(jar)
            assertTrue(loader.diagnostics.isEmpty())
            val source = loaded.single().source
            assertNotSame(provider.classLoader, source.javaClass.classLoader)
            assertEquals(
                jar.canonicalFile,
                File(source.javaClass.protectionDomain.codeSource.location.toURI()).canonicalFile,
            )
            val preferences = source.javaClass.getMethod("getPreferences").invoke(source) as SharedPreferences
            action(source, preferences, server)
        } finally {
            loaded.map { it.classLoader }.distinct().filterIsInstance<AutoCloseable>().forEach { it.close() }
            server.close()
            Preferences.userRoot().node("/mihon/source_$id").removeNode()
            Preferences.userRoot().node("/mihon/source_prefs").remove("callback-$id")
            if (previousId ==
                null
            ) {
                System.clearProperty("mihon.sb06.namespace.id")
            } else {
                System.setProperty("mihon.sb06.namespace.id", previousId)
            }
            if (previousUrl ==
                null
            ) {
                System.clearProperty("mihon.sb06.namespace.url")
            } else {
                System.setProperty("mihon.sb06.namespace.url", previousUrl)
            }
            if (previousRemove ==
                null
            ) {
                System.clearProperty("mihon.sb06.namespace.remove")
            } else {
                System.setProperty("mihon.sb06.namespace.remove", previousRemove)
            }
        }
    }

    private suspend fun await(scene: ImageComposeScene, condition: () -> Boolean) {
        repeat(200) {
            scene.render()
            if (condition()) return
            delay(10)
        }
        assertTrue(condition(), "The original source callback must settle")
    }

    private fun nodes(scene: ImageComposeScene): List<SemanticsNode> = scene.semanticsOwners.flatMap { owner ->
        fun flatten(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::flatten)
        flatten(owner.rootSemanticsNode)
    }

    private suspend fun click(scene: ImageComposeScene, label: String) {
        await(scene) {
            nodes(scene).any {
                it.config.contains(SemanticsActions.OnClick) && !it.config.contains(SemanticsProperties.Disabled) &&
                    it.config.contains(SemanticsProperties.Text) &&
                    it.config[SemanticsProperties.Text].any { text -> text.text == label }
            }
        }
        val button = nodes(scene).firstOrNull {
            it.config.contains(SemanticsActions.OnClick) && it.config.contains(SemanticsProperties.Text) &&
                it.config[SemanticsProperties.Text].any { text -> text.text == label }
        }
        assertTrue(button != null, "Missing production preference $label")
        assertTrue(button!!.config[SemanticsActions.OnClick].action!!.invoke())
        scene.render()
    }
}
