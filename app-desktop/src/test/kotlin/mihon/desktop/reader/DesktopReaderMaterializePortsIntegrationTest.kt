package mihon.desktop.reader

import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.network.inspectSourceFailure
import eu.kanade.tachiyomi.source.CatalogueSource
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.online.HttpSource
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import mihon.desktop.domain.ReaderProgressTracker
import mihon.desktop.download.DesktopDownloadProvider
import mihon.desktop.extension.ExtensionClassLoader
import mihon.desktop.platform.DesktopNetworkHelper
import mihon.desktop.settings.GlobalNetworkMode
import mihon.desktop.source.FakeDesktopSourceManager
import mihon.desktop.test.http.ReaderIoTestModeBridge
import mihon.desktop.test.http.ReaderTestFixtureSource
import mihon.desktop.test.http.ReaderTestFixtureSpec
import mihon.desktop.test.http.ReaderTestImageFormat
import mihon.desktop.test.http.ReaderTestModeController
import mihon.desktop.test.http.testHttpServer
import mihon.desktop.ui.reader.ReaderScreenModel
import mihon.desktop.ui.reader.ReaderViewportBody
import mihon.desktop.ui.reader.presentation.ReaderPresentationRequest
import mihon.desktop.ui.reader.presentation.SinglePagedPresentation
import mihon.desktop.ui.reader.readerViewportBody
import mihon.domain.error.AppError
import mihon.domain.reader.PageDecodePurpose
import mihon.domain.reader.ReaderDirection
import mihon.domain.reader.ReaderPageDecodeKey
import mihon.domain.reader.content.ReaderPageContentOpenRequest
import mihon.domain.reader.materialize.CanonicalReaderMaterializeExecutor
import mihon.domain.reader.materialize.ReaderChapterContentPort
import mihon.domain.reader.materialize.ReaderChapterContentRequest
import mihon.domain.reader.materialize.ReaderChapterMaterializeResult
import mihon.domain.reader.materialize.ReaderPageFetchRequest
import mihon.domain.reader.materialize.ReaderPageMaterializeEvent
import mihon.domain.reader.materialize.ReaderPageMaterializeResult
import mihon.domain.reader.observability.ReaderIoEvent
import mihon.domain.reader.observability.ReaderIoEventType
import mihon.domain.reader.observability.ReaderIoProbe
import mihon.domain.reader.observability.ReaderIoReporter
import mihon.domain.reader.observability.ReaderMonotonicClock
import mihon.domain.reader.scheduler.ReaderRequestScheduler
import mihon.domain.reader.scheduler.ReaderSchedulerPolicy
import mihon.domain.reader.session.ReaderChapterId
import mihon.domain.reader.session.ReaderChapterLoadState
import mihon.domain.reader.session.ReaderPageDescriptor
import mihon.domain.reader.session.ReaderPageId
import mihon.domain.reader.session.ReaderPageLoadState
import mihon.domain.reader.session.ReaderSessionCore
import mihon.domain.reader.storage.EncodedPageStoreWriteResult
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.Buffer
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.imageio.ImageIO

@OptIn(ExperimentalCoroutinesApi::class)
class DesktopReaderMaterializePortsIntegrationTest {

    @TempDir
    lateinit var tempDir: File

    @Test
    fun `overridden page list ABI failure stays classified through the canonical desktop reader`() = runTest {
        val failure = NoSuchMethodError("future page list override")
        val source = PageSource(emptyList(), OkHttpClient(), failure)
        val port =
            DesktopReaderChapterContentPort(
                context(),
                DesktopDownloadProvider(tempDir.resolve("compat-downloads")),
                FakeDesktopSourceManager(listOf(source)),
            )
        val result = CanonicalReaderMaterializeExecutor.materializeChapter(
            ReaderChapterContentRequest(ReaderChapterId(1L), 1L),
            port,
        )
        val error = assertInstanceOf(
            AppError.ExtensionIncompatible::class.java,
            assertInstanceOf(ReaderChapterMaterializeResult.Failed::class.java, result).error,
        )
        val typed = assertInstanceOf(eu.kanade.tachiyomi.network.SourceCompatibilityException::class.java, error.cause)
        assertSame(failure, typed.cause)
        assertEquals(eu.kanade.tachiyomi.network.SourceOperationPhase.PAGE_LIST, typed.phase)
    }

    @Test
    fun `reflective suspended image hooks keep compatibility and never publish ready encoded content`() = runTest {
        for (site in listOf("url", "response")) {
            val failure = NoSuchMethodError("future reflective $site")
            val client = OkHttpClient.Builder().addInterceptor {
                throw AssertionError("Unexpected fallback request")
            }.build()
            val source = object : CatalogueSource by mockk<CatalogueSource>(relaxed = true) {
                override val id = 42L
                override val name = "Reflective fixture"

                @Suppress("unused")
                suspend fun getImageUrl(page: Page): String {
                    kotlinx.coroutines.yield()
                    if (site == "url") throw failure
                    return "https://fixture.invalid/image"
                }

                @Suppress("unused")
                suspend fun getImage(page: Page): Response {
                    kotlinx.coroutines.yield()
                    throw failure
                }
            }
            val descriptor = mihon.domain.reader.session.ReaderPageDescriptor(
                0,
                url = "/resolve",
                imageUrl = "https://fixture.invalid/image".takeIf { site == "response" },
            )
            val store = DesktopReaderEncodedPageStore(tempDir.resolve("compat-$site"))
            store.beginSession(emptySet())
            val events = mutableListOf<ReaderPageMaterializeEvent>()
            val result = CanonicalReaderMaterializeExecutor.materializePage(
                ReaderPageFetchRequest(ReaderPageId(ReaderChapterId(1L), 0), 1L, descriptor.url, descriptor.imageUrl),
                DesktopReaderPageFetchPort(
                    context(),
                    descriptor,
                    FakeDesktopSourceManager(listOf(source)),
                    NetworkHelper(client),
                    store,
                ),
            ) {
                events += it
                true
            }
            val error = assertInstanceOf(
                AppError.ExtensionIncompatible::class.java,
                assertInstanceOf(ReaderPageMaterializeResult.Failed::class.java, result).error,
            )
            val typed =
                assertInstanceOf(eu.kanade.tachiyomi.network.SourceCompatibilityException::class.java, error.cause)
            assertTrue(typed.inspectSourceFailure().causes.any { it === failure })
            assertEquals(
                if (site == "url") {
                    eu.kanade.tachiyomi.network.SourceOperationPhase.IMAGE_URL
                } else {
                    eu.kanade.tachiyomi.network.SourceOperationPhase.IMAGE_REQUEST
                },
                typed.phase,
            )
            assertFalse(events.any { it is ReaderPageMaterializeEvent.Ready })
            assertTrue(store.diagnostics().refs.isEmpty())
            client.dispatcher.executorService.shutdownNow()
            client.connectionPool.evictAll()
        }
    }

    @Test
    fun `failed encoded write removes partial bytes before retry lookup`() = runTest {
        val store = DesktopReaderEncodedPageStore(tempDir.resolve("encoded-partial"), maxBytes = 1_000_000L)
        store.beginSession(emptySet())
        val ref = store.cacheRef(ReaderPageId(ReaderChapterId(1L), 0), "partial")
        val destination = store.destinationFile(ref)

        val failure = runCatching {
            store.store(ref) {
                store.destinationFile(ref).writeBytes(byteArrayOf(1, 2, 3))
                error("interrupted")
            }
        }.exceptionOrNull()

        assertInstanceOf(IllegalStateException::class.java, failure)
        assertFalse(destination.exists())
        assertFalse(store.contains(ref))
    }

    @Test
    fun `empty encoded write is rejected instead of publishing a ready blank page`() = runTest {
        val store = DesktopReaderEncodedPageStore(tempDir.resolve("encoded-empty"), maxBytes = 1_000_000L)
        store.beginSession(emptySet())
        val ref = store.cacheRef(ReaderPageId(ReaderChapterId(1L), 0), "empty")
        val destination = store.destinationFile(ref)

        val failure = runCatching {
            store.store(ref) {
                store.destinationFile(ref).writeBytes(byteArrayOf())
                0L
            }
        }.exceptionOrNull()

        assertInstanceOf(IllegalStateException::class.java, failure)
        assertFalse(destination.exists())
        assertFalse(store.contains(ref))
    }

    @Test
    fun `recorded cache hit with a missing entity refetches through the production port`() = runTest {
        MockWebServer().use { server ->
            server.start()
            val bytes = pngBytes(Color.CYAN)
            server.enqueue(MockResponse.Builder().body(Buffer().write(bytes)).build())
            val source = PageSource(emptyList(), OkHttpClient())
            val sourceManager = FakeDesktopSourceManager(listOf(source))
            val store = DesktopReaderEncodedPageStore(
                tempDir.resolve("encoded-missing-entity"),
                maxBytes = 1_000_000L,
            )
            store.beginSession(emptySet())
            val request = ReaderPageFetchRequest(
                pageId = ReaderPageId(ReaderChapterId(1L), 0),
                generation = 1L,
                url = "/page/0",
                imageUrl = server.url("/page-0.png").toString(),
            )
            val staleRef = store.cacheRef(request.pageId, requireNotNull(request.imageUrl))
            store.store(staleRef) {
                store.destinationFile(staleRef).writeBytes(byteArrayOf(1, 2, 3))
                3L
            }
            assertTrue(store.contains(staleRef), "The store index must first observe the cached entity")
            assertTrue(store.destinationFile(staleRef).delete(), "The fixture must remove only the cached entity")

            val result = CanonicalReaderMaterializeExecutor.materializePage(
                request = request,
                port = DesktopReaderPageFetchPort(
                    context = context(),
                    descriptor = mihon.domain.reader.session.ReaderPageDescriptor(
                        sourcePageIndex = 0,
                        url = request.url,
                        imageUrl = request.imageUrl,
                    ),
                    sourceManager = sourceManager,
                    networkHelper = NetworkHelper(source.httpClient),
                    encodedPageStore = store,
                ),
                publish = { true },
            )

            val ready = assertInstanceOf(ReaderPageMaterializeResult.Ready::class.java, result)
            assertEquals(staleRef, ready.encodedPageRef)
            assertArrayEquals(bytes, store.read(staleRef))
            assertEquals(1, server.requestCount)
        }
    }

    @Test
    fun `concurrent reader stores share staging quota and active ref leases`() = runTest {
        val cacheDirectory = tempDir.resolve("encoded-concurrent-readers")
        val coordinator = DesktopReaderEncodedPageStoreCoordinator(cacheDirectory, maxBytes = 6L)
        val firstStore = coordinator.openSessionStore()
        val secondStore = coordinator.openSessionStore()
        firstStore.beginSession(emptySet())
        val firstRef = firstStore.cacheRef(ReaderPageId(ReaderChapterId(1L), 0), "first-active")
        val writerStarted = CompletableDeferred<Unit>()
        val finishWriter = CompletableDeferred<Unit>()
        val firstWrite = async {
            firstStore.store(firstRef) {
                firstStore.destinationFile(firstRef).writeBytes(byteArrayOf(1, 2, 3, 4))
                writerStarted.complete(Unit)
                finishWriter.await()
                firstStore.destinationFile(firstRef).length()
            }
        }
        writerStarted.await()

        secondStore.beginSession(emptySet())
        finishWriter.complete(Unit)
        assertInstanceOf(EncodedPageStoreWriteResult.Stored::class.java, firstWrite.await())
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), firstStore.read(firstRef))

        val secondRef = secondStore.cacheRef(ReaderPageId(ReaderChapterId(2L), 0), "second-active")
        val blockedByFirstLease = secondStore.store(secondRef) {
            secondStore.destinationFile(secondRef).writeBytes(byteArrayOf(5, 6, 7, 8))
            secondStore.destinationFile(secondRef).length()
        }
        assertInstanceOf(EncodedPageStoreWriteResult.RejectedQuota::class.java, blockedByFirstLease)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), firstStore.read(firstRef))

        firstStore.endSession()
        val storedAfterLeaseRelease = secondStore.store(secondRef) {
            secondStore.destinationFile(secondRef).writeBytes(byteArrayOf(5, 6, 7, 8))
            secondStore.destinationFile(secondRef).length()
        }
        assertInstanceOf(EncodedPageStoreWriteResult.Stored::class.java, storedAfterLeaseRelease)
        assertFalse(firstStore.contains(firstRef))
        assertArrayEquals(byteArrayOf(5, 6, 7, 8), secondStore.read(secondRef))
        secondStore.endSession()
    }

    @Test
    fun `a new store instance reconciles prior cache bytes and enforces one cross-session quota`() = runTest {
        val cacheDirectory = tempDir.resolve("encoded-cross-session")
        val firstStore = DesktopReaderEncodedPageStore(cacheDirectory, maxBytes = 6L)
        firstStore.beginSession(emptySet())
        val firstRef = firstStore.cacheRef(ReaderPageId(ReaderChapterId(1L), 0), "first")
        val firstDestination = firstStore.destinationFile(firstRef)
        firstStore.store(firstRef) {
            firstStore.destinationFile(firstRef).writeBytes(byteArrayOf(1, 2, 3, 4))
            firstStore.destinationFile(firstRef).length()
        }
        firstStore.endSession()

        val secondStore = DesktopReaderEncodedPageStore(cacheDirectory, maxBytes = 6L)
        val restored = secondStore.beginSession(emptySet())
        assertEquals(setOf(firstRef), restored.availableRefs)
        assertEquals(4L, secondStore.diagnostics().usedBytes)

        val secondRef = secondStore.cacheRef(ReaderPageId(ReaderChapterId(2L), 0), "second")
        val secondDestination = secondStore.destinationFile(secondRef)
        secondStore.store(secondRef) {
            secondStore.destinationFile(secondRef).writeBytes(byteArrayOf(5, 6, 7, 8))
            secondStore.destinationFile(secondRef).length()
        }

        assertFalse(firstDestination.exists())
        assertTrue(secondDestination.isFile)
        assertEquals(setOf(secondRef), secondStore.diagnostics().refs)
        assertEquals(4L, secondStore.diagnostics().usedBytes)
    }

    @Test
    fun `replacement bytes stay invisible until one atomic commit`() = runTest {
        val cacheDirectory = tempDir.resolve("encoded-atomic")
        val store = DesktopReaderEncodedPageStore(cacheDirectory, maxBytes = 1_000_000L)
        store.beginSession(emptySet())
        val ref = store.cacheRef(ReaderPageId(ReaderChapterId(1L), 0), "atomic")
        val original = "committed-original".toByteArray()
        val replacement = "committed-replacement".toByteArray()
        store.store(ref) {
            store.destinationFile(ref).writeBytes(original)
            original.size.toLong()
        }
        val writerStarted = CompletableDeferred<Unit>()
        val finishWriter = CompletableDeferred<Unit>()

        val write = async {
            store.store(ref) {
                val staging = store.destinationFile(ref)
                staging.writeBytes("partial".toByteArray())
                writerStarted.complete(Unit)
                finishWriter.await()
                staging.writeBytes(replacement)
                staging.length()
            }
        }
        writerStarted.await()
        try {
            assertArrayEquals(original, store.read(ref))
        } finally {
            finishWriter.complete(Unit)
        }
        write.await()

        assertArrayEquals(replacement, store.read(ref))
        assertTrue(cacheDirectory.listFiles().orEmpty().none { it.name.endsWith(".part") })
    }

    @Test
    fun `same ref has one writer and cancelling a stale writer cannot delete the committed file`() = runTest {
        val cacheDirectory = tempDir.resolve("encoded-single-writer")
        val store = DesktopReaderEncodedPageStore(cacheDirectory, maxBytes = 1_000_000L)
        store.beginSession(emptySet())
        val ref = store.cacheRef(ReaderPageId(ReaderChapterId(1L), 0), "single-writer")
        val original = "original".toByteArray()
        val current = "current".toByteArray()
        store.store(ref) {
            store.destinationFile(ref).writeBytes(original)
            original.size.toLong()
        }
        val staleStarted = CompletableDeferred<Unit>()
        val currentStarted = CompletableDeferred<Unit>()
        val stale = async {
            store.store(ref) {
                store.destinationFile(ref).writeBytes("stale-partial".toByteArray())
                staleStarted.complete(Unit)
                awaitCancellation()
            }
        }
        staleStarted.await()
        val currentWrite = async {
            store.store(ref) {
                currentStarted.complete(Unit)
                store.destinationFile(ref).writeBytes(current)
                current.size.toLong()
            }
        }
        runCurrent()

        assertFalse(currentStarted.isCompleted)
        assertArrayEquals(original, store.read(ref))
        stale.cancelAndJoin()
        currentWrite.await()

        assertArrayEquals(current, store.read(ref))
        assertTrue(cacheDirectory.listFiles().orEmpty().none { it.name.endsWith(".part") })
    }

    @Test
    fun `download and local directory page lists expose ready encoded refs without copying`() = runTest {
        val downloadProvider = DesktopDownloadProvider(tempDir.resolve("downloads"))
        val downloaded = downloadProvider.chapterDownloadDir(42L, "Manga", "Chapter 1")
            .resolve("001.png")
            .also { file ->
                file.parentFile.mkdirs()
                file.writeBytes(pngBytes(Color.RED))
            }
        val local = tempDir.resolve("local/Chapter 2/001.png")
            .also { file ->
                file.parentFile.mkdirs()
                file.writeBytes(pngBytes(Color.BLUE))
            }
        val sourceManager = FakeDesktopSourceManager(emptyList())

        val downloadedPort = DesktopReaderChapterContentPort(
            context = context(chapterId = 1L),
            downloadProvider = downloadProvider,
            sourceManager = sourceManager,
        )
        val downloadedPages = downloadedPort.loadChapterContent(
            ReaderChapterContentRequest(ReaderChapterId(1L), generation = 1L),
        )
        val localPort = DesktopReaderChapterContentPort(
            context = context(chapterId = 2L, localChapterPath = local.parentFile.absolutePath),
            downloadProvider = downloadProvider,
            sourceManager = sourceManager,
        )
        val localPages = localPort.loadChapterContent(
            ReaderChapterContentRequest(ReaderChapterId(2L), generation = 1L),
        )

        assertEquals(ReaderPageLoadState.Ready, downloadedPages.single().initialLoadState)
        assertEquals(downloaded.toURI().toString(), downloadedPages.single().encodedPageRef?.value)
        assertTrue(downloadedPort.chapterDownloaded == true)
        assertEquals(ReaderPageLoadState.Ready, localPages.single().initialLoadState)
        assertEquals(local.toURI().toString(), localPages.single().encodedPageRef?.value)
        assertTrue(localPort.chapterDownloaded == true)
    }

    @Test
    fun `archive page is materialized per page into the shared encoded store`() = runTest {
        val bytes = pngBytes(Color.GREEN)
        val archive = tempDir.resolve("chapter.cbz")
        ZipOutputStream(archive.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("pages/001.png"))
            zip.write(bytes)
            zip.closeEntry()
        }
        val downloadProvider = DesktopDownloadProvider(tempDir.resolve("downloads"))
        val sourceManager = FakeDesktopSourceManager(emptyList())
        val context = context(chapterId = 3L, localChapterPath = archive.absolutePath)
        val adapter = DesktopReaderContentAdapter()
        val descriptor = DesktopReaderChapterContentPort(
            context,
            downloadProvider,
            sourceManager,
            contentAdapter = adapter,
        )
            .loadChapterContent(ReaderChapterContentRequest(ReaderChapterId(3L), generation = 1L))
            .single()
        val store = DesktopReaderEncodedPageStore(tempDir.resolve("encoded"), maxBytes = 1_000_000L)
        store.beginSession(emptySet())
        val events = mutableListOf<ReaderPageMaterializeEvent>()

        val result = CanonicalReaderMaterializeExecutor.materializePage(
            request = ReaderPageFetchRequest(
                pageId = ReaderPageId(ReaderChapterId(3L), 0),
                generation = 1L,
                url = descriptor.url,
                imageUrl = descriptor.imageUrl,
            ),
            port = DesktopReaderPageFetchPort(
                context = context,
                descriptor = descriptor,
                sourceManager = sourceManager,
                networkHelper = NetworkHelper(OkHttpClient()),
                encodedPageStore = store,
                contentAdapter = adapter,
            ),
            publish = {
                events += it
                true
            },
        )

        val ready = assertInstanceOf(ReaderPageMaterializeResult.Ready::class.java, result)
        assertArrayEquals(bytes, store.read(ready.encodedPageRef))
        assertEquals(
            listOf(
                ReaderPageMaterializeEvent.ResolvingImage,
                ReaderPageMaterializeEvent.Downloading(ready.imageUrl),
                ReaderPageMaterializeEvent.Ready(ready.imageUrl, ready.encodedPageRef),
            ),
            events,
        )
        adapter.close()
    }

    @Test
    fun `activating another chapter releases the previous archive lease`() = runTest {
        val first = createZipNamed(tempDir.resolve("first.cbz"), "001.png", pngBytes(Color.RED))
        val second = createZipNamed(tempDir.resolve("second.cbz"), "001.png", pngBytes(Color.BLUE))
        val sourceManager = FakeDesktopSourceManager(emptyList())
        val factory = DesktopReaderRuntimeFactory(
            prefs = ReaderPreferences(),
            downloadProvider = DesktopDownloadProvider(tempDir.resolve("downloads-lease")),
            sourceManager = sourceManager,
            networkHelper = NetworkHelper(OkHttpClient()),
            progressTracker = mockk<ReaderProgressTracker>(relaxed = true),
            mangaRepository = null,
            encodedCacheDirectory = tempDir.resolve("encoded-lease"),
        )
        val firstContext = context(chapterId = 31L, localChapterPath = first.absolutePath)
        val runtime = factory.createRuntime(firstContext, this)
        try {
            advanceUntilIdle()
            assertTrue(runtime.contentAdapter.hasArchiveLease(31L))

            runtime.session.activate(context(chapterId = 32L, localChapterPath = second.absolutePath))
            advanceUntilIdle()

            assertFalse(runtime.contentAdapter.hasArchiveLease(31L))
            assertTrue(runtime.contentAdapter.hasArchiveLease(32L))
            assertTrue(first.delete(), "Chapter release must close the previous archive before reader exit")
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `production page list rejects late switch and close results`() = runTest {
        val oldEntered = CompletableDeferred<Unit>()
        val releaseOld = CompletableDeferred<Unit>()
        val oldReturned = CompletableDeferred<Unit>()
        val closingEntered = CompletableDeferred<Unit>()
        val releaseClosing = CompletableDeferred<Unit>()
        val closingReturned = CompletableDeferred<Unit>()
        val events = CopyOnWriteArrayList<ReaderIoEvent>()
        val source = GatedPageListSource(
            gates = mapOf(
                "/chapter/1" to PageListGate(oldEntered, releaseOld, oldReturned),
                "/chapter/3" to PageListGate(closingEntered, releaseClosing, closingReturned),
            ),
        )
        val factory = DesktopReaderRuntimeFactory(
            prefs = ReaderPreferences(),
            downloadProvider = DesktopDownloadProvider(tempDir.resolve("downloads-late-page-list")),
            sourceManager = FakeDesktopSourceManager(listOf(source)),
            networkHelper = NetworkHelper(OkHttpClient()),
            progressTracker = mockk<ReaderProgressTracker>(relaxed = true),
            mangaRepository = null,
            encodedCacheDirectory = tempDir.resolve("encoded-late-page-list"),
            readerIoProbe = ReaderIoProbe(events::add),
            readerMonotonicClock = ReaderMonotonicClock { events.size.toLong() },
        )
        val runtime = factory.createRuntime(context(chapterId = 1L), this)
        try {
            oldEntered.await()
            runtime.session.activate(context(chapterId = 2L))
            withTimeout(5_000) {
                while (
                    events.none {
                        it.type == ReaderIoEventType.PAGE_LIST_READY && it.chapterId == ReaderChapterId(2L)
                    }
                ) {
                    runCurrent()
                }
            }

            releaseOld.complete(Unit)
            oldReturned.await()
            runCurrent()
            assertTrue(
                events.none {
                    it.type == ReaderIoEventType.PAGE_LIST_READY && it.chapterId == ReaderChapterId(1L)
                },
            )
            assertEquals(ReaderChapterId(2L), runtime.session.state.value.snapshot.activeChapter.id)

            runtime.session.activate(context(chapterId = 3L))
            closingEntered.await()
            runtime.close()
            releaseClosing.complete(Unit)
            closingReturned.await()
            runCurrent()
            assertTrue(
                events.none {
                    it.type == ReaderIoEventType.PAGE_LIST_READY && it.chapterId == ReaderChapterId(3L)
                },
            )
        } finally {
            releaseOld.complete(Unit)
            releaseClosing.complete(Unit)
            runtime.close()
        }
    }

    @Test
    fun `online Test Mode source reaches local image route through production network client`() = runTest {
        val server = embeddedServer(CIO, host = "127.0.0.1", port = 0) { testHttpServer() }.start()
        val port = server.resolvedConnectors().single().port
        val controller = ReaderTestModeController(baseUrl = "http://127.0.0.1:$port")
        ReaderIoTestModeBridge.install(controller)
        val network = DesktopNetworkHelper(
            cacheDir = tempDir.resolve("network-cache"),
            cookieStorageFile = tempDir.resolve("cookies.json"),
            globalMode = GlobalNetworkMode.SYSTEM,
        )
        try {
            val fixture = controller.prepareFixture(
                ReaderTestFixtureSpec(ReaderTestFixtureSource.ONLINE, 3, 600, 900, ReaderTestImageFormat.JPEG),
                mangaId = 4201L,
                chapterId = 420101L,
                chapterTitle = "Chapter 1",
            )
            val sourceManager = FakeDesktopSourceManager(listOf(controller.onlineSource))
            val context = context(chapterId = fixture.chapterId, sourceId = fixture.sourceId).copy(
                chapterUrl = fixture.chapterUrl,
                mangaTitle = fixture.mangaTitle,
                mangaId = 4201L,
            )
            val descriptor = DesktopReaderChapterContentPort(
                context,
                DesktopDownloadProvider(tempDir.resolve("downloads-test-mode")),
                sourceManager,
            ).loadChapterContent(ReaderChapterContentRequest(ReaderChapterId(fixture.chapterId), 1L)).first()
            val store = DesktopReaderEncodedPageStore(tempDir.resolve("encoded-test-mode"), maxBytes = 1_000_000L)
            store.beginSession(emptySet())
            val result = CanonicalReaderMaterializeExecutor.materializePage(
                ReaderPageFetchRequest(
                    ReaderPageId(ReaderChapterId(fixture.chapterId), 0),
                    generation = 1L,
                    url = descriptor.url,
                    imageUrl = descriptor.imageUrl,
                ),
                DesktopReaderPageFetchPort(
                    context,
                    descriptor,
                    sourceManager,
                    NetworkHelper(network.client, sourceClientProvider = network::clientForSource),
                    store,
                ),
                publish = { true },
            )

            assertInstanceOf(ReaderPageMaterializeResult.Ready::class.java, result)
            assertEquals(1, controller.onlineImageRequestCount())
        } finally {
            network.close()
            ReaderIoTestModeBridge.clear(controller)
            controller.close()
            server.stop(0, 0)
        }
    }

    @Test
    fun `rotating photo CDN reuses the same file but refresh still uses the current source URL`() = runTest {
        MockWebServer().use { server ->
            server.start()
            val firstBytes = pngBytes(Color.BLUE)
            val refreshed = pngBytes(Color.RED)
            listOf(firstBytes, refreshed, refreshed).forEach {
                server.enqueue(MockResponse.Builder().body(Buffer().write(it)).build())
            }
            val urls = CopyOnWriteArrayList<String>()
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                urls.add(chain.request().url.toString())
                chain.proceed(chain.request().newBuilder().url(server.url("/image")).build())
            }.build()
            val source = PageSource(emptyList(), client, id = 6286738698187452081L)
            val manager = FakeDesktopSourceManager(listOf(source))
            val context = context(sourceId = source.id).copy(chapterUrl = "/photo/1234567/")
            val directory = tempDir.resolve("rotating")
            val pageId = ReaderPageId(ReaderChapterId(context.chapterId), 26)
            val first = "https://cdn-msp3.jmdanjonproxy.vip/media/photos/1234567/00027.webp?t=1799012345"
            val next = first.replace("cdn-msp3.jmdanjonproxy.vip", "cdn-msp.jmapiproxy3.cc")
            val numbered = next.replace("cdn-msp.", "cdn-msp3.")
            val provider = first.replace("cdn-msp3.jmdanjonproxy.vip", "tencent.jmdanjonproxy.xyz")
            suspend fun read(url: String, refresh: Boolean = false): ByteArray? {
                val store = DesktopReaderEncodedPageStore(directory)
                store.beginSessionFast(emptySet())
                try {
                    val descriptor = ReaderPageDescriptor(26, imageUrl = url)
                    val port = DesktopReaderPageFetchPort(context, descriptor, manager, NetworkHelper(client), store)
                    val ready = CanonicalReaderMaterializeExecutor.materializePage(
                        ReaderPageFetchRequest(pageId, 1L, descriptor.url, url),
                        port,
                        forceRefresh = refresh,
                        publish = { true },
                    ) as ReaderPageMaterializeResult.Ready
                    assertEquals(url, ready.imageUrl)
                    return store.read(ready.encodedPageRef)
                } finally {
                    store.endSession()
                }
            }
            assertArrayEquals(firstBytes, read(first))
            assertArrayEquals(firstBytes, read(numbered))
            assertArrayEquals(firstBytes, read(provider))
            assertArrayEquals(firstBytes, read(next))
            assertArrayEquals(refreshed, read(next, refresh = true))
            assertArrayEquals(refreshed, read(first))
            assertEquals(listOf(first, next), urls)
            assertEquals(2, server.requestCount)
            assertEquals(1, directory.listFiles().orEmpty().size)
        }
    }

    @Test
    fun `old photo cache survives mirror changes only for the same unsigned page and version`() = runTest {
        val original = "https://cdn-msp2.jmdanjonproxy.vip/media/photos/1234567/00013.webp?t=1799012345"
        val next = original.replace("cdn-msp2.jmdanjonproxy.vip", "cdn-msp.jmdanjonproxy.xyz")
        val pageId = ReaderPageId(ReaderChapterId(1L), 12)
        val store = DesktopReaderEncodedPageStore(tempDir.resolve("old-cache"))
        store.beginSession(emptySet())
        val legacy = store.cacheRef(pageId, original)
        store.store(legacy) {
            store.destinationFile(legacy).apply { writeBytes(pngBytes(Color.GREEN)) }.length()
        }
        val context = context(sourceId = 6286738698187452081L).copy(chapterUrl = "/photo/1234567/")
        suspend fun lookup(url: String, chapter: DesktopReaderChapterContext = context) =
            DesktopReaderPageFetchPort(
                chapter,
                ReaderPageDescriptor(12, imageUrl = url),
                FakeDesktopSourceManager(emptyList()),
                NetworkHelper(OkHttpClient()),
                store,
            ).findEncodedPage(ReaderPageFetchRequest(pageId, 1L, "", url))
        assertEquals(legacy, lookup(next))
        assertEquals(legacy, lookup(next.replace("cdn-msp.", "cdn-msp4.")))
        assertEquals(legacy, lookup(next.replace("cdn-msp.", "tencent.")))
        assertNull(lookup(next.replace("cdn-msp.", "tencent.").replace("xyz", "xyz.example")))
        assertNull(lookup(next.replace("cdn-msp.", "cdn-msp4.extra.")))
        assertNull(lookup(next.replace("cdn-msp.", "cdn-msp-test.")))
        assertNull(lookup(next.replace("cdn-msp.", "other.")))
        assertNull(lookup(next.replace("cdn-msp.", "cdn-msp4.").replace("xyz", "xyz.example")))
        assertNull(lookup(next, context.copy(sourceId = 42L)))
        assertNull(lookup(next, context.copy(chapterUrl = "/photo/7654321/")))
        assertNull(lookup(next.replace("xyz", "xyz.example")))
        assertNull(lookup(next.replace("https:", "http:")))
        assertNull(lookup(next.replace("00013", "00014")))
        assertNull(lookup(next.replace("1799012345", "1799012346")))
        assertNull(lookup("$next&quality=low"))
        assertNull(lookup("$next&signature=expired"))
        store.endSession()
    }

    @Test
    fun `retry starts before a stalled response body releases the same cache writer`() = runBlocking {
        MockWebServer().use { server ->
            val reading = CompletableDeferred<Unit>()
            val bytes = pngBytes(Color.BLUE)
            server.enqueue(
                MockResponse.Builder().body(Buffer().write(bytes)).throttleBody(60, 5, TimeUnit.SECONDS).build(),
            )
            server.enqueue(MockResponse.Builder().body(Buffer().write(bytes)).build())
            server.start()
            val client = OkHttpClient.Builder().eventListener(object : okhttp3.EventListener() {
                override fun responseBodyStart(call: okhttp3.Call) {
                    reading.complete(Unit)
                }
            }).build()
            val source = ImageRequestHttpSource(server.url("/").toString(), client)
            val manager = FakeDesktopSourceManager(listOf(source))
            val page = ReaderPageDescriptor(0, imageUrl = server.url("/slow").toString())
            val store = DesktopReaderEncodedPageStore(tempDir.resolve("retry-body"))
            val session = DesktopReaderSession(
                context(sourceId = source.id),
                ReaderSessionCore(ReaderChapterId(1L), "retry-body"),
                store,
                DesktopReaderChapterContentPortFactory { _, _ -> ReaderChapterContentPort { listOf(page) } },
                DesktopReaderPageFetchPortFactory { context, descriptor ->
                    DesktopReaderPageFetchPort(context, descriptor, manager, NetworkHelper(client), store)
                },
                DesktopReaderProgressPort { _, _ -> },
                parentScope = this,
            )
            try {
                session.start()
                withTimeout(8_000) {
                    val id = session.state.first { it.snapshot.activeChapter.pages.isNotEmpty() }
                        .snapshot.activeChapter.pages.single().id
                    session.scheduleViewportWithoutProgress(setOf(id), id)
                    reading.await()
                    session.retryPage(id)
                    val ready = withTimeout(2_000) {
                        session.state.first {
                            it.snapshot.activeChapter.pages.single().loadState == ReaderPageLoadState.Ready
                        }
                    }.snapshot.activeChapter.pages.single()
                    assertEquals(1L, ready.attemptGeneration)
                    assertEquals(2, server.requestCount)
                    assertArrayEquals(bytes, store.read(requireNotNull(ready.encodedPageRef)))
                }
            } finally {
                session.close()
            }
        }
    }

    @Test
    fun `nearby network waits for both visible pages while nearby cache can complete`() = runBlocking {
        val release = CountDownLatch(1)
        val paths = CopyOnWriteArrayList<String>()
        val bytes = pngBytes(Color.BLUE)
        MockWebServer().use { server ->
            server.dispatcher = object : mockwebserver3.Dispatcher() {
                override fun dispatch(request: mockwebserver3.RecordedRequest): MockResponse {
                    val path = request.url.encodedPath
                    paths.add(path)
                    if (path == "/1") check(release.await(10, TimeUnit.SECONDS))
                    return MockResponse.Builder().body(Buffer().write(bytes)).build()
                }
            }
            server.start()
            val client = OkHttpClient()
            val source = ImageRequestHttpSource(server.url("/").toString(), client)
            val manager = FakeDesktopSourceManager(listOf(source))
            val pages = List(4) { ReaderPageDescriptor(it, imageUrl = server.url("/$it").toString()) }
            val store = DesktopReaderEncodedPageStore(tempDir.resolve("nearby"))
            val chapterId = ReaderChapterId(1L)
            val cached = store.cacheRef(ReaderPageId(chapterId, 2), requireNotNull(pages[2].imageUrl))
            store.beginSession(emptySet())
            store.store(cached) { store.destinationFile(cached).apply { writeBytes(bytes) }.length() }
            store.endSession()
            val session = DesktopReaderSession(
                context(sourceId = source.id),
                ReaderSessionCore(
                    chapterId,
                    "nearby",
                    ReaderRequestScheduler(ReaderSchedulerPolicy(nearbyForward = 2, maxConcurrentRequests = 3)),
                ),
                store,
                DesktopReaderChapterContentPortFactory { _, _ -> ReaderChapterContentPort { pages } },
                DesktopReaderPageFetchPortFactory { context, descriptor ->
                    DesktopReaderPageFetchPort(context, descriptor, manager, NetworkHelper(client), store)
                },
                DesktopReaderProgressPort { _, _ -> },
                parentScope = this,
            )
            try {
                session.start()
                withTimeout(8_000) {
                    val visible = session.state.first { it.snapshot.activeChapter.pages.size == 4 }
                        .snapshot.activeChapter.pages.take(2).map { it.id }
                    session.scheduleViewportWithoutProgress(visible.toSet(), visible.last())
                    session.state.first { state ->
                        val current = state.snapshot.activeChapter.pages
                        current[0].loadState == ReaderPageLoadState.Ready && current[2].encodedPageRef == cached
                    }
                    while ("/1" !in paths) kotlinx.coroutines.delay(5)
                    assertNull(
                        kotlinx.coroutines.withTimeoutOrNull(500) {
                            while ("/3" !in paths) kotlinx.coroutines.delay(5)
                            paths.toList()
                        },
                        "prefetch reached HTTP before the slow visible page finished",
                    )
                    release.countDown()
                    session.state.first { state ->
                        state.snapshot.activeChapter.pages.all { it.loadState == ReaderPageLoadState.Ready }
                    }
                    assertEquals(listOf("/0", "/1", "/3"), paths.sorted())
                }
            } finally {
                release.countDown()
                session.close()
            }
        }
    }

    @Test
    fun `online page uses source client and headers then decode reads the same encoded ref`() = runTest {
        MockWebServer().use { server ->
            server.start()
            val bytes = pngBytes(Color.MAGENTA)
            server.enqueue(MockResponse.Builder().body(Buffer().write(bytes)).build())
            var sourceRequests = 0
            val sourceClient = OkHttpClient.Builder().addInterceptor { chain ->
                sourceRequests++
                assertEquals("reader-test", chain.request().header("Referer"))
                chain.proceed(chain.request())
            }.build()
            val source = PageSource(
                pages = listOf(Page(0, imageUrl = server.url("/001.png").toString())),
                httpClient = sourceClient,
            )
            val fallback = OkHttpClient.Builder().addInterceptor {
                error("The global fallback client must not fetch an extension page")
            }.build()
            val networkHelper = NetworkHelper(fallback) { fallback }
            val sourceManager = FakeDesktopSourceManager(listOf(source))
            val context = context(chapterId = 4L)
            val onlinePort = DesktopReaderChapterContentPort(
                context,
                DesktopDownloadProvider(tempDir.resolve("downloads")),
                sourceManager,
            )
            val descriptor = onlinePort.loadChapterContent(
                ReaderChapterContentRequest(ReaderChapterId(4L), 1L),
            ).single()
            assertFalse(onlinePort.chapterDownloaded == true)
            val store = DesktopReaderEncodedPageStore(tempDir.resolve("encoded"), maxBytes = 1_000_000L)
            store.beginSession(emptySet())

            val result = CanonicalReaderMaterializeExecutor.materializePage(
                ReaderPageFetchRequest(ReaderPageId(ReaderChapterId(4L), 0), 1L, descriptor.url, descriptor.imageUrl),
                DesktopReaderPageFetchPort(context, descriptor, sourceManager, networkHelper, store),
                publish = { true },
            )

            val ready = assertInstanceOf(ReaderPageMaterializeResult.Ready::class.java, result)
            assertEquals(1, sourceRequests)
            assertNull(ready.encodedPageProvenance)
            assertArrayEquals(bytes, store.read(ready.encodedPageRef))
            val contentOwner = DesktopReaderPageContentOwner(
                scope = this,
                encodedPageReader = store::read,
                ioReporter = ReaderIoReporter(ReaderIoProbe {}, ReaderMonotonicClock { 0L }),
            )
            val pipeline = DesktopReaderPageImagePipeline(
                scope = this,
                pageContentOwner = contentOwner,
                ioReporter = ReaderIoReporter(ReaderIoProbe {}, ReaderMonotonicClock { 0L }),
            )
            try {
                val lease = requireNotNull(
                    pipeline.acquire(
                        ReaderPageDecodeKey(
                            contentKey = ReaderPageContentOpenRequest(
                                pageId = ReaderPageId(ReaderChapterId(4L), 0),
                                generation = 1L,
                                encodedPageRef = ready.encodedPageRef,
                            ),
                            purpose = PageDecodePurpose.FULL_PAGE,
                            maxWidth = 2_048,
                            maxHeight = 2_048,
                        ),
                    ),
                )
                lease.close()
            } finally {
                pipeline.close()
                contentOwner.close()
            }
        }
    }

    @Test
    fun `online page executes the source image request method body and per-page headers`() = runTest {
        MockWebServer().use { server ->
            server.start()
            val bytes = pngBytes(Color.ORANGE)
            server.enqueue(MockResponse.Builder().body(Buffer().write(bytes)).build())
            val source = ImageRequestHttpSource(
                baseUrl = server.url("/").toString().removeSuffix("/"),
                httpClient = OkHttpClient(),
            )
            val sourceManager = FakeDesktopSourceManager(listOf(source))
            val readerContext = context(chapterId = 5L, sourceId = source.id)
            val descriptor = mihon.domain.reader.session.ReaderPageDescriptor(
                sourcePageIndex = 0,
                url = "page-token-5",
                imageUrl = server.url("/protected-image").toString(),
            )
            val store = DesktopReaderEncodedPageStore(tempDir.resolve("encoded-image-request"), maxBytes = 1_000_000L)
            store.beginSession(emptySet())

            val result = CanonicalReaderMaterializeExecutor.materializePage(
                ReaderPageFetchRequest(
                    ReaderPageId(ReaderChapterId(5L), 0),
                    generation = 1L,
                    url = descriptor.url,
                    imageUrl = descriptor.imageUrl,
                ),
                DesktopReaderPageFetchPort(
                    readerContext,
                    descriptor,
                    sourceManager,
                    NetworkHelper(source.httpClient),
                    store,
                ),
                publish = { true },
            )

            assertInstanceOf(ReaderPageMaterializeResult.Ready::class.java, result)
            val request = server.takeRequest()
            assertEquals("POST", request.method)
            assertEquals("page-token-5", request.headers["X-Page-Token"])
            assertEquals("source-default", request.headers["X-Source-Default"])
            assertEquals("signed-image-body", request.body?.utf8())
        }
    }

    @Test
    fun `child loaded source executes reflective getImage with its request semantics`() = runTest {
        val fixtureClassName = "readerfixture.ReflectiveImageSource"
        val classResource = fixtureClassName.replace('.', '/') + ".class"
        val extensionJar = tempDir.resolve("reflective-image-source.jar")
        JarOutputStream(extensionJar.outputStream()).use { output ->
            output.putNextEntry(JarEntry(classResource))
            requireNotNull(javaClass.classLoader.getResourceAsStream(classResource)).use { it.copyTo(output) }
            output.closeEntry()
        }

        ExtensionClassLoader(extensionJar.toURI().toURL(), javaClass.classLoader).use { classLoader ->
            val source = classLoader.loadClass(
                fixtureClassName,
            ).getDeclaredConstructor().newInstance() as CatalogueSource
            assertSame(classLoader, source.javaClass.classLoader)
            assertFalse(source is HttpSource)
            MockWebServer().use { server ->
                server.start()
                server.enqueue(MockResponse.Builder().body(Buffer().write(pngBytes(Color.MAGENTA))).build())
                val descriptor = mihon.domain.reader.session.ReaderPageDescriptor(
                    sourcePageIndex = 0,
                    url = "child-page-token",
                    imageUrl = server.url("/child-protected-image").toString(),
                )
                val store = DesktopReaderEncodedPageStore(
                    tempDir.resolve("encoded-child-loader"),
                    maxBytes = 1_000_000L,
                )
                store.beginSession(emptySet())

                val result = CanonicalReaderMaterializeExecutor.materializePage(
                    ReaderPageFetchRequest(
                        ReaderPageId(ReaderChapterId(6L), 0),
                        generation = 1L,
                        url = descriptor.url,
                        imageUrl = descriptor.imageUrl,
                    ),
                    DesktopReaderPageFetchPort(
                        context(chapterId = 6L, sourceId = source.id),
                        descriptor,
                        FakeDesktopSourceManager(listOf(source)),
                        NetworkHelper(OkHttpClient()),
                        store,
                    ),
                    publish = { true },
                )

                assertInstanceOf(ReaderPageMaterializeResult.Ready::class.java, result)
                val request = server.takeRequest()
                assertEquals("POST", request.method)
                assertEquals("child-loader", request.headers["X-Reflection-Bridge"])
                assertEquals("child-page-token", request.headers["X-Page-Token"])
                assertEquals("child-loader-body", request.body?.utf8())
            }
        }
    }

    @Test
    fun `real MangaDex HTTP page parser reaches model with typed failures and chapter retry recovery`() =
        kotlinx.coroutines.runBlocking {
            MockWebServer().use { server ->
                server.start()
                val client = OkHttpClient()
                val baseUrl = server.url("/").toString().trimEnd('/')
                val source = mihon.desktop.source.MangaDexSource(
                    client,
                    kotlinx.serialization.json.Json { ignoreUnknownKeys = true },
                    baseUrl,
                    browserJsonFetcher = null,
                )
                val sourceManager = FakeDesktopSourceManager(listOf(source))
                val responseBase = """{"result":"ok","baseUrl":"$baseUrl","chapter":"""
                val shape = responseBase + """{"hash":"real-hash","data":["001.png"],"dataSaver":[]}}"""
                val empty = responseBase + """{"hash":"real-hash","data":[],"dataSaver":[]}}"""
                val cases = listOf(
                    MockResponse(code = 200, body = empty) to AppError.NoResults.javaClass,
                    MockResponse(code = 200, body = """{"result":"ok","baseUrl":"http://unused.local"}""") to
                        AppError.MalformedData::class.java,
                    MockResponse(
                        code = 401,
                        body = """{"result":"error","errors":[{"status":401,"title":"Unauthorized"}]}""",
                    ) to AppError.Authentication::class.java,
                    MockResponse(
                        code = 403,
                        body = """{"result":"error","errors":[{"status":403,"title":"Forbidden"}]}""",
                    ) to
                        AppError.Forbidden::class.java,
                    MockResponse(
                        code = 429,
                        body = """{"result":"error","errors":[{"status":429,"title":"Too many requests"}]}""",
                    ) to
                        AppError.RateLimited::class.java,
                    MockResponse(
                        code = 500,
                        body = """{"result":"error","errors":[{"status":500,"title":"Internal Server Error"}]}""",
                    ) to
                        AppError.Server::class.java,
                    MockResponse(code = 200, body = """{"result":""") to AppError.MalformedData::class.java,
                )
                cases.forEachIndexed { index, (response, expected) ->
                    server.enqueue(response)
                    val scope = kotlinx.coroutines.CoroutineScope(
                        kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default,
                    )
                    val store = DesktopReaderEncodedPageStore(tempDir.resolve("real-parser-$index"))
                    val readerContext = context(sourceId = source.id)
                    val session = DesktopReaderSession(
                        readerContext,
                        ReaderSessionCore(
                            ReaderChapterId(1),
                            "real-parser-$index",
                            ReaderRequestScheduler(
                                ReaderSchedulerPolicy(nearbyForward = 0, nearbyBackward = 0, maxConcurrentRequests = 1),
                            ),
                        ),
                        store,
                        DesktopReaderChapterContentPortFactory { context, lease ->
                            DesktopReaderChapterContentPort(
                                context,
                                DesktopDownloadProvider(tempDir.resolve("downloads-parser")),
                                sourceManager,
                                leaseGeneration = lease,
                            )
                        },
                        DesktopReaderPageFetchPortFactory { context, descriptor ->
                            DesktopReaderPageFetchPort(context, descriptor, sourceManager, NetworkHelper(client), store)
                        },
                        DesktopReaderProgressPort { _, _ -> },
                        parentScope = scope,
                    )
                    val model = ReaderScreenModel(
                        initialSessionState = session.state.value,
                        onChapterRetry = session::retryChapter,
                        dualPageOverride = false,
                        onViewportLayoutSettled = session::scheduleViewportWithoutProgress,
                    )
                    val mirror = scope.launch { session.state.collect { model.acceptSessionState(it) } }
                    try {
                        session.start()
                        val failed = withTimeout(10_000) {
                            session.state.first { it.snapshot.activeChapter.loadState is ReaderChapterLoadState.Error }
                        }
                        assertInstanceOf(
                            expected,
                            (failed.snapshot.activeChapter.loadState as ReaderChapterLoadState.Error).error,
                        )
                        withTimeout(10_000) {
                            model.state.first { it.session.activeChapter.loadState is ReaderChapterLoadState.Error }
                        }
                        assertEquals(ReaderViewportBody.ERROR, readerViewportBody(model.state.value))
                        server.enqueue(MockResponse(code = 200, body = shape))
                        server.enqueue(
                            MockResponse.Builder().setHeader(
                                "Content-Type",
                                "image/png",
                            ).body(Buffer().write(pngBytes(Color.CYAN))).build(),
                        )
                        model.requestRetry()
                        // The background mirror publishes raw pages before the matching derived viewport location.
                        val materialized = withTimeout(10_000) {
                            model.state.first {
                                it.session.activeChapter.pages.size == 1 &&
                                    it.dualPageIdentity?.generation == it.session.generation &&
                                    it.dualPageLocation?.pageId == it.session.activeChapter.pages.single().id
                            }
                        }
                        val selected = SinglePagedPresentation.present(
                            ReaderPresentationRequest(
                                materialized.session.activeChapter,
                                ReaderDirection.LTR,
                            ),
                        )
                        val selectedUnit = selected.displayUnits.single { it.slots.any { slot -> slot.page != null } }
                        val viewport =
                            requireNotNull(model.beginPagerViewport(selected.visiblePages(selectedUnit.id), false))
                        val recovered = withTimeout(10_000) {
                            session.state.first {
                                it.snapshot.activeChapter.pages.singleOrNull()?.loadState is ReaderPageLoadState.Ready
                            }
                        }
                        withTimeout(10_000) {
                            model.state.first {
                                it.session.activeChapter.pages.singleOrNull()?.loadState is ReaderPageLoadState.Ready
                            }
                        }
                        assertEquals(
                            server.url("/data/real-hash/001.png").toString(),
                            recovered.snapshot.activeChapter.pages.single().imageUrl,
                        )
                        assertEquals(ReaderViewportBody.CONTENT, readerViewportBody(model.state.value))
                        model.releaseDualViewport(viewport)
                        assertEquals("/at-home/server/1", server.takeRequest().url.encodedPath)
                        assertEquals("/at-home/server/1", server.takeRequest().url.encodedPath)
                        assertEquals("/data/real-hash/001.png", server.takeRequest().url.encodedPath)
                    } finally {
                        model.onDispose()
                        session.close()
                        mirror.cancelAndJoin()
                        scope.cancel()
                    }
                }
            }
        }

    @Test
    fun `online failures retain shared empty authentication rate limit server and malformed errors`() = runTest {
        val emptySource = PageSource(emptyList(), OkHttpClient())
        val emptyPort = DesktopReaderChapterContentPort(
            context(),
            DesktopDownloadProvider(tempDir.resolve("downloads")),
            FakeDesktopSourceManager(listOf(emptySource)),
        )
        val empty = CanonicalReaderMaterializeExecutor.materializeChapter(
            ReaderChapterContentRequest(ReaderChapterId(1L), 1L),
            emptyPort,
        )
        assertEquals(AppError.NoResults, (empty as ReaderChapterMaterializeResult.Failed).error)

        MockWebServer().use { server ->
            server.start()
            val responses = listOf(401, 403, 429, 500)
            responses.forEach { server.enqueue(MockResponse(code = it, body = "failure-$it")) }
            val source = PageSource(emptyList(), OkHttpClient())
            val sourceManager = FakeDesktopSourceManager(listOf(source))
            val store = DesktopReaderEncodedPageStore(tempDir.resolve("encoded-errors"), maxBytes = 1_000_000L)
            store.beginSession(emptySet())
            val errors = responses.mapIndexed { index, _ ->
                val descriptor = mihon.domain.reader.session.ReaderPageDescriptor(
                    sourcePageIndex = index,
                    imageUrl = server.url("/page-$index").toString(),
                )
                CanonicalReaderMaterializeExecutor.materializePage(
                    ReaderPageFetchRequest(
                        ReaderPageId(ReaderChapterId(1L), index),
                        generation = 1L,
                        url = descriptor.url,
                        imageUrl = descriptor.imageUrl,
                    ),
                    DesktopReaderPageFetchPort(
                        context(),
                        descriptor,
                        sourceManager,
                        NetworkHelper(source.httpClient),
                        store,
                    ),
                    publish = { true },
                ) as ReaderPageMaterializeResult.Failed
            }.map { it.error }

            assertInstanceOf(AppError.Authentication::class.java, errors[0])
            assertInstanceOf(AppError.Forbidden::class.java, errors[1])
            assertInstanceOf(AppError.RateLimited::class.java, errors[2])
            assertInstanceOf(AppError.Server::class.java, errors[3])
        }

        val missingDescriptor = mihon.domain.reader.session.ReaderPageDescriptor(0, url = "/missing")
        val missingSource = PageSource(listOf(Page(0, url = "/missing")), OkHttpClient())
        val missingStore = DesktopReaderEncodedPageStore(tempDir.resolve("encoded-missing"), maxBytes = 1_000_000L)
        missingStore.beginSession(emptySet())
        val malformed = CanonicalReaderMaterializeExecutor.materializePage(
            ReaderPageFetchRequest(ReaderPageId(ReaderChapterId(1L), 0), 1L, "/missing", null),
            DesktopReaderPageFetchPort(
                context(),
                missingDescriptor,
                FakeDesktopSourceManager(listOf(missingSource)),
                NetworkHelper(OkHttpClient()),
                missingStore,
            ),
            publish = { true },
        ) as ReaderPageMaterializeResult.Failed
        assertInstanceOf(AppError.MalformedData::class.java, malformed.error)
    }

    @Test
    fun `successful HTTP with a malformed image body fails before the encoded ref becomes ready`() = runTest {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(
                MockResponse.Builder()
                    .setHeader("Content-Type", "text/html")
                    .body("<html><body>not an image</body></html>")
                    .build(),
            )
            val source = PageSource(emptyList(), OkHttpClient())
            val sourceManager = FakeDesktopSourceManager(listOf(source))
            val store = DesktopReaderEncodedPageStore(tempDir.resolve("encoded-malformed-body"), maxBytes = 1_000_000L)
            store.beginSession(emptySet())
            val descriptor = mihon.domain.reader.session.ReaderPageDescriptor(
                sourcePageIndex = 0,
                imageUrl = server.url("/page-0").toString(),
            )

            val result = CanonicalReaderMaterializeExecutor.materializePage(
                ReaderPageFetchRequest(
                    ReaderPageId(ReaderChapterId(1L), 0),
                    generation = 1L,
                    url = descriptor.url,
                    imageUrl = descriptor.imageUrl,
                ),
                DesktopReaderPageFetchPort(
                    context(),
                    descriptor,
                    sourceManager,
                    NetworkHelper(source.httpClient),
                    store,
                ),
                publish = { true },
            )

            val failed = assertInstanceOf(ReaderPageMaterializeResult.Failed::class.java, result)
            assertInstanceOf(AppError.MalformedData::class.java, failed.error)
            assertTrue(store.diagnostics().refs.isEmpty())
            assertTrue(tempDir.resolve("encoded-malformed-body").walkTopDown().none { it.isFile })
        }
    }

    @Test
    fun `successful HTTP with a truncated pixel stream fails before the encoded ref becomes ready`() = runTest {
        val truncatedImage = truncatedPngPixelStream()
        assertTrue(
            SkiaImageDecoder.peekSize(truncatedImage) != null,
            "The regression fixture must retain a parseable image header",
        )
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse.Builder().body(Buffer().write(truncatedImage)).build())
            val source = PageSource(emptyList(), OkHttpClient())
            val sourceManager = FakeDesktopSourceManager(listOf(source))
            val store = DesktopReaderEncodedPageStore(
                tempDir.resolve("encoded-truncated-pixel-stream"),
                maxBytes = 1_000_000L,
            )
            store.beginSession(emptySet())
            val descriptor = mihon.domain.reader.session.ReaderPageDescriptor(
                sourcePageIndex = 0,
                imageUrl = server.url("/page-0").toString(),
            )

            val result = CanonicalReaderMaterializeExecutor.materializePage(
                ReaderPageFetchRequest(
                    ReaderPageId(ReaderChapterId(1L), 0),
                    generation = 1L,
                    url = descriptor.url,
                    imageUrl = descriptor.imageUrl,
                ),
                DesktopReaderPageFetchPort(
                    context(),
                    descriptor,
                    sourceManager,
                    NetworkHelper(source.httpClient),
                    store,
                ),
                publish = { true },
            )

            val failed = assertInstanceOf(ReaderPageMaterializeResult.Failed::class.java, result)
            assertInstanceOf(AppError.MalformedData::class.java, failed.error)
            assertTrue(store.diagnostics().refs.isEmpty())
            assertTrue(tempDir.resolve("encoded-truncated-pixel-stream").walkTopDown().none { it.isFile })
        }
    }

    private fun context(
        chapterId: Long = 1L,
        sourceId: Long = 42L,
        localChapterPath: String? = null,
    ) = DesktopReaderChapterContext(
        chapterId = chapterId,
        sourceId = sourceId,
        chapterUrl = "/chapter/$chapterId",
        mangaTitle = "Manga",
        chapterTitle = "Chapter $chapterId",
        chapterNumber = chapterId.toDouble(),
        chapterIndex = 0,
        initialPage = 0,
        wasRead = false,
        localChapterPath = localChapterPath,
    )

    private fun pngBytes(color: Color): ByteArray {
        val image = BufferedImage(3, 3, BufferedImage.TYPE_INT_ARGB)
        image.setRGB(0, 0, color.rgb)
        return ByteArrayOutputStream().also { ImageIO.write(image, "png", it) }.toByteArray()
    }

    private fun createZipNamed(file: File, entryName: String, bytes: ByteArray): File = file.also { archive ->
        ZipOutputStream(archive.outputStream()).use { output ->
            output.putNextEntry(ZipEntry(entryName))
            output.write(bytes)
            output.closeEntry()
        }
    }

    private fun truncatedPngPixelStream(): ByteArray {
        val image = BufferedImage(32, 32, BufferedImage.TYPE_INT_ARGB)
        repeat(image.height) { y ->
            repeat(image.width) { x ->
                image.setRGB(x, y, Color(x * 7 % 256, y * 11 % 256, (x * 13 + y * 17) % 256).rgb)
            }
        }
        val encoded = ByteArrayOutputStream().also { ImageIO.write(image, "png", it) }.toByteArray()
        var offset = 8
        while (offset + 12 <= encoded.size) {
            val chunkLength = (encoded[offset].toInt() and 0xff shl 24) or
                (encoded[offset + 1].toInt() and 0xff shl 16) or
                (encoded[offset + 2].toInt() and 0xff shl 8) or
                (encoded[offset + 3].toInt() and 0xff)
            val chunkType = encoded.copyOfRange(offset + 4, offset + 8).toString(Charsets.US_ASCII)
            if (chunkType == "IDAT") {
                return encoded.copyOf(offset + 8 + (chunkLength / 2).coerceAtLeast(1))
            }
            offset += 12 + chunkLength
        }
        error("Generated PNG has no IDAT chunk")
    }

    private class PageSource(
        private val pages: List<Page>,
        val httpClient: OkHttpClient,
        private val failure: Throwable? = null,
        override val id: Long = 42L,
    ) : CatalogueSource {
        override val name = "reader-pages"
        override val lang = "en"
        override val supportsLatest = false

        @Suppress("unused")
        fun getClient(): OkHttpClient = httpClient

        @Suppress("unused")
        fun getHeaders(): Headers = Headers.headersOf("Referer", "reader-test")

        @Suppress("unused")
        suspend fun getImageUrl(page: Page): String = page.imageUrl.orEmpty()

        override suspend fun getPageList(chapter: SChapter): List<Page> {
            failure?.let { throw it }
            return pages
        }
        override suspend fun getMangaDetails(manga: SManga): SManga = manga
        override suspend fun getChapterList(manga: SManga): List<SChapter> = emptyList()
        override suspend fun getPopularManga(page: Int): MangasPage = MangasPage(emptyList(), false)
        override suspend fun getSearchManga(page: Int, query: String, filters: FilterList): MangasPage =
            MangasPage(emptyList(), false)
        override suspend fun getLatestUpdates(page: Int): MangasPage = MangasPage(emptyList(), false)
        override fun getFilterList(): FilterList = FilterList()
    }

    private data class PageListGate(
        val entered: CompletableDeferred<Unit>,
        val released: CompletableDeferred<Unit>,
        val returned: CompletableDeferred<Unit>,
    )

    private class GatedPageListSource(
        private val gates: Map<String, PageListGate>,
    ) : CatalogueSource {
        override val id = 42L
        override val name = "gated-page-list"
        override val lang = "en"
        override val supportsLatest = false

        override suspend fun getPageList(chapter: SChapter): List<Page> {
            gates[chapter.url]?.let { gate ->
                gate.entered.complete(Unit)
                withContext(NonCancellable) { gate.released.await() }
                gate.returned.complete(Unit)
            }
            return listOf(Page(0, url = "${chapter.url}/page-0"))
        }

        override suspend fun getMangaDetails(manga: SManga): SManga = manga
        override suspend fun getChapterList(manga: SManga): List<SChapter> = emptyList()
        override suspend fun getPopularManga(page: Int): MangasPage = MangasPage(emptyList(), false)
        override suspend fun getSearchManga(page: Int, query: String, filters: FilterList): MangasPage =
            MangasPage(emptyList(), false)
        override suspend fun getLatestUpdates(page: Int): MangasPage = MangasPage(emptyList(), false)
        override fun getFilterList(): FilterList = FilterList()
    }

    private class ImageRequestHttpSource(
        override val baseUrl: String,
        val httpClient: OkHttpClient,
    ) : HttpSource() {
        override val name = "reader-image-request"
        override val lang = "en"
        override val supportsLatest = false
        override val client: OkHttpClient get() = httpClient

        override fun headersBuilder(): Headers.Builder =
            Headers.Builder().add("X-Source-Default", "source-default")

        override fun imageRequest(page: Page): Request = Request.Builder()
            .url(requireNotNull(page.imageUrl))
            .header("X-Source-Default", headers["X-Source-Default"]!!)
            .header("X-Page-Token", page.url)
            .post("signed-image-body".toRequestBody())
            .build()

        override fun popularMangaRequest(page: Int): Request = emptyRequest()
        override fun popularMangaParse(response: Response): MangasPage = MangasPage(emptyList(), false)
        override fun searchMangaRequest(page: Int, query: String, filters: FilterList): Request = emptyRequest()
        override fun searchMangaParse(response: Response): MangasPage = MangasPage(emptyList(), false)
        override fun latestUpdatesRequest(page: Int): Request = emptyRequest()
        override fun latestUpdatesParse(response: Response): MangasPage = MangasPage(emptyList(), false)
        override fun mangaDetailsParse(response: Response): SManga = SManga.create()
        override fun chapterListParse(response: Response): List<SChapter> = emptyList()
        override fun chapterPageParse(response: Response): SChapter = SChapter.create()
        override fun pageListParse(response: Response): List<Page> = emptyList()
        override fun imageUrlParse(response: Response): String = response.request.url.toString()

        private fun emptyRequest(): Request = Request.Builder().url("$baseUrl/unused").build()
    }
}
