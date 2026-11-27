package mihon.desktop.network

import eu.kanade.tachiyomi.network.HttpException
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mihon.desktop.di.inMemoryDesktopPreferenceStore
import mihon.desktop.di.initDesktopDIForTest
import mihon.desktop.extension.DesktopExtensionManager
import mihon.desktop.extension.Sb07RealExtensionFixture
import mihon.desktop.extension.resolveSourceImageResponse
import mihon.desktop.extension.resolveSourceImageUrl
import mihon.desktop.platform.DesktopNetworkHelper
import mihon.desktop.settings.DesktopAppPreferences
import mihon.desktop.settings.GlobalNetworkMode
import mihon.domain.extension.model.ExtensionArtifact
import mihon.domain.extension.model.ExtensionSourceDescriptor
import mihon.domain.extension.model.RepositoryIdentity
import mihon.domain.extension.service.ExtensionInstallState
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okio.Buffer
import org.jetbrains.skia.Image
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.Isolated
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.net.InetAddress
import java.net.URI
import java.util.concurrent.atomic.AtomicBoolean

@Isolated
@Tag("real-source-account")
@EnabledOnOs(OS.WINDOWS)
@EnabledIfEnvironmentVariable(named = "MIHON_JM_SIGNED_JAR", matches = ".+")
class JinmantiantangHeadlessProbe {
    @Test
    fun `signed extension reads its anonymous catalogue and first page`(@TempDir directory: File) = runBlocking<Unit> {
        val fixture = File(checkNotNull(System.getenv("MIHON_JM_SIGNED_JAR")))
        check(fixture.isFile) { "Missing pinned signed JAR" }
        Sb07RealExtensionFixture.isolatePreferences()
        val previous = Injekt
        val preferences = inMemoryDesktopPreferenceStore()
        DesktopAppPreferences(preferences).globalNetworkMode.set(GlobalNetworkMode.SYSTEM)
        val runtime = initDesktopDIForTest(directory.resolve("profile"), preferences)
        val challenged = AtomicBoolean(false)
        val challenges = Injekt.get<CloudflareChallengeManager>()
        val verification = launch(start = CoroutineStart.UNDISPATCHED) {
            challenges.challenges.collect {
                challenged.set(true)
                it.cancelOrAwaitCommit()
            }
        }
        var phase = "install"
        try {
            val extensions = Injekt.get<DesktopExtensionManager>()
            // Local transport serves only the pinned upstream JAR. Production verifies and installs it.
            MockWebServer().use { server ->
                server.start(InetAddress.getLoopbackAddress(), 0)
                server.enqueue(MockResponse.Builder().body(Buffer().write(fixture.readBytes())).build())
                val state = extensions.installExtension(artifact(server.url("/signed-extension.jar").toString()))
                check(state is ExtensionInstallState.Installed) { "Install state ${state::class.simpleName}" }
                check(server.requestCount == 1)
            }
            val source = checkNotNull(extensions.getSource(SOURCE_ID) as? HttpSource)
            check(extensions.sourceSessionTrust(source).trusted)
            val managedClient = Injekt.get<DesktopNetworkHelper>().clientForSource(SOURCE_ID)
            check(source.client.cookieJar === managedClient.cookieJar)
            val route = source.client.proxy ?: source.client.proxySelector.select(URI(source.baseUrl)).first()
            println("JM install=verified proxy_type=${route.type()}")
            withTimeout(65_000) {
                phase = "popular"
                val page = source.getPopularManga(1)
                println("JM popular_count=${page.mangas.size}")
                val manga = page.mangas.first()
                phase = "details_and_chapters"
                val update = source.getMangaUpdate(manga, emptyList(), fetchDetails = true, fetchChapters = true)
                check(update.manga.title.isNotBlank() && update.manga.url.isNotBlank()) { "Empty manga details" }
                println("JM detail_present=true chapter_count=${update.chapters.size}")
                val chapter = update.chapters.first()
                phase = "page_list"
                val pages = source.getPageList(chapter)
                println("JM page_count=${pages.size}")
                val first = pages.first()
                phase = "image"
                if (first.imageUrl.isNullOrBlank()) first.imageUrl = resolveSourceImageUrl(source, first)
                checkNotNull(resolveSourceImageResponse(source, first)).use { response ->
                    check(response.isSuccessful) { "Image status ${response.code}" }
                    Image.makeFromEncoded(response.body.bytes()).use { image ->
                        check(image.width > 0 && image.height > 0)
                        println("JM image_decoded=true")
                    }
                }
            }
        } catch (error: Exception) {
            if (error is CancellationException && error !is TimeoutCancellationException) throw error
            val types = generateSequence<Throwable>(error) { it.cause }.take(10).joinToString("/") {
                if (it is HttpException) "Http${it.code}" else it::class.simpleName.orEmpty()
            }
            error("JM stopped phase=$phase verification=${challenged.get()} type=$types")
        } finally {
            verification.cancel()
            runtime.closeAndJoin()
            Injekt = previous
        }
    }

    private companion object {
        const val SOURCE_ID = 6286738698187452081L
        fun artifact(downloadUrl: String) = ExtensionArtifact(
            name = "Jinman Tiantang",
            packageName = "eu.kanade.tachiyomi.extension.zh.jinmantiantang",
            versionCode = 106064L,
            versionName = "1.6.64",
            language = "zh",
            isNsfw = true,
            sources = listOf(ExtensionSourceDescriptor(SOURCE_ID, "zh", "禁漫天堂", "https://18comic.vip")),
            repository = RepositoryIdentity(
                "https://github.com/keiyoushi/extensions",
                "Keiyoushi",
                Sb07RealExtensionFixture.SIGNER,
            ),
            downloadUrl = downloadUrl,
            iconUrl = "",
            declaredSha256 = "7748aa1ad980dcc8269dc36a3ae23140fe9f4aa38209520e4f4e3141bdbfc571",
        )
    }
}
