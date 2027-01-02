package mihon.desktop.ui.reader.presentation

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asComposeImageBitmap
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import mihon.desktop.reader.ZoomState
import mihon.desktop.reader.readerChapterSession
import mihon.desktop.ui.reader.DualPageDisplayUnitCompositionIdentityKey
import mihon.desktop.ui.reader.DualPageDisplayUnitFrame
import mihon.desktop.ui.reader.DualPageDisplayUnitIdKey
import mihon.desktop.ui.reader.DualPagePagerViewer
import mihon.desktop.ui.reader.DualPagePhysicalSlot
import mihon.desktop.ui.reader.DualPagePhysicalSlotKey
import mihon.desktop.ui.reader.DualPageSlotIdKey
import mihon.desktop.ui.reader.NavigationMode
import mihon.desktop.ui.reader.ZoomablePagerViewer
import mihon.domain.error.AppError
import mihon.domain.reader.ReaderDirection
import mihon.domain.reader.session.EncodedPageRef
import mihon.domain.reader.session.ReaderChapterId
import mihon.domain.reader.session.ReaderChapterLoadState
import mihon.domain.reader.session.ReaderChapterSession
import mihon.domain.reader.session.ReaderPageId
import mihon.domain.reader.session.ReaderPageLoadState
import mihon.domain.reader.session.ReaderPageSession
import org.jetbrains.skia.Bitmap
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import javax.imageio.ImageIO

@OptIn(ExperimentalComposeUiApi::class)
class DualPagePresentationIdentityTest {

    @Test
    fun `shared Android Desktop Fit vectors render centered spine aligned pages`() = runTest {
        val vectors = generateSequence(File("").absoluteFile) { it.parentFile }
            .map { File(it, "domain/src/commonTest/resources/reader/dual-page-fit.csv") }
            .first { it.isFile }
            .readLines(Charsets.UTF_8)
            .filter { it.isNotBlank() && !it.startsWith("#") }
            .map { line -> line.split(',').map(String::toInt) }
        vectors.forEach { v ->
            val original = pairUnit(ReaderPageLoadState.Ready, ReaderPageLoadState.Ready)
            val refs = listOf(EncodedPageRef("fixture-left"), EncodedPageRef("fixture-right"))
            val unit = original.copy(
                slots = original.slots.mapIndexed { index, slot ->
                    slot.copy(page = requireNotNull(slot.page).copy(encodedPageRef = refs[index]))
                },
            )
            fun png(w: Int, h: Int): ByteArray {
                val bitmap = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
                bitmap.createGraphics().apply {
                    color = java.awt.Color.WHITE
                    fillRect(0, 0, w, h)
                    dispose()
                }
                return ByteArrayOutputStream().also { ImageIO.write(bitmap, "png", it) }.toByteArray()
            }
            val bytes = mapOf(refs[0] to png(v[2], v[3]), refs[1] to png(v[4], v[5]))
            val imageOwner = PresentationImageOwnerFixture(this, bytes::get)
            imageOwner.owner.beginGeneration(19)
            val scene = ImageComposeScene(v[0], v[1], coroutineContext = currentCoroutineContext()) {}
            try {
                scene.setContent {
                    Box(Modifier.fillMaxSize().background(Color.Black)) {
                        DualPagePagerViewer(
                            presentation = ReaderPresentationSnapshot(ReaderPresentationMode.DUAL_PAGED, listOf(unit)),
                            currentPageId = requireNotNull(unit.slots.first().page).id,
                            currentDisplayUnitId = unit.id,
                            isRtl = false,
                            zoomState = ZoomState(),
                            presentationImageOwner = imageOwner.owner,
                            onVisiblePagesChanged = {},
                            onZoomChange = {},
                            onRetryPage = {},
                            generation = 19,
                            pageTurnAnimation = false,
                        )
                    }
                }
                var pixels = scene.render().toComposeImageBitmap().asSkiaBitmap()
                for (attempt in 0 until 100) {
                    yield()
                    pixels = scene.render().toComposeImageBitmap().asSkiaBitmap()
                    if (pixels.getColor(v[6] + 2, v[7] + 2) == -1 && pixels.getColor(v[10] + 2, v[11] + 2) == -1) break
                    withContext(Dispatchers.Default) { delay(10) }
                }
                for (offset in listOf(6, 10)) {
                    val x = v[offset]
                    val y = v[offset + 1]
                    val w = v[offset + 2]
                    val h = v[offset + 3]
                    assertPixel(pixels.getColor(x + 2, y + 2), expectedWhite = true)
                    assertPixel(pixels.getColor(x + w - 3, y + h - 3), expectedWhite = true)
                    if (y >= 2) assertPixel(pixels.getColor(x + w / 2, y - 2), expectedWhite = false)
                    if (offset == 6 && x >= 2) assertPixel(pixels.getColor(x - 2, y + h / 2), expectedWhite = false)
                    if (offset == 10 &&
                        x + w + 2 < v[0]
                    ) {
                        assertPixel(pixels.getColor(x + w + 2, y + h / 2), expectedWhite = false)
                    }
                }
            } finally {
                scene.close()
                imageOwner.close()
            }
        }
    }

    @Test
    fun `mounted portrait edges keep direction aware halves independent of ambient layout`() = runTest {
        for (ambientDirection in listOf(LayoutDirection.Ltr, LayoutDirection.Rtl)) {
            for (readerDirection in listOf(ReaderDirection.LTR, ReaderDirection.RTL)) {
                val units = snapshot(readerDirection, ReaderPageLoadState.Ready, pageCount = 4).displayUnits
                for ((unit, pageIndex, expectedSlot) in listOf(
                    Triple(
                        units.first(),
                        0,
                        if (readerDirection ==
                            ReaderDirection.RTL
                        ) {
                            DualPagePhysicalSlot.LEFT
                        } else {
                            DualPagePhysicalSlot.RIGHT
                        },
                    ),
                    Triple(
                        units.last(),
                        3,
                        if (readerDirection ==
                            ReaderDirection.RTL
                        ) {
                            DualPagePhysicalSlot.RIGHT
                        } else {
                            DualPagePhysicalSlot.LEFT
                        },
                    ),
                )) {
                    val scene = ImageComposeScene(1_600, 900, coroutineContext = currentCoroutineContext()) {}
                    try {
                        scene.setContent {
                            MaterialTheme {
                                CompositionLocalProvider(LocalLayoutDirection provides ambientDirection) {
                                    DualPageDisplayUnitFrame(unit = unit, onRetry = {}) { _, modifier ->
                                        Box(modifier.fillMaxSize())
                                    }
                                }
                            }
                        }
                        scene.render()

                        val frame = node(scene) { it.config.contains(DualPageDisplayUnitIdKey) }.boundsInRoot
                        val left = slotNode(scene, DualPagePhysicalSlot.LEFT)
                        val right = slotNode(scene, DualPagePhysicalSlot.RIGHT)
                        assertCentered(frame, viewportWidth = 1_600f)
                        assertEquals(Rect(0f, 0f, 1_600f, 900f), frame)
                        assertEquals(frame.left, left.boundsInRoot.left)
                        assertEquals(frame.center.x, left.boundsInRoot.right)
                        assertEquals(frame.center.x, right.boundsInRoot.left)
                        assertEquals(frame.right, right.boundsInRoot.right)
                        assertEquals(pageId(pageIndex), slotNode(scene, expectedSlot).config[DualPageSlotIdKey].pageId)
                        val emptySlot = if (expectedSlot == DualPagePhysicalSlot.LEFT) right else left
                        assertEquals(null, emptySlot.config[DualPageSlotIdKey].pageId)
                    } finally {
                        scene.close()
                    }
                }
            }
        }
    }

    @Test
    fun `mounted one portrait page uses the whole frame`() = runTest {
        for (direction in listOf(ReaderDirection.LTR, ReaderDirection.RTL)) {
            val unit = snapshot(direction, ReaderPageLoadState.Ready, pageCount = 1).displayUnits.single()
            val scene = ImageComposeScene(1_600, 900, coroutineContext = currentCoroutineContext()) {}
            try {
                scene.setContent {
                    DualPageDisplayUnitFrame(unit = unit, onRetry = {}) { _, modifier -> Box(modifier.fillMaxSize()) }
                }
                scene.render()
                val full = slotNode(scene, DualPagePhysicalSlot.FULL)
                assertEquals(Rect(0f, 0f, 1_600f, 900f), full.boundsInRoot)
                assertEquals(pageId(0), full.config[DualPageSlotIdKey].pageId)
            } finally {
                scene.close()
            }
        }
    }

    @Test
    fun `full viewport FIT SCREEN geometry preserves wide screen height and honest four three letterboxing`() =
        runTest {
            val cases =
                listOf(
                    ViewportCase(3_840, 2_054, pageWidth = 703, expectTopContent = true, expectOuterBlank = true),
                    ViewportCase(1_920, 1_080, pageWidth = 703, expectTopContent = true, expectOuterBlank = true),
                    ViewportCase(2_520, 1_080, pageWidth = 703, expectTopContent = true, expectOuterBlank = true),
                    ViewportCase(1_600, 1_200, pageWidth = 703, expectTopContent = false, expectOuterBlank = false),
                    ViewportCase(1_600, 1_200, pageWidth = 667, expectTopContent = true, expectOuterBlank = false),
                )

            cases.forEach { case ->
                val unit = pairUnit(ReaderPageLoadState.Ready, ReaderPageLoadState.Ready)
                val page = whitePage(case.pageWidth, 1_000)
                val scene = ImageComposeScene(case.width, case.height, coroutineContext = currentCoroutineContext()) {}
                try {
                    scene.setContent {
                        Box(Modifier.fillMaxSize().background(Color.Black)) {
                            DualPageDisplayUnitFrame(unit = unit, onRetry = {}) { slot, modifier ->
                                Image(
                                    bitmap = page,
                                    contentDescription = null,
                                    modifier = modifier,
                                    alignment = if (slot.id ==
                                        unit.slots.first().id
                                    ) {
                                        Alignment.CenterEnd
                                    } else {
                                        Alignment.CenterStart
                                    },
                                    contentScale = ContentScale.Fit,
                                )
                            }
                        }
                    }
                    val rendered = scene.render().toComposeImageBitmap().asSkiaBitmap()
                    val frame = node(scene) { it.config.contains(DualPageDisplayUnitIdKey) }.boundsInRoot
                    assertEquals(Rect(0f, 0f, case.width.toFloat(), case.height.toFloat()), frame)
                    assertPixel(rendered.getColor(case.width / 2 - 8, case.height / 2), expectedWhite = true)
                    assertPixel(rendered.getColor(0, case.height / 2), expectedWhite = !case.expectOuterBlank)
                    assertPixel(rendered.getColor(case.width / 2 - 8, 4), expectedWhite = case.expectTopContent)
                    if (!case.expectTopContent) {
                        assertPixel(rendered.getColor(case.width / 2 - 8, 40), expectedWhite = true)
                    }
                } finally {
                    scene.close()
                }
            }
        }

    @Test
    fun `slow slots offer retry independently and reset on a new attempt or ready`() = runTest {
        var unit by mutableStateOf(pairUnit(ReaderPageLoadState.Downloading(), ReaderPageLoadState.ResolvingImage))
        val retried = mutableListOf<ReaderPageId>()
        val scene = ImageComposeScene(1_600, 900, coroutineContext = currentCoroutineContext()) {}
        fun render() = scene.render().close()
        fun buttons() = nodes(scene).filter { it.config.contains(SemanticsActions.OnClick) }
        try {
            scene.setContent {
                MaterialTheme {
                    DualPageDisplayUnitFrame(unit, retried::add) { _, modifier -> Box(modifier) }
                }
            }
            render()
            delay(7_900)
            render()
            assertTrue(buttons().isEmpty())
            delay(200)
            render()
            assertEquals(2, buttons().size)
            unit = pairUnit(ReaderPageLoadState.Downloading(), ReaderPageLoadState.Ready)
            render()
            clickSingleRetry(scene)
            assertEquals(listOf(pageId(1)), retried)
            val slot = unit.slots.first()
            val next = slot.copy(page = requireNotNull(slot.page).copy(attemptGeneration = 1))
            unit = unit.copy(slots = listOf(next, unit.slots.last()))
            render()
            assertTrue(buttons().isEmpty())
            unit = pairUnit(ReaderPageLoadState.Ready, ReaderPageLoadState.Ready)
            render()
            delay(8_100)
            render()
            assertTrue(buttons().isEmpty())
        } finally {
            scene.close()
        }
    }

    @Test
    fun `pair frame identity survives either page loading ready and error changes`() = runTest {
        var unit by mutableStateOf(pairUnit(ReaderPageLoadState.Queued, ReaderPageLoadState.Queued))
        val retriedPageIds = mutableListOf<ReaderPageId>()
        val scene = ImageComposeScene(1_600, 900, coroutineContext = currentCoroutineContext()) {}
        try {
            scene.setContent {
                MaterialTheme {
                    DualPageDisplayUnitFrame(unit = unit, onRetry = retriedPageIds::add) { _, modifier ->
                        Box(modifier.fillMaxSize())
                    }
                }
            }
            scene.render()
            val loadingNode = node(scene) { it.config.contains(DualPageDisplayUnitCompositionIdentityKey) }
            val identity = loadingNode.config[DualPageDisplayUnitCompositionIdentityKey]
            val id = loadingNode.config[DualPageDisplayUnitIdKey]
            val slotIds = unit.slots.map(DisplaySlot::id)

            unit = pairUnit(ReaderPageLoadState.Ready, ReaderPageLoadState.Queued)
            scene.render()
            assertSame(
                identity,
                node(scene) { it.config.contains(DualPageDisplayUnitCompositionIdentityKey) }
                    .config[DualPageDisplayUnitCompositionIdentityKey],
            )
            assertEquals(
                id,
                node(scene) {
                    it.config.contains(DualPageDisplayUnitIdKey)
                }.config[DualPageDisplayUnitIdKey],
            )
            assertEquals(slotIds, unit.slots.map(DisplaySlot::id))

            unit = pairUnit(ReaderPageLoadState.Ready, ReaderPageLoadState.Error(AppError.Network()))
            scene.render()
            assertSame(
                identity,
                node(scene) { it.config.contains(DualPageDisplayUnitCompositionIdentityKey) }
                    .config[DualPageDisplayUnitCompositionIdentityKey],
            )
            assertEquals(slotIds, unit.slots.map(DisplaySlot::id))
            clickSingleRetry(scene)
            assertEquals(listOf(pageId(2)), retriedPageIds)

            unit = pairUnit(ReaderPageLoadState.Error(AppError.Network()), ReaderPageLoadState.Ready)
            scene.render()
            assertSame(
                identity,
                node(scene) { it.config.contains(DualPageDisplayUnitCompositionIdentityKey) }
                    .config[DualPageDisplayUnitCompositionIdentityKey],
            )
            assertEquals(slotIds, unit.slots.map(DisplaySlot::id))
            clickSingleRetry(scene)
            assertEquals(listOf(pageId(2), pageId(1)), retriedPageIds)
        } finally {
            scene.close()
        }
    }

    @Test
    fun `viewport resize changes geometry without replacing display or physical slot identity`() = runTest {
        val unit = pairUnit(ReaderPageLoadState.Ready, ReaderPageLoadState.Ready)
        var viewportWidth by mutableStateOf(800.dp)
        val scene = ImageComposeScene(1_600, 900, coroutineContext = currentCoroutineContext()) {}
        try {
            scene.setContent {
                Box(Modifier.width(viewportWidth).fillMaxSize()) {
                    DualPageDisplayUnitFrame(unit = unit, onRetry = {}) { _, modifier ->
                        Box(modifier)
                    }
                }
            }
            scene.render()
            val initialFrame = node(scene) { it.config.contains(DualPageDisplayUnitCompositionIdentityKey) }
            val identity = initialFrame.config[DualPageDisplayUnitCompositionIdentityKey]
            val unitId = initialFrame.config[DualPageDisplayUnitIdKey]
            val slotIds =
                listOf(DualPagePhysicalSlot.LEFT, DualPagePhysicalSlot.RIGHT).map { slot ->
                    slotNode(scene, slot).config[DualPageSlotIdKey]
                }
            assertEquals(800f, initialFrame.boundsInRoot.width)

            viewportWidth = 1_200.dp
            scene.render()
            val resizedFrame = node(scene) { it.config.contains(DualPageDisplayUnitCompositionIdentityKey) }
            assertEquals(1_200f, resizedFrame.boundsInRoot.width)
            assertSame(identity, resizedFrame.config[DualPageDisplayUnitCompositionIdentityKey])
            assertEquals(unitId, resizedFrame.config[DualPageDisplayUnitIdKey])
            assertEquals(
                slotIds,
                listOf(DualPagePhysicalSlot.LEFT, DualPagePhysicalSlot.RIGHT).map { slot ->
                    slotNode(scene, slot).config[DualPageSlotIdKey]
                },
            )
        } finally {
            scene.close()
        }
    }

    @Test
    fun `production dual selector mounts registry display units`() = runTest {
        val scene = ImageComposeScene(1_600, 900, coroutineContext = currentCoroutineContext()) {}
        val imageOwner = PresentationImageOwnerFixture(this)
        val chapter = readerChapterSession(
            chapterId = chapterId.value,
            generation = 19,
            pageCount = 1,
            pageLoadState = { ReaderPageLoadState.Queued },
        )
        val request = ReaderPresentationRequest(chapter, ReaderDirection.RTL).withSharedOwner()
        try {
            scene.setContent {
                MaterialTheme {
                    ZoomablePagerViewer(
                        chapter = chapter,
                        dualPageUnits = request.dualPageUnits,
                        currentPage = 0,
                        isRtl = true,
                        isDualPage = true,
                        zoomState = ZoomState(),
                        navigationMode = NavigationMode.RightAndLeft,
                        presentationImageOwner = imageOwner.owner,
                        onPageChange = {},
                        onZoomChange = {},
                    )
                }
            }
            scene.render()

            // The pager also mounts adjacent transitions. Only the on-screen frame owns this page.
            val unitId = node(scene) {
                it.config.contains(DualPageDisplayUnitIdKey) && !it.boundsInRoot.isEmpty
            }.config[DualPageDisplayUnitIdKey]
            assertEquals(ReaderPresentationMode.DUAL_PAGED, unitId.mode)
            assertEquals(listOf(pageId(0)), unitId.slots.mapNotNull { it.pageId })
        } finally {
            scene.close()
            imageOwner.close()
        }
    }

    @Test
    fun `visible-page reporting waits for settled pager and reports both pair pages`() = runTest {
        val presentation = snapshot(ReaderDirection.LTR, ReaderPageLoadState.Ready)
        var transientCurrent by mutableStateOf(0)
        var settled by mutableStateOf(0)
        val reports = mutableListOf<VisiblePageSet>()
        val scene = ImageComposeScene(640, 480, coroutineContext = currentCoroutineContext()) {}
        try {
            scene.setContent {
                transientCurrent
                mihon.desktop.ui.reader.DualPageSettledVisiblePageReporter(
                    presentation = presentation,
                    isRtl = false,
                    settledPagerIndex = { settled },
                    onVisiblePagesChanged = reports::add,
                )
            }
            scene.render()
            yield()
            assertEquals(listOf(setOf(pageId(0))), reports.map(VisiblePageSet::pageIds))

            transientCurrent = 1
            scene.render()
            yield()
            assertEquals(1, reports.size)

            settled = 1
            scene.render()
            yield()
            assertEquals(setOf(pageId(1), pageId(2)), reports.last().pageIds)
            assertEquals(pageId(1), reports.last().activePageId)
        } finally {
            scene.close()
        }
    }

    private fun snapshot(
        direction: ReaderDirection,
        state: ReaderPageLoadState,
        pageCount: Int = 5,
    ): ReaderPresentationSnapshot = snapshot(direction, pageCount) { state }

    private fun snapshot(
        direction: ReaderDirection,
        pageCount: Int = 5,
        stateAt: (Int) -> ReaderPageLoadState,
    ): ReaderPresentationSnapshot = DualPagedPresentation.present(
        ReaderPresentationRequest(
            chapter = ReaderChapterSession(
                chapterId,
                19,
                ReaderChapterLoadState.Loaded,
                List(pageCount) { index ->
                    val state = stateAt(index)
                    ReaderPageSession(
                        pageId(index),
                        "/page/$index",
                        "ready-$index".takeIf { state == ReaderPageLoadState.Ready },
                        null,
                        state,
                    )
                },
            ),
            direction = direction,
            pageSizes = (0 until pageCount).associate { pageId(it) to mihon.domain.reader.ReaderPageSize(40, 60) },
        ).withSharedOwner(),
    )

    private fun pairUnit(
        leftState: ReaderPageLoadState,
        rightState: ReaderPageLoadState,
    ): DisplayUnit = snapshot(ReaderDirection.LTR) { index ->
        when (index) {
            1 -> leftState
            2 -> rightState
            else -> ReaderPageLoadState.Ready
        }
    }.displayUnits[1]

    private fun clickSingleRetry(scene: ImageComposeScene) {
        val retry = nodes(scene).single { it.config.contains(SemanticsActions.OnClick) }
            .config[SemanticsActions.OnClick]
            .action
        assertTrue(requireNotNull(retry).invoke())
    }

    private fun slotNode(scene: ImageComposeScene, slot: DualPagePhysicalSlot): SemanticsNode =
        node(scene) { it.config.contains(DualPagePhysicalSlotKey) && it.config[DualPagePhysicalSlotKey] == slot }

    private fun node(scene: ImageComposeScene, predicate: (SemanticsNode) -> Boolean): SemanticsNode =
        nodes(scene).single(predicate)

    private fun nodes(scene: ImageComposeScene): List<SemanticsNode> =
        scene.semanticsOwners.flatMap { flatten(it.rootSemanticsNode) }

    private fun flatten(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::flatten)

    private fun assertCentered(bounds: Rect, viewportWidth: Float) {
        assertEquals(viewportWidth / 2f, bounds.center.x, 0.5f)
    }

    private fun whitePage(width: Int, height: Int) =
        Bitmap().apply {
            allocN32Pixels(width, height)
            erase(0xFFFFFFFF.toInt())
        }.asComposeImageBitmap()

    private fun assertPixel(color: Int, expectedWhite: Boolean) {
        val expected = if (expectedWhite) 0xFF else 0x00
        assertEquals(expected, color shr 16 and 0xFF)
        assertEquals(expected, color shr 8 and 0xFF)
        assertEquals(expected, color and 0xFF)
    }

    private data class ViewportCase(
        val width: Int,
        val height: Int,
        val pageWidth: Int,
        val expectTopContent: Boolean,
        val expectOuterBlank: Boolean,
    )

    private fun pageId(index: Int) = ReaderPageId(chapterId, index)

    private companion object {
        val chapterId = ReaderChapterId(89L)
    }
}
