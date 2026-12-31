package mihon.desktop.ui.browse

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import cafe.adriel.voyager.navigator.CurrentScreen
import cafe.adriel.voyager.navigator.Navigator
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.online.HttpSource
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mihon.desktop.DesktopUiDependencies
import mihon.desktop.LocalDesktopUiDependencies
import mihon.desktop.domain.GetAvailableScanlators
import mihon.desktop.domain.GetExcludedScanlators
import mihon.desktop.domain.SaveSourceMangaForDetails
import mihon.desktop.domain.fakes.FakeCategoryRepository
import mihon.desktop.domain.fakes.FakeChapterRepository
import mihon.desktop.domain.fakes.FakeMangaRepository
import mihon.desktop.download.DesktopDownloadPreferences
import mihon.desktop.network.DesktopSourceLoginSessionFactory
import mihon.desktop.network.SourceBrowserOpenException
import mihon.desktop.network.SourceBrowserOpenFailure
import mihon.desktop.settings.DesktopAppPreferences
import mihon.desktop.source.FakeDesktopSourceManager
import mihon.desktop.ui.library.MangaDetailScreen
import mihon.desktop.ui.library.MangaDetailScreenModel
import mihon.desktop.ui.library.ProvideMangaDetailScreenModelFactory
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.domain.category.interactor.GetCategories
import tachiyomi.domain.manga.interactor.GetManga
import tachiyomi.domain.manga.interactor.GetMangaWithChapters
import tachiyomi.domain.manga.interactor.NetworkToLocalManga
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.source.service.AuthenticatedSessionCommitter
import tachiyomi.domain.source.service.SourceMangaSearchService
import tachiyomi.i18n.MR
import tachiyomi.i18n.session.SourceSessionMR
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.InjektScope
import uy.kohesive.injekt.api.addSingleton
import uy.kohesive.injekt.registry.default.DefaultRegistrar
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.coroutineContext

@OptIn(ExperimentalComposeUiApi::class)
class SourceBrowserEntryWiringTest {
    private data class Opened(val id: Long, val source: Source, val url: String)

    @Test
    fun `real source browse pointer opens its registered source without retrying the listing`() = runBlocking {
        MockWebServer().also { it.start() }.use { server ->
            server.enqueue(MockResponse())
            val source = EntrySource(server.url("/").toString().removeSuffix("/"))
            val opened = CopyOnWriteArrayList<Opened>()
            val failure = AtomicReference<Throwable?>(null)
            val entry = SourceBrowserEntryPort { id, selected, url ->
                opened += Opened(id, selected, url)
                failure.get()?.let { Result.failure(it) } ?: Result.success(Unit)
            }
            val extensionManager = sourceBrowseExtensionManager()
            val dependencies = mockk<DesktopUiDependencies> {
                every { sourceManager } returns FakeDesktopSourceManager(listOf(source))
                every { appPreferences } returns sourceBrowseHistoryPreferences()
                every { this@mockk.extensionManager } returns extensionManager
                every { sourceExtensionLookup } returns extensionManager
                every { extensionPresentationService } returns sourceBrowseExtensionPresentationService()
                every { sourceMangaSearchService } returns SourceMangaSearchService()
                every { saveSourceMangaForDetails } returns mockk<SaveSourceMangaForDetails>(relaxed = true)
                every { getManga } returns mockk<GetManga>(relaxed = true)
                every { sourceLoginSessionFactory } returns
                    DesktopSourceLoginSessionFactory(AuthenticatedSessionCommitter { _, _ -> })
                every { sourceBrowserEntry } returns entry
            }
            val scene = ImageComposeScene(1000, 800, coroutineContext = coroutineContext) {}
            try {
                scene.setContent {
                    CompositionLocalProvider(LocalDesktopUiDependencies provides dependencies) {
                        MaterialTheme { Navigator(SourceBrowseScreen(source.id)) { CurrentScreen() } }
                    }
                }
                renderUntil(scene) { server.requestCount == 1 }
                repeat(3) {
                    scene.render()
                    delay(10)
                }
                val action = descriptionAction(scene, MR.strings.action_open_in_web_view.localized())
                assertNotNull(action, "The actual source toolbar must expose the internal browser entry")
                tap(scene, requireNotNull(action))
                renderUntil(scene) { opened.size == 1 }
                assertEquals(source.id, opened.single().id)
                assertSame(source, opened.single().source)
                assertEquals(source.getHomeUrl(), opened.single().url)
                repeat(5) {
                    scene.render()
                    delay(10)
                }
                assertEquals(1, server.requestCount, "Ordinary browsing must carry no automatic listing retry")
                failure.set(SourceBrowserOpenException(SourceBrowserOpenFailure.NetworkContextUnsupported))
                tap(scene, requireNotNull(descriptionAction(scene, MR.strings.action_open_in_web_view.localized())))
                val feedback = SourceSessionMR.strings.desktop_source_browser_network_unsupported.localized()
                renderUntil(scene) { texts(scene).contains(feedback) }
                failure.set(IllegalStateException("untrusted-secret-message"))
                tap(scene, requireNotNull(descriptionAction(scene, MR.strings.action_open_in_web_view.localized())))
                renderUntil(scene) {
                    texts(scene).contains(MR.strings.desktop_source_login_browser_unavailable.localized())
                }
                assertFalse(texts(scene).contains("untrusted-secret-message"))
                assertEquals(1, server.requestCount)
            } finally {
                scene.close()
            }
        }
    }

    @Test
    fun `real manga detail pointer opens its exact URL and retains the external browser entry`() = runBlocking {
        val source = EntrySource("https://entry.example")
        withMangaDetail(source) { scene, _, opened, external ->
            tap(scene, requireNotNull(tag(scene, "manga-action-WEB")))
            renderUntil(scene) { opened.size == 1 }
            assertEquals(source.id, opened.single().id)
            assertSame(source, opened.single().source)
            assertEquals("https://entry.example/exact-manga", opened.single().url)
            assertTrue(external.isEmpty())

            openInBrowser(scene)
            assertEquals(listOf("https://entry.example/exact-manga"), external)
        }
    }

    @Test
    fun `detail passes current manga metadata to sources that build their own website URL`() = runBlocking {
        val source = object : EntrySource("https://catalog.example") {
            override fun getMangaUrl(manga: SManga): String {
                // BookLive reads the title when converting SManga, even for a URL-only lookup.
                require(manga.title.isNotBlank() && manga.initialized)
                return "https://books.example/${requireNotNull(manga.author)}${manga.url}"
            }
        }
        withMangaDetail(source) { scene, model, opened, external ->
            assertNotNull(tag(scene, "manga-action-WEB"), "A source that reads the title must retain its links")
            tap(scene, requireNotNull(tag(scene, "manga-action-WEB")))
            renderUntil(scene) { opened.size == 1 }
            assertEquals("https://books.example/author/exact-manga", opened.single().url)

            val manga = requireNotNull(model.state.value.manga)
            model.setManga(manga.copy(author = null))
            renderUntil(scene) { tag(scene, "manga-action-WEB") == null }
            assertNotNull(tag(scene, "manga-action-TRACKING"))
            assertNull(tag(scene, "manga-action-OPEN_BROWSER"))
            assertTrue(external.isEmpty())

            model.setManga(manga.copy(author = "updated"))
            renderUntil(scene) { tag(scene, "manga-action-WEB") != null }
            openInBrowser(scene)
            assertNotNull(tag(scene, "manga-action-COPY_LINK"))
            assertNotNull(tag(scene, "manga-action-SHARE"))
            assertEquals(listOf("https://books.example/updated/exact-manga"), external)
        }
    }

    private suspend fun openInBrowser(scene: ImageComposeScene) {
        tap(scene, requireNotNull(tag(scene, "manga-action-page-next")))
        renderUntil(scene) { tag(scene, "manga-action-OPEN_BROWSER") != null }
        tap(scene, requireNotNull(tag(scene, "manga-action-OPEN_BROWSER")))
    }

    private suspend fun withMangaDetail(
        source: EntrySource,
        block: suspend (ImageComposeScene, MangaDetailScreenModel, List<Opened>, List<String>) -> Unit,
    ) {
        val mangas = FakeMangaRepository()
        val manga = Manga.create().copy(
            id = 48,
            source = source.id,
            url = "/exact-manga",
            title = "Browser entry fixture",
            author = "author",
            initialized = true,
        )
        mangas.seed(manga)
        val chapters = FakeChapterRepository()
        val manager = FakeDesktopSourceManager(listOf(source))
        val opened = CopyOnWriteArrayList<Opened>()
        val entry = SourceBrowserEntryPort { id, selected, url ->
            opened += Opened(id, selected, url)
            Result.success(Unit)
        }
        val model = MangaDetailScreenModel(
            mangaId = manga.id,
            getMangaWithChapters = GetMangaWithChapters(mangas, chapters),
            sourceManager = manager,
            getAvailableScanlators = GetAvailableScanlators(chapters),
            getExcludedScanlators = mockk<GetExcludedScanlators> {
                every { subscribe(manga.id) } returns
                    flowOf(emptySet())
            },
            getCategories = GetCategories(FakeCategoryRepository()),
            downloadQueue = MutableStateFlow(emptyList()),
        )
        val openedExternally = CopyOnWriteArrayList<String>()
        val preferences = InMemoryPreferenceStore()
        val dependencies = mockk<DesktopUiDependencies>(relaxed = true) {
            every { externalUrlOpener } returns { url ->
                openedExternally += url
                Result.success(Unit)
            }
            every { appPreferences } returns DesktopAppPreferences(preferences)
            every { sourceBrowserEntry } returns entry
            every { saveSourceMangaForDetails } returns
                SaveSourceMangaForDetails(NetworkToLocalManga(mangas), mangas, chapters)
        }
        val scene = ImageComposeScene(1200, 1100, coroutineContext = coroutineContext) {}
        val previous = Injekt
        Injekt = InjektScope(DefaultRegistrar())
        try {
            Injekt.addSingleton<PreferenceStore>(preferences)
            Injekt.addSingleton(DesktopDownloadPreferences(preferences))
            scene.setContent {
                CompositionLocalProvider(LocalDesktopUiDependencies provides dependencies) {
                    ProvideMangaDetailScreenModelFactory(factory = { model }) {
                        MaterialTheme { Navigator(MangaDetailScreen(manga.id)) { CurrentScreen() } }
                    }
                }
            }
            renderUntil(scene) { tag(scene, "manga-action-TRACKING") != null }
            block(scene, model, opened, openedExternally)
        } finally {
            scene.close()
            Injekt = previous
        }
    }

    private suspend fun renderUntil(scene: ImageComposeScene, predicate: () -> Boolean) = withTimeout(5_000) {
        while (!predicate()) {
            scene.render()
            delay(10)
        }
        scene.render()
    }

    private fun descriptionAction(scene: ImageComposeScene, description: String): SemanticsNode? = scene.semanticsOwners
        .flatMap { flatten(it.rootSemanticsNode) }.firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) && flatten(node).any {
                it.config.contains(SemanticsProperties.ContentDescription) &&
                    description in it.config[SemanticsProperties.ContentDescription]
            }
        }

    private fun tag(scene: ImageComposeScene, value: String): SemanticsNode? = scene.semanticsOwners
        .flatMap { flatten(it.rootSemanticsNode) }
        .firstOrNull { it.config.getOrNull(SemanticsProperties.TestTag) == value }

    private fun flatten(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::flatten)

    private fun texts(scene: ImageComposeScene): String = scene.semanticsOwners.flatMap {
        flatten(it.rootSemanticsNode)
    }
        .flatMap {
            if (it.config.contains(SemanticsProperties.Text)) it.config[SemanticsProperties.Text] else emptyList()
        }
        .joinToString { it.text }

    private fun tap(scene: ImageComposeScene, node: SemanticsNode) {
        scene.render()
        scene.sendPointerEvent(PointerEventType.Press, node.boundsInRoot.center)
        scene.sendPointerEvent(PointerEventType.Release, node.boundsInRoot.center)
        scene.render()
    }

    private open class EntrySource(override val baseUrl: String) : HttpSource() {
        override val id = 9432L
        override val name = "Browser source"
        override val lang = "en"
        override val supportsLatest = false
        override val client = OkHttpClient()
        override fun headersBuilder() = Headers.Builder().add("User-Agent", "SourceBrowserEntryFixture")

        override fun getHomeUrl(): String = "$baseUrl/source-home"
        override fun popularMangaRequest(page: Int) = Request.Builder().url("$baseUrl/popular").build()
        override fun popularMangaParse(response: Response) = MangasPage(emptyList(), false)
        override fun latestUpdatesRequest(page: Int) = popularMangaRequest(page)
        override fun latestUpdatesParse(response: Response) = popularMangaParse(response)
        override fun searchMangaRequest(page: Int, query: String, filters: FilterList) = popularMangaRequest(page)
        override fun searchMangaParse(response: Response) = popularMangaParse(response)
        override fun mangaDetailsParse(response: Response) = SManga.create()
        override fun chapterListParse(response: Response) = emptyList<SChapter>()
        override fun chapterPageParse(response: Response) = SChapter.create()
        override fun pageListParse(response: Response) = emptyList<Page>()
        override fun imageUrlParse(response: Response) = ""
    }
}
