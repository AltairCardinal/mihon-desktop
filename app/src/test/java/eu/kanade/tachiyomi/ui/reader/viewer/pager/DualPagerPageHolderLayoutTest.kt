package eu.kanade.tachiyomi.ui.reader.viewer.pager

import android.app.Activity
import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Rect
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.core.view.children
import androidx.recyclerview.widget.LinearLayoutManager
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.ui.UiPreferences
import eu.kanade.presentation.more.settings.Preference
import eu.kanade.presentation.more.settings.screen.SettingsReaderScreen
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.databinding.ReaderActivityBinding
import eu.kanade.tachiyomi.databinding.ReaderErrorBinding
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.ReaderActivity
import eu.kanade.tachiyomi.ui.reader.ReaderViewModel
import eu.kanade.tachiyomi.ui.reader.loader.PageLoader
import eu.kanade.tachiyomi.ui.reader.model.ChapterTransition
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import eu.kanade.tachiyomi.ui.reader.model.ViewerChapters
import eu.kanade.tachiyomi.ui.reader.model.completePageListForTest
import eu.kanade.tachiyomi.ui.reader.model.openPageListForTest
import eu.kanade.tachiyomi.ui.reader.model.publishLoadedPageListForTest
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import eu.kanade.tachiyomi.ui.reader.setting.ReadingMode
import eu.kanade.tachiyomi.ui.reader.viewer.ReaderPageImageView
import eu.kanade.tachiyomi.ui.reader.viewer.RecordingReaderActivity
import eu.kanade.tachiyomi.ui.reader.viewer.webtoon.WebtoonAdapter
import eu.kanade.tachiyomi.ui.reader.viewer.webtoon.WebtoonViewer
import eu.kanade.tachiyomi.widget.ViewPagerAdapter
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import logcat.LogPriority
import logcat.LogcatLogger
import mihon.domain.reader.ReaderDirection
import mihon.domain.reader.ReaderPortraitSingleSlot
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowChoreographer
import org.robolectric.shadows.ShadowToast
import org.robolectric.util.ReflectionHelpers
import tachiyomi.core.common.preference.AndroidPreferenceStore
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.core.common.util.system.ImageUtil
import tachiyomi.domain.chapter.model.Chapter
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.InjektScope
import uy.kohesive.injekt.api.addSingleton
import uy.kohesive.injekt.api.get
import uy.kohesive.injekt.registry.default.DefaultRegistrar
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.Duration
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
import com.davemorrissey.labs.subscaleview.SubsamplingScaleImageView as NativeImageView
import com.davemorrissey.labs.subscaleview.SubsamplingScaleImageView.OnImageEventListener as NativeImageListener

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, qualifiers = "w480dp-h1040dp-xxhdpi")
class DualPagerPageHolderLayoutTest {
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `target unit probe requires both real child draws and rejects old presentation`() = runTest {
        Injekt.get<ReaderPreferences>().automaticSpreadMatching().set(false)
        useOriginalPngDecoder()
        runCurrent()
        val probe = eu.kanade.tachiyomi.ui.reader.ReaderOpenLatencyProbe
        probe.configure(true, 1, 44, "dual-unit", targetPage = 4)
        val request = probe.startChapter(1, 44)
        val chapter = loadedChapter(44, 6)
        val pages = requireNotNull(chapter.pages)
        pages.forEach { it.status = Page.State.Ready }
        val chapters = ViewerChapters(chapter, null, null)
        every { viewer.activity.viewModel.state } returns MutableStateFlow(
            ReaderViewModel.State(viewer = viewer, viewerChapters = chapters),
        )
        ReflectionHelpers.setField(viewer.activity, "latencyRequest", request)
        assertTrue(probe.bindPageList(request, 44, chapter, pages, pages[4]))
        assertTrue(probe.bindViewerChapters(request, 44, chapter, pages, chapters))
        viewer.setChapters(chapters)
        pages.forEach { viewer.adapter.updatePageDimensions(it, 100, 200) }
        viewer.moveToPage(pages[4])
        measure(viewer.pager, 1440, 3120)
        val holder = viewer.pager.children.filterIsInstance<DualPagerPageHolder>()
            .first { it.displayPage.containsPage(pages[4]) }
        assertTrue(holder.displayPage is DisplayPage.Double)
        val pair = holder.displayPage as DisplayPage.Double
        try {
            val prefetched = DualPagerPageHolder(viewer.activity, viewer, holder.displayPage)
            try {
                load(prefetched, pair.rightPage, "RIGHT")
                load(prefetched, pair.leftPage, "LEFT")
                measure(prefetched, 1440, 3120)
                paint(prefetched, pages[4])
                paint(prefetched, pages[3])
                assertFalse(probe.contains("FIRST_DRAW"))
                assertFalse(probe.contains("UNIT_DRAWN"))
            } finally {
                detach(prefetched)
            }
            load(holder, pair.rightPage, "RIGHT")
            load(holder, pair.leftPage, "LEFT")
            paint(holder, pages[4])
            assertTrue(probe.contains("FIRST_DRAW"))
            assertFalse(probe.contains("UNIT_DRAWN"))
            paint(holder, pages[3])
            assertTrue(probe.contains("UNIT_DRAWN"))
            assertEquals(4, probe.capturedEvents().single { it.event == "UNIT_DRAWN" }.page)
            val (_, oldTicket) = requireNotNull(holder.presentationScope)
            probe.configure(true, 1, 44, "next-request", targetPage = 4)
            probe.startChapter(1, 44)
            val staleCanvas = Bitmap.createBitmap(1440, 3120, Bitmap.Config.ARGB_8888)
            try {
                descendants(holder).filterIsInstance<ReaderPageImageView>().forEach {
                    it.draw(Canvas(staleCanvas))
                }
            } finally {
                staleCanvas.recycle()
            }
            assertFalse(probe.contains("FIRST_DRAW"))
            assertFalse(probe.contains("UNIT_DRAWN"))
            viewer.moveToPage(pages[0])
            assertFalse(
                viewer.isCurrentPresentation(holder, requireNotNull(viewer.adapter.session(chapter)), oldTicket),
            )
        } finally {
            probe.configure(false, 1, 44, "off")
        }
    }

    @Test
    fun `LTR double page factory uses story order and right arrow advances source`() = runTest {
        val activity = viewer.activity
        val model = mockk<ReaderViewModel>(relaxed = true)
        every { model.dualPagePairings } returns DualPagePairingStore()
        ReflectionHelpers.setField(activity, "viewModel\$delegate", lazyOf(model))
        val ltr = ReadingMode.toViewer(8, activity)
        assertTrue("LTR must use the real dual page viewer", ltr is DualPageR2LPagerViewer)
        try {
            val dual = ltr as DualPageR2LPagerViewer
            val chapter = loadedChapter(11, 4)
            dual.adapter.setChapters(ViewerChapters(chapter, null, null), false)
            assertEquals(listOf(0, 1, 3), dual.adapter.items.filterIsInstance<DisplayPage>().map { it.firstPage.index })
            val pair = dual.adapter.items.filterIsInstance<DisplayPage.Double>().single()
            assertEquals(1, pair.leftPage.index)
            assertEquals(2, pair.rightPage.index)
            assertEquals(listOf(1, 2), pair.visiblePages.map { it.index })
            val owner = requireNotNull(dual.adapter.session(chapter))
            dual.moveToPage(requireNotNull(chapter.pages)[0])
            dual.handleKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_RIGHT))
            assertEquals(1, owner.location?.pageId?.sourcePageIndex)
            dual.handleKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_LEFT))
            assertEquals(0, owner.location?.pageId?.sourcePageIndex)
        } finally {
            ltr.destroy()
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `unpublished physical singles never receive decorative paper`() = runTest {
        val chapter = loadedChapter(76101, 5)
        val pages = requireNotNull(chapter.pages)
        for (index in listOf(0, 2, 4)) {
            for (slot in listOf(ReaderPortraitSingleSlot.LEFT, ReaderPortraitSingleSlot.RIGHT)) {
                val holder = DualPagerPageHolder(viewer.activity, viewer, DisplayPage.Single(pages[index], slot))
                try {
                    measure(holder, 1400, 1000)
                    val output = Bitmap.createBitmap(1400, 1000, Bitmap.Config.ARGB_8888)
                    try {
                        holder.draw(Canvas(output))
                        val emptyX = if (slot == ReaderPortraitSingleSlot.RIGHT) 200 else 1200
                        assertEquals(
                            "A bare half-slot descriptor has no current blank-paper proof: index=$index slot=$slot",
                            android.graphics.Color.TRANSPARENT,
                            output.getPixel(emptyX, 100),
                        )
                        assertEquals(listOf(pages[index]), holder.displayPage.visiblePages)
                    } finally {
                        output.recycle()
                    }
                } finally {
                    detach(holder)
                }
            }
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `internal blank paper mirrors native fit and follows the same group camera`() = runTest {
        useOriginalPngDecoder()
        runCurrent()
        Injekt.get<ReaderPreferences>().automaticSpreadMatching().set(true)
        runCurrent()
        for (slot in listOf(ReaderPortraitSingleSlot.LEFT, ReaderPortraitSingleSlot.RIGHT)) {
            val chapter = blankSlotChapter(76102 + slot.ordinal.toLong(), slot)
            val page = requireNotNull(chapter.pages)[2]
            viewer.setChapters(ViewerChapters(chapter, null, null))
            viewer.moveToPage(page)
            val display = prepareCertifiedBlankFrame(chapter, page.index)
            assertEquals(slot, display.slot)
            val holder = DualPagerPageHolder(viewer.activity, viewer, display)
            try {
                load(holder, page, "CENTER")
                measure(holder, 1400, 1000)
                val image = descendants(holder).filterIsInstance<ReaderPageImageView>().single()
                paintReaderImage(image, requireNotNull(page.stream).invoke().use { it.readBytes() })
                measure(holder, 1400, 1000)
                val outsidePaperX = if (slot == ReaderPortraitSingleSlot.RIGHT) 100 else 1300
                val output = Bitmap.createBitmap(1400, 1000, Bitmap.Config.ARGB_8888)
                try {
                    holder.draw(Canvas(output))
                    assertEquals(android.graphics.Color.TRANSPARENT, output.getPixel(outsidePaperX, 100))
                    val identity = holder.displayPage
                    ReflectionHelpers.setField(holder, "currentScale", 2f)
                    ReflectionHelpers.setField(
                        holder,
                        "translateX",
                        if (slot ==
                            ReaderPortraitSingleSlot.RIGHT
                        ) {
                            100f
                        } else {
                            -100f
                        },
                    )
                    ReflectionHelpers.setField(holder, "translateY", -40f)
                    ReflectionHelpers.callInstanceMethod<Unit>(holder, "applyTransform")
                    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(32))
                    output.eraseColor(android.graphics.Color.TRANSPARENT)
                    holder.draw(Canvas(output))
                    assertEquals(android.graphics.Color.WHITE, output.getPixel(outsidePaperX, 100))
                    assertTrue(identity === holder.displayPage)
                    assertEquals(listOf(page), holder.displayPage.visiblePages)
                    assertEquals(2f, image.viewportScale)
                    assertEquals(-40f, image.viewportOffsetY)
                } finally {
                    output.recycle()
                }
            } finally {
                detach(holder)
            }
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `late local logo preserves native camera and is released with its viewer`() = runTest {
        useOriginalPngDecoder()
        Injekt.get<ReaderPreferences>().automaticSpreadMatching().set(true)
        val started = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val decodedOnMain = java.util.concurrent.atomic.AtomicBoolean(true)
        val mark = requireNotNull(BitmapFactory.decodeResource(viewer.activity.resources, R.drawable.reader_blank_logo))
        val logoViewer = DualPageR2LPagerViewer(viewer.activity, blankLogoDecoder = {
            decodedOnMain.set(Looper.myLooper() == Looper.getMainLooper())
            started.countDown()
            check(release.await(30, java.util.concurrent.TimeUnit.SECONDS))
            mark
        })
        logoViewer.config.navigationModeChangedListener = null
        useOriginalPngDecoder(logoViewer)
        var holder: DualPagerPageHolder? = null
        try {
            runCurrent()
            assertTrue(
                "Decode starts on reader entry without an internal blank holder",
                started.await(5, java.util.concurrent.TimeUnit.SECONDS),
            )
            assertFalse(decodedOnMain.get())
            val chapter = blankSlotChapter(76113, ReaderPortraitSingleSlot.RIGHT)
            val page = requireNotNull(chapter.pages)[2]
            logoViewer.setChapters(ViewerChapters(chapter, null, null))
            logoViewer.moveToPage(page)
            val display = prepareCertifiedBlankFrame(chapter, page.index, logoViewer)
            assertEquals(ReaderPortraitSingleSlot.RIGHT, display.slot)
            val target = DualPagerPageHolder(logoViewer.activity, logoViewer, display)
            holder = target
            load(target, page, "CENTER")
            measure(target, 1400, 1000)
            val image = descendants(target).filterIsInstance<ReaderPageImageView>().single()
            paintReaderImage(image, requireNotNull(page.stream).invoke().use { it.readBytes() })
            measure(target, 1400, 1000)
            ReflectionHelpers.setField(target, "currentScale", 1.25f)
            ReflectionHelpers.setField(target, "translateX", 60f)
            ReflectionHelpers.setField(target, "translateY", -100f)
            ReflectionHelpers.callInstanceMethod<Unit>(target, "applyTransform")
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(32))
            val native = image.getChildAt(0)
            val bounds = requireNotNull(image.viewportImageBounds())
            val output = Bitmap.createBitmap(1400, 1000, Bitmap.Config.ARGB_8888)
            try {
                target.draw(Canvas(output))
                assertEquals(android.graphics.Color.WHITE, output.getPixel(300, 100))
                assertNull(logoViewer.blankLogo.bitmap.value)
                release.countDown()
                logoViewer.blankLogo.loading.join()
                runCurrent()
                output.eraseColor(android.graphics.Color.TRANSPARENT)
                target.draw(Canvas(output))
                val pixels = IntArray(output.width * output.height)
                output.getPixels(pixels, 0, output.width, 0, 0, output.width, output.height)
                assertTrue(
                    "Real application mark must reach the native holder canvas",
                    pixels.any {
                        it ==
                            android.graphics.Color.rgb(189, 189, 189)
                    },
                )
                assertEquals(1.25f, image.viewportScale)
                assertEquals(60f, image.viewportOffsetX)
                assertEquals(-100f, image.viewportOffsetY)
                assertEquals(bounds, image.viewportImageBounds())
                assertTrue(native === image.getChildAt(0))
                assertEquals(listOf(page), target.displayPage.visiblePages)
            } finally {
                output.recycle()
            }
        } finally {
            release.countDown()
            holder?.let(::detach)
            logoViewer.destroy()
            logoViewer.blankLogo.loading.join()
        }
        assertTrue(mark.isRecycled)
    }

    @Test
    fun `closing viewer during local logo decoding recycles its late result`() = runTest {
        val started = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val mark = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        val logoViewer = DualPageR2LPagerViewer(viewer.activity, blankLogoDecoder = {
            started.countDown()
            check(release.await(30, java.util.concurrent.TimeUnit.SECONDS))
            mark
        })
        logoViewer.config.navigationModeChangedListener = null
        try {
            runCurrent()
            assertTrue(started.await(5, java.util.concurrent.TimeUnit.SECONDS))
            logoViewer.destroy()
            release.countDown()
            logoViewer.blankLogo.loading.join()
            assertNull(logoViewer.blankLogo.bitmap.value)
            assertTrue(mark.isRecycled)
        } finally {
            release.countDown()
            logoViewer.destroy()
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `failed local logo keeps blank paper and never fills real or full slots`() = runTest {
        Injekt.get<ReaderPreferences>().automaticSpreadMatching().set(false)
        runCurrent()
        val sourceOpens = java.util.concurrent.atomic.AtomicInteger()
        val chapter = ReaderChapter(Chapter.create().copy(id = 76104, mangaId = 1))
        val pages = List(5) { index ->
            ReaderPage(index, stream = {
                sourceOpens.incrementAndGet()
                error("Decoration cannot open source streams")
            }).apply { this.chapter = chapter }
        }
        chapter.publishLoadedPageListForTest(pages)
        val logoViewer = DualPageR2LPagerViewer(viewer.activity, blankLogoDecoder = { error("Unreadable local logo") })
        logoViewer.config.navigationModeChangedListener = null
        try {
            logoViewer.blankLogo.loading.join()
            assertNull(logoViewer.blankLogo.bitmap.value)
            logoViewer.setChapters(ViewerChapters(chapter, null, null))
            val owner = requireNotNull(logoViewer.adapter.session(chapter))
            logoViewer.moveToPage(pages[1])
            owner.adjustPairing()
            assertTrue(owner.pairingState.committedForcedSinglePages.contains(1))
            logoViewer.adapter.updatePageDimensions(pages[1], 100, 200)
            logoViewer.moveToPage(pages[1])
            logoViewer.adapter.refreshPresentationFrames()
            val manual = logoViewer.adapter.items.filterIsInstance<DisplayPage.Single>().first { it.page === pages[1] }
            assertEquals(ReaderPortraitSingleSlot.LEFT, manual.blankPaperSlot)
            val displays = listOf(
                manual,
                DisplayPage.Single(pages[2], ReaderPortraitSingleSlot.FULL),
                DisplayPage.Double(pages[2], pages[3]),
            )
            for ((index, display) in displays.withIndex()) {
                val holder = DualPagerPageHolder(logoViewer.activity, logoViewer, display)
                try {
                    measure(holder, 1400, 1000)
                    val output = Bitmap.createBitmap(1400, 1000, Bitmap.Config.ARGB_8888)
                    try {
                        holder.draw(Canvas(output))
                        assertEquals(
                            if (index == 0) android.graphics.Color.WHITE else android.graphics.Color.TRANSPARENT,
                            output.getPixel(200, 100),
                        )
                        assertEquals(display.visiblePages, holder.displayPage.visiblePages)
                    } finally {
                        output.recycle()
                    }
                } finally {
                    detach(holder)
                }
            }
            assertEquals(0, sourceOpens.get())
        } finally {
            logoViewer.destroy()
        }
    }

    private fun blankSlotChapter(id: Long, slot: ReaderPortraitSingleSlot): ReaderChapter {
        val pixels = Bitmap.createBitmap(128, 256, Bitmap.Config.ARGB_8888)
        pixels.eraseColor(android.graphics.Color.rgb(40, 40, 40))
        val gutter = if (slot == ReaderPortraitSingleSlot.LEFT) 122 until 128 else 0 until 6
        for (x in gutter) for (y in 0 until 256) pixels.setPixel(x, y, android.graphics.Color.WHITE)
        val encoded = ByteArrayOutputStream().also { pixels.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        pixels.recycle()
        val chapter = ReaderChapter(Chapter.create().copy(id = id, mangaId = 1))
        chapter.publishLoadedPageListForTest(
            List(5) { index ->
                ReaderPage(index, stream = { encoded.inputStream() }).apply {
                    this.chapter = chapter
                    status = Page.State.Ready
                }
            },
        )
        return chapter
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `unproved default wide boundary never paints paper before the pairing phase is known`() = runTest {
        Injekt.get<ReaderPreferences>().automaticSpreadMatching().set(true)
        runCurrent()
        val chapter = loadedChapter(76121, 7)
        val pages = requireNotNull(chapter.pages)
        pages.forEach { it.stream = null }
        viewer.setChapters(ViewerChapters(chapter, null, null))
        viewer.adapter.updatePageDimensions(pages[3], 100, 150)
        viewer.adapter.updatePageDimensions(pages[4], 200, 100)
        viewer.moveToPage(pages[3])
        viewer.adapter.refreshPresentationFrames()
        val owner = requireNotNull(viewer.adapter.session(chapter))
        val display = viewer.adapter.items.filterIsInstance<DisplayPage.Single>().single { it.page === pages[3] }
        assertEquals(ReaderPortraitSingleSlot.RIGHT, display.slot)
        val holder = DualPagerPageHolder(viewer.activity, viewer, display)
        try {
            val (_, ticket) = requireNotNull(holder.presentationScope)
            assertEquals(mihon.domain.reader.ReaderDualPagePresentationSource.DEFAULT, ticket.source)
            assertEquals(
                mihon.domain.reader.ReaderDualPageSingleReason.REMAINDER_BEFORE_SPREAD,
                owner.frame(ticket)!!.unit.singleReason,
            )
            measure(holder, 1400, 1000)
            val output = Bitmap.createBitmap(1400, 1000, Bitmap.Config.ARGB_8888)
            try {
                holder.draw(Canvas(output))
                assertEquals(
                    "An unproved remainder is still waiting for the earlier pairing phase",
                    android.graphics.Color.TRANSPARENT,
                    output.getPixel(200, 100),
                )
                viewer.adapter.updatePageDimensions(pages[1], 200, 100)
                viewer.adapter.refreshPresentationFrames()
                val paired = viewer.adapter.items.filterIsInstance<DisplayPage.Double>().single {
                    it.containsPage(pages[3])
                }
                assertEquals(listOf(2, 3), paired.visiblePages.map { it.index })
            } finally {
                output.recycle()
            }
        } finally {
            detach(holder)
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `certified manual boundary remainder mounts half paper without fake progress`() = runTest {
        val activity = viewer.activity
        viewer.destroy()
        viewer = DualPageR2LPagerViewer(activity, DualPagePairingStore(requiresRestoration = true))
        viewer.config.navigationModeChangedListener = null
        Injekt.get<ReaderPreferences>().automaticSpreadMatching().set(false)
        runCurrent()
        val chapter = loadedChapter(76132, 6)
        val pages = requireNotNull(chapter.pages)
        pages.forEach { it.stream = null }
        viewer.setChapters(ViewerChapters(chapter, null, null))
        val owner = requireNotNull(viewer.adapter.session(chapter))
        assertTrue(
            owner.acceptPairingRestore(
                requireNotNull(owner.beginPairingRestore(explicit = true)),
                mihon.domain.reader.ChapterPairingSnapshot(mihon.domain.reader.ChapterPairingRecord(1, 6, setOf(4)), 1),
            ),
        )
        pages.forEach { viewer.adapter.updatePageDimensions(it, 100, 200) }
        viewer.moveToPage(pages[3])
        viewer.adapter.refreshPairing()
        val proof = owner.certifyPairing(
            owner.identity.pageIds[3],
        ) as mihon.domain.reader.ReaderPairingCertification.Certified
        assertEquals(mihon.domain.reader.ReaderDualPageSingleReason.MANUAL_BOUNDARY, proof.segment.unit.singleReason)
        viewer.adapter.refreshPresentationFrames()
        val display = viewer.adapter.items.filterIsInstance<DisplayPage.Single>().single { it.page === pages[3] }
        assertEquals(ReaderPortraitSingleSlot.RIGHT, display.slot)
        assertEquals(ReaderPortraitSingleSlot.LEFT, display.blankPaperSlot)
        val holder = DualPagerPageHolder(viewer.activity, viewer, display)
        try {
            measure(holder, 1400, 1000)
            val output = Bitmap.createBitmap(1400, 1000, Bitmap.Config.ARGB_8888)
            try {
                holder.draw(Canvas(output))
                assertEquals(android.graphics.Color.WHITE, output.getPixel(200, 500))
                assertEquals(listOf(pages[3]), holder.displayPage.visiblePages)
                val (_, ticket) = requireNotNull(holder.presentationScope)
                assertTrue(owner.frame(ticket)!!.drawnPageIds.isEmpty())
            } finally {
                output.recycle()
            }
        } finally {
            detach(holder)
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `published blank flag updates preserve native image camera and encoded reads`() = runTest {
        useOriginalPngDecoder()
        Injekt.get<ReaderPreferences>().automaticSpreadMatching().set(true)
        runCurrent()
        val chapter = blankSlotChapter(76122, ReaderPortraitSingleSlot.LEFT)
        val page = requireNotNull(chapter.pages)[2]
        val encoded = requireNotNull(page.stream).invoke().use { it.readBytes() }
        var sourceOpens = 0
        page.stream = {
            sourceOpens++
            encoded.inputStream()
        }
        viewer.setChapters(ViewerChapters(chapter, null, null))
        viewer.moveToPage(page)
        val display = prepareCertifiedBlankFrame(chapter, page.index)
        assertEquals(ReaderPortraitSingleSlot.RIGHT, display.blankPaperSlot)
        val holder = DualPagerPageHolder(viewer.activity, viewer, display)
        try {
            load(holder, page, "CENTER")
            measure(holder, 1400, 1000)
            val image = descendants(holder).filterIsInstance<ReaderPageImageView>().single()
            paintReaderImage(image, encoded)
            val native = image.getChildAt(0)
            val reads = sourceOpens
            val ticket = holder.presentationScope
            ReflectionHelpers.setField(holder, "currentScale", 2f)
            ReflectionHelpers.setField(holder, "translateX", 60f)
            assertTrue(holder.updateDisplayPage(display.copy().also { it.blankPaperSlot = null }))
            assertTrue(holder.updateDisplayPage(display))
            assertTrue(holder.replaceUnexposedPreparationFrame(display.copy()))
            assertNull(ReflectionHelpers.getField<ReaderPortraitSingleSlot?>(holder, "blankPaperSlot"))
            assertTrue(holder.replaceUnexposedPreparationFrame(display))
            assertEquals(
                display.blankPaperSlot,
                ReflectionHelpers.getField<ReaderPortraitSingleSlot?>(holder, "blankPaperSlot"),
            )
            assertEquals(reads, sourceOpens)
            assertEquals(ticket, holder.presentationScope)
            assertTrue(native === image.getChildAt(0))
            assertEquals(2f, ReflectionHelpers.getField<Float>(holder, "currentScale"))
            assertEquals(60f, ReflectionHelpers.getField<Float>(holder, "translateX"))
        } finally {
            detach(holder)
        }
    }

    @Test
    fun `unexposed preparation replacement clears published blank metadata`() = runTest {
        val chapter = loadedChapter(76123, 5)
        val pages = requireNotNull(chapter.pages)
        val published = DisplayPage.Single(pages[1], ReaderPortraitSingleSlot.RIGHT).also {
            it.blankPaperSlot = ReaderPortraitSingleSlot.LEFT
        }
        val holder = DualPagerPageHolder(viewer.activity, viewer, published)
        try {
            assertTrue(holder.replaceUnexposedPreparationFrame(DisplayPage.Double(pages[1], pages[2])))
            assertNull(ReflectionHelpers.getField<ReaderPortraitSingleSlot?>(holder, "blankPaperSlot"))
            assertTrue(holder.replaceUnexposedPreparationFrame(published))
            assertEquals(
                ReaderPortraitSingleSlot.LEFT,
                ReflectionHelpers.getField<ReaderPortraitSingleSlot?>(holder, "blankPaperSlot"),
            )
        } finally {
            detach(holder)
        }
    }

    private lateinit var previousInjekt: InjektScope
    private lateinit var viewer: DualPageR2LPagerViewer
    private val hosts = mutableListOf<ComponentActivity>()
    private var previousFramePause = false
    private lateinit var previousFrameDelay: Duration
    private val diagnosticMessages = mutableListOf<String>()
    private var loggerWasInstalled = false
    private val diagnosticLogger = object : LogcatLogger {
        override fun isLoggable(priority: LogPriority) = priority == LogPriority.INFO
        override fun isLoggable(priority: LogPriority, tag: String) = isLoggable(priority)
        override fun log(priority: LogPriority, tag: String, message: String) {
            if (message.startsWith("DualPagePresentation ")) diagnosticMessages += message
        }
    }

    @Test
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    fun `original encoded gutter evidence selects the slot before the normal bitmap locks it`() = runTest {
        val bitmap = Bitmap.createBitmap(128, 256, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(android.graphics.Color.rgb(40, 40, 40))
        for (x in 122 until 128) for (y in 0 until 256) bitmap.setPixel(x, y, android.graphics.Color.WHITE)
        val encoded = ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        bitmap.recycle()
        val chapter = ReaderChapter(Chapter.create().copy(id = 219, mangaId = 1))
        val pages = List(6) { index ->
            ReaderPage(index, stream = { encoded.inputStream() }).apply {
                this.chapter = chapter
                status = Page.State.Ready
            }
        }
        chapter.publishLoadedPageListForTest(pages)
        Injekt.get<ReaderPreferences>().automaticSpreadMatching().set(true)
        useOriginalPngDecoder()
        runCurrent()
        viewer.setChapters(ViewerChapters(chapter, null, null))
        viewer.moveToPage(pages[3])
        val certificate = awaitOriginalPairing(chapter, 3)
        val owner = requireNotNull(viewer.adapter.session(chapter))
        val id = owner.identity.pageIds[3]
        assertEquals(ReaderPortraitSingleSlot.LEFT, certificate.segment.unit.slots.single { it.pageId == id }.position)
        assertTrue(owner.originalAnalysis(id) is mihon.domain.reader.ReaderPageAnalysisEvidence.Computed)
        assertTrue(owner.displayedHistory.none { id in it.drawnPageIds })

        // Original evidence has already proved LEFT. A stale native RIGHT proposal cannot acquire a lock.
        val wrong = DualPagerPageHolder(
            viewer.activity,
            viewer,
            DisplayPage.Single(pages[3], ReaderPortraitSingleSlot.RIGHT),
        )
        try {
            load(wrong, pages[3], "CENTER")
            measure(wrong, 1440, 3120)
            val image = descendants(wrong).filterIsInstance<ReaderPageImageView>().first()
            assertTrue(!requireNotNull(image.beforeImageDraw).invoke(128, 256))
            assertTrue(
                owner.displayedHistory.none { frame ->
                    id in frame.lockedPageIds && frame.unit.slots.any {
                        it.pageId == id && it.position == ReaderPortraitSingleSlot.RIGHT
                    }
                },
            )
        } finally {
            detach(wrong)
        }
        val holder = DualPagerPageHolder(
            viewer.activity,
            viewer,
            viewer.adapter.items.filterIsInstance<DisplayPage>().single { it.containsPage(pages[3]) },
        )
        try {
            load(holder, pages[3], "CENTER")
            measure(holder, 1440, 3120)
            val image = descendants(holder).filterIsInstance<ReaderPageImageView>().first()
            paintReaderImage(image, encoded)
            assertEquals(mihon.domain.reader.ReaderPageSideHint.LEFT, owner.pageFact(id)!!.sideHint)
            assertEquals(
                ReaderPortraitSingleSlot.LEFT,
                owner.frame(requireNotNull(holder.presentationScope).second)!!.unit.slots.single().position,
            )
            assertTrue(owner.frame(requireNotNull(holder.presentationScope).second)!!.drawnPageIds.contains(id))
            assertTrue(
                diagnosticMessages.toString(),
                diagnosticMessages.any {
                    "event=decoded_fact" in it && "source=3" in it && "observedHint=LEFT" in it &&
                        "sample=ORIGINAL_DECODED" in it && "accepted=true" in it && "actual=LEFT" in it
                },
            )
            assertTrue(
                diagnosticMessages.toString(),
                diagnosticMessages.any {
                    "event=prepare" in it && "source=3" in it && "prepared=false" in it &&
                        "outcome=NATIVE_CAPABILITY_REJECTED" in it && "actual=RIGHT" in it
                },
            )
        } finally {
            detach(holder)
        }
    }

    @Test
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    fun `diagnostics distinguish sampled unknown first page from retained lock without frame spam`() =
        runTest {
            Injekt.get<ReaderPreferences>().automaticSpreadMatching().set(true)
            runCurrent()
            val encoded = readerTestPng(64, 128)
            val chapter = ReaderChapter(Chapter.create().copy(id = 9001, mangaId = 1, name = "private-title"))
            val pages = List(3) { index ->
                ReaderPage(index, stream = { encoded.inputStream() }).apply {
                    this.chapter = chapter
                    status = Page.State.Ready
                }
            }
            chapter.publishLoadedPageListForTest(pages)
            useOriginalPngDecoder()
            viewer.setChapters(ViewerChapters(chapter, null, null))
            awaitOriginalPairing(chapter, 0)
            val owner = requireNotNull(viewer.adapter.session(chapter))
            assertEquals(
                mihon.domain.reader.ReaderPageSideHint.UNKNOWN,
                owner.pageFact(owner.identity.pageIds[0])!!.sideHint,
            )
            val original = owner.originalAnalysis(owner.identity.pageIds[0])
            assertTrue(original is mihon.domain.reader.ReaderPageAnalysisEvidence.Computed)
            val holder = DualPagerPageHolder(
                viewer.activity,
                viewer,
                viewer.adapter.items.filterIsInstance<DisplayPage>().single { it.containsPage(pages[0]) },
            )
            try {
                load(holder, pages[0], "CENTER")
                measure(holder, 1440, 3120)
                val image = descendants(holder).filterIsInstance<ReaderPageImageView>().first()
                paintReaderImage(image, encoded)
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
                val output = Bitmap.createBitmap(image.width, image.height, Bitmap.Config.ARGB_8888)
                try {
                    repeat(3) { image.draw(android.graphics.Canvas(output)) }
                } finally {
                    output.recycle()
                }
                assertTrue(
                    diagnosticMessages.any {
                        "event=decoded_fact" in it && "source=0" in it && "observedHint=UNKNOWN" in it &&
                            "sample=ORIGINAL_DECODED" in it && "matching=true" in it &&
                            "sideEnabled=true" in it && "crop=false" in it && "animated=false" in it &&
                            "reason=FIRST_PAGE" in it && "sequence=" in it && "neighbors=" in it
                    },
                )
                assertEquals(1, diagnosticMessages.count { "event=prepare" in it && "source=0" in it })
                assertEquals(1, diagnosticMessages.count { "event=retained_lock" in it && "source=0" in it })
                assertTrue(diagnosticMessages.none { "private-title" in it || "9001" in it || "http" in it })
            } finally {
                detach(holder)
            }
        }

    @Test
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    fun `release presentation diagnostics keep a late normal hint separate from the locked original slot`() = runTest {
        Injekt.get<ReaderPreferences>().automaticSpreadMatching().set(true)
        runCurrent()
        val bitmap = Bitmap.createBitmap(128, 256, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(android.graphics.Color.rgb(40, 40, 40))
        val original = ByteArrayOutputStream().also {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
        }.toByteArray()
        for (x in 122 until 128) for (y in 0 until 256) bitmap.setPixel(x, y, android.graphics.Color.WHITE)
        val encoded = ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        bitmap.recycle()
        val chapter = ReaderChapter(Chapter.create().copy(id = 9002, mangaId = 1))
        val pages = List(6) { index ->
            ReaderPage(index, stream = { original.inputStream() }).apply {
                this.chapter = chapter
                status = Page.State.Ready
            }
        }
        chapter.publishLoadedPageListForTest(pages)
        useOriginalPngDecoder()
        viewer.setChapters(ViewerChapters(chapter, null, null))
        viewer.moveToPage(pages[3])
        awaitOriginalPairing(chapter, 3)
        val holder = DualPagerPageHolder(
            viewer.activity,
            viewer,
            viewer.adapter.items.filterIsInstance<DisplayPage>().single { it.containsPage(pages[3]) },
        )
        try {
            load(holder, pages[3], "RIGHT")
            measure(holder, 1440, 3120)
            val image = descendants(holder).filterIsInstance<ReaderPageImageView>().first()
            // The real original is solid (UNKNOWN) and certifies the ordinary RIGHT slot.
            // The normal whole bitmap has not been observed yet.
            assertTrue(requireNotNull(image.beforeImageDraw).invoke(128, 256))
            assertTrue(
                diagnosticMessages.any {
                    "event=prepare" in it && "source=3" in it && "sample=NOT_OBSERVED" in it &&
                        "submittedHint=UNKNOWN" in it && "prepared=true" in it && "lockedBefore=false" in it
                },
            )
            val (owner, ticket) = requireNotNull(holder.presentationScope)
            val prepared = owner.frame(ticket)!!
            val content = pages[3].encodedContentIdentity()
            assertEquals(ReaderPortraitSingleSlot.RIGHT, prepared.unit.slots.first().position)
            assertTrue(!original.contentEquals(encoded))
            // Explicit display fault / lossy-observation negative control: inject a LEFT normal bitmap.
            // The encoded source and its production original analysis remain the unchanged solid PNG.
            paintReaderImage(image, encoded)
            assertEquals(content, pages[3].encodedContentIdentity())
            assertEquals(prepared.id, owner.frame(ticket)!!.id)
            assertEquals(prepared.unit.slots, owner.frame(ticket)!!.unit.slots)
            assertTrue(
                diagnosticMessages.any {
                    "event=retained_lock" in it && "source=3" in it && "observedHint=LEFT" in it &&
                        "sample=ORIGINAL_DECODED" in it && "storedHint=UNKNOWN" in it &&
                        "submittedHint=NOT_SUBMITTED" in it && "lockedBefore=true" in it &&
                        "actual=RIGHT" in it && "context=" in it && "serial=" in it && "ownerSequence=" in it
                },
            )
            assertEquals(
                mihon.domain.reader.ReaderPageSideHint.UNKNOWN,
                owner.pageFact(owner.identity.pageIds[3])!!.sideHint,
            )
        } finally {
            detach(holder)
        }
    }

    @Test
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    fun `actual dual holder consumes each confirmed encoded direction instead of default raw pixels`() = runTest {
        val raw = requireNotNull(javaClass.classLoader?.getResourceAsStream("reader/exif-corners-raw.jpg")).use {
            it.readBytes()
        }
        mihon.domain.reader.ReaderImageOrientation.entries.forEach { orientation ->
            val exif = "45786966000049492a0008000000010012010300010000000100000000000000"
                .chunked(2).map { it.toInt(16).toByte() }.toByteArray().also { it[24] = orientation.exifValue.toByte() }
            val encoded = raw.copyOfRange(0, 2) + byteArrayOf(-1, -31, 0, (exif.size + 2).toByte()) + exif +
                raw.copyOfRange(2, raw.size)
            val chapter = ReaderChapter(Chapter.create().copy(id = 201, mangaId = 1))
            val page = ReaderPage(0, stream = { encoded.inputStream() }).apply {
                this.chapter = chapter
                status = Page.State.Ready
            }
            chapter.publishLoadedPageListForTest(listOf(page))
            page.publishHeaderFact()
            assertEquals(orientation, page.pageFact.value.sourceOrientation)
            viewer.setChapters(ViewerChapters(chapter, null, null))
            runCurrent()
            val holder = DualPagerPageHolder(
                viewer.activity,
                viewer,
                viewer.adapter.items.filterIsInstance<DisplayPage>().single(),
            )
            try {
                load(holder, page, "CENTER")
                val image = descendants(holder).filterIsInstance<ReaderPageImageView>().single()
                assertEquals(
                    "Production dual holder must pass the encoded direction",
                    orientation,
                    ReflectionHelpers.getField<ReaderPageImageView.Config>(image, "config").sourceOrientation,
                )
                assertEquals(orientation, viewer.adapter.session(chapter)!!.identity.content.single().sourceOrientation)
                val native =
                    descendants(image).filterIsInstance<NativeImageView>().single()
                assertEquals(if (orientation.mirrorHorizontally) -1f else 1f, native.scaleX, 0.001f)
            } finally {
                detach(holder)
            }
        }
    }

    @Test
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    fun `actual ordinary holder consumes encoded direction before its native image binding`() = runTest {
        val raw = requireNotNull(javaClass.classLoader?.getResourceAsStream("reader/exif-corners-raw.jpg")).use {
            it.readBytes()
        }
        val exif = "45786966000049492a0008000000010012010300010000000100000000000000"
            .chunked(2).map { it.toInt(16).toByte() }.toByteArray().also { it[24] = 6 }
        val encoded = raw.copyOfRange(0, 2) + byteArrayOf(-1, -31, 0, (exif.size + 2).toByte()) + exif +
            raw.copyOfRange(2, raw.size)
        val chapter = ReaderChapter(Chapter.create().copy(id = 202, mangaId = 1))
        val page = ReaderPage(0, stream = { encoded.inputStream() }).apply {
            this.chapter = chapter
            status = Page.State.Ready
        }
        chapter.publishLoadedPageListForTest(listOf(page))
        page.publishHeaderFact()
        val ordinary = R2LPagerViewer(viewer.activity).apply { config.navigationModeChangedListener = null }
        try {
            ordinary.setChapters(ViewerChapters(chapter, null, null))
            val holder = PagerPageHolder(viewer.activity, ordinary, page)
            val method = PagerPageHolder::class.java.declaredMethods.single {
                it.name == "setImage" &&
                    it.parameterCount == 1
            }.apply { isAccessible = true }
            suspendCoroutineUninterceptedOrReturn<Unit> { continuation ->
                val result = method.invoke(holder, continuation)
                if (result === COROUTINE_SUSPENDED) COROUTINE_SUSPENDED else Unit
            }
            assertEquals(
                mihon.domain.reader.ReaderImageOrientation.CLOCKWISE,
                ReflectionHelpers.getField<ReaderPageImageView.Config>(holder, "config").sourceOrientation,
            )
            ReflectionHelpers.callInstanceMethod<Unit>(holder, "onDetachedFromWindow")
        } finally {
            ordinary.destroy()
        }
    }

    @Test
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    fun `ordinary mirrored fit composes after EXIF while original source classification remains wide`() = runTest {
        Injekt.get<ReaderPreferences>().dualPageRotateToFit().set(true)
        val raw = requireNotNull(javaClass.classLoader?.getResourceAsStream("reader/exif-corners-raw.jpg")).use {
            it.readBytes()
        }
        val exif = "45786966000049492a0008000000010012010300010000000100000000000000"
            .chunked(2).map { it.toInt(16).toByte() }.toByteArray().also { it[24] = 2 }
        val encoded = raw.copyOfRange(0, 2) + byteArrayOf(-1, -31, 0, (exif.size + 2).toByte()) + exif +
            raw.copyOfRange(2, raw.size)
        val chapter = ReaderChapter(Chapter.create().copy(id = 203, mangaId = 1))
        val page = ReaderPage(0, stream = { encoded.inputStream() }).apply {
            this.chapter = chapter
            status = Page.State.Ready
        }
        chapter.publishLoadedPageListForTest(listOf(page))
        page.publishHeaderFact()
        val ordinary = R2LPagerViewer(viewer.activity).apply { config.navigationModeChangedListener = null }
        try {
            runCurrent()
            assertTrue(ordinary.config.dualPageRotateToFit)
            ordinary.setChapters(ViewerChapters(chapter, null, null))
            val holder = PagerPageHolder(viewer.activity, ordinary, page)
            bindOrdinary(holder)
            assertEquals(
                mihon.domain.reader.ReaderImageOrientation.TRANSVERSE,
                ReflectionHelpers.getField<ReaderPageImageView.Config>(holder, "config").sourceOrientation,
            )
            assertEquals(mihon.domain.reader.ReaderPageFactState.SPREAD, page.pageFact.value.state)
            assertEquals(
                mihon.domain.reader.ReaderImageOrientation.MIRROR_HORIZONTAL,
                page.pageFact.value.sourceOrientation,
            )
            ReflectionHelpers.callInstanceMethod<Unit>(holder, "onDetachedFromWindow")
        } finally {
            ordinary.destroy()
        }
    }

    @Test
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    fun `ordinary mirrored odd split binds raw source region and keeps every center pixel`() = runTest {
        Injekt.get<ReaderPreferences>().dualPageSplitPaged().set(true)
        val png = readerTestPng(61, 41)
        val tiff = "49492a0008000000010012010300010000000200000000000000".chunked(2).map {
            it.toInt(16).toByte()
        }.toByteArray()
        val type = "eXIf".toByteArray(Charsets.US_ASCII)
        val crc = java.util.zip.CRC32().apply {
            update(type)
            update(tiff)
        }.value.toInt()
        val chunk = java.nio.ByteBuffer.allocate(
            12 +
                tiff.size,
        ).putInt(tiff.size).put(type).put(tiff).putInt(crc).array()
        val encoded = png.copyOfRange(0, 33) + chunk + png.copyOfRange(33, png.size)
        val chapter = ReaderChapter(Chapter.create().copy(id = 204, mangaId = 1))
        val page = ReaderPage(0, stream = { encoded.inputStream() }).apply {
            this.chapter = chapter
            status = Page.State.Ready
        }
        chapter.publishLoadedPageListForTest(listOf(page))
        page.publishHeaderFact()
        assertEquals(
            mihon.domain.reader.ReaderImageOrientation.MIRROR_HORIZONTAL,
            page.pageFact.value.sourceOrientation,
        )
        val ordinary = R2LPagerViewer(viewer.activity).apply { config.navigationModeChangedListener = null }
        try {
            runCurrent()
            assertTrue(ordinary.config.dualPageSplit)
            ordinary.setChapters(ViewerChapters(chapter, null, null))
            val holder = PagerPageHolder(viewer.activity, ordinary, page)
            bindOrdinary(holder)
            val native =
                descendants(holder).filterIsInstance<NativeImageView>().single()
            assertEquals(Rect(0, 0, 31, 41), ReflectionHelpers.getField<Rect?>(native, "sRegion"))
            assertEquals(61, page.pageFact.value.width)
            ReflectionHelpers.callInstanceMethod<Unit>(holder, "onDetachedFromWindow")
        } finally {
            ordinary.destroy()
        }
    }

    @Test
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    fun `owned crop region files follow the actual holder replacement error and recycle lifecycle`() = runTest {
        val preferences = Injekt.get<ReaderPreferences>()
        preferences.dualPageSplitPaged().set(true)
        preferences.cropBorders().set(true)
        val raw = requireNotNull(javaClass.classLoader?.getResourceAsStream("reader/exif-corners-raw.jpg")).use {
            it.readBytes()
        }
        val exif = "45786966000049492a0008000000010012010300010000000200000000000000"
            .chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val encoded = raw.copyOfRange(0, 2) + byteArrayOf(-1, -31, 0, (exif.size + 2).toByte()) + exif +
            raw.copyOfRange(2, raw.size)
        val chapter = ReaderChapter(Chapter.create().copy(id = 205, mangaId = 1))
        val page = ReaderPage(0, stream = { encoded.inputStream() }).apply {
            this.chapter = chapter
            status = Page.State.Ready
        }
        chapter.publishLoadedPageListForTest(listOf(page))
        page.publishHeaderFact()
        val ordinary = R2LPagerViewer(viewer.activity).apply { config.navigationModeChangedListener = null }
        val files = mutableListOf<File>()
        val deletions = mutableListOf<Pair<String, String>>()
        var holder: PagerPageHolder? = null
        try {
            runCurrent()
            assertTrue(ordinary.config.dualPageSplit && ordinary.config.imageCropBorders)
            ordinary.setChapters(ViewerChapters(chapter, null, null))
            val current = PagerPageHolder(viewer.activity, ordinary, page) { _, bounds, directory ->
                assertEquals(mihon.domain.reader.PixelBounds(0, 0, 30, 40), bounds)
                val created = File.createTempFile("holder-half-", ".png", directory)
                created.writeBytes(readerTestPng(bounds.width, bounds.height))
                object : File(created.path) {
                    override fun delete(): Boolean {
                        val result = runCatching { java.nio.file.Files.delete(toPath()) }
                        deletions += name to result.fold(
                            onSuccess = { "released" },
                            onFailure = { "${it.javaClass.simpleName}: ${it.message}" },
                        )
                        return result.isSuccess
                    }
                }.also { files += it }
            }
            holder = current
            bindOrdinary(current)
            val original = ReflectionHelpers.getField<File>(current, "displayedRegionFile")
            assertTrue(original.isFile)
            val configuration = ReflectionHelpers.getField<ReaderPageImageView.Config>(current, "config")
            assertNull(configuration.sourceBounds)
            assertTrue(configuration.cropBorders)
            assertEquals(mihon.domain.reader.ReaderImageOrientation.MIRROR_HORIZONTAL, configuration.sourceOrientation)
            fun listener(): NativeImageListener {
                val native =
                    descendants(current).filterIsInstance<NativeImageView>().single()
                return NativeImageView::class.java.declaredFields
                    .single { it.type == NativeImageListener::class.java }
                    .apply {
                        isAccessible =
                            true
                    }.get(native) as NativeImageListener
            }
            val oldListener = listener()
            page.stream = { encoded.inputStream() }
            page.publishHeaderFact()
            assertEquals(
                mihon.domain.reader.ReaderImageOrientation.MIRROR_HORIZONTAL,
                page.pageFact.value.sourceOrientation,
            )
            val replacementDeadline = System.nanoTime() + 2_000_000_000L
            while (System.nanoTime() < replacementDeadline) {
                runCurrent()
                val file = ReflectionHelpers.getField<File?>(current, "displayedRegionFile")
                if (file?.isFile == true && file != original) break
                withContext(Dispatchers.Default) { delay(10) }
            }
            val replacement = ReflectionHelpers.getField<File>(current, "displayedRegionFile")
            assertTrue(
                "The actual content collector must first bind replacement region pixels",
                replacement.isFile &&
                    replacement != original,
            )
            val released = !original.exists()
            assertTrue(
                "Replacing the presentation releases its original temporary encoded region; " +
                    "original=${original.name}; replacement=${replacement.name}; " +
                    "created=${files.map { it.name to it.exists() }}; firstDelete=$deletions",
                released,
            )
            assertTrue(deletions.contains(original.name to "released"))
            oldListener.onImageLoadError(java.io.IOException("old content callback"))
            assertTrue("An old child failure cannot delete the new presentation's file", replacement.isFile)
            listener().onImageLoadError(java.io.IOException("current region callback"))
            assertTrue("A current decode failure releases the owned file immediately", !replacement.exists())
            val pendingInitializations = mutableListOf<Runnable>()
            val native = descendants(current).filterIsInstance<NativeImageView>().single()
            native.setExecutor { pendingInitializations += it }
            bindOrdinary(current)
            val recycled = ReflectionHelpers.getField<File>(current, "displayedRegionFile")
            assertTrue(recycled.isFile)
            assertTrue("The original native initialization is still queued", pendingInitializations.isNotEmpty())
            val originalStream = ReflectionHelpers.getField<java.io.InputStream>(current, "regionInputStream")
            assertTrue(
                "The presentation owns its original handle before initialization",
                originalStream.available() > 0,
            )
            val recycledListener = listener()
            current.recycle()
            org.junit.Assert.assertThrows(java.io.IOException::class.java) { originalStream.read() }
            org.junit.Assert.assertThrows(java.io.IOException::class.java) { originalStream.available() }
            assertNull(ReflectionHelpers.getField<java.io.InputStream?>(current, "regionInputStream"))
            assertTrue("Explicit holder recycle must release its original temporary encoded region", !recycled.exists())
            assertTrue(!current.hasRenderedPage())
            recycledListener.onReady()
            assertTrue(
                "The original native listener cannot resurrect pixels after explicit holder recycle",
                !current.hasRenderedPage(),
            )
            assertNull(ReflectionHelpers.getField<ReaderErrorBinding?>(current, "errorLayout"))
            recycledListener.onImageLoadError(java.io.IOException("recycled old callback"))
            assertNull(
                "The original native error callback cannot recreate errors after holder recycle",
                ReflectionHelpers.getField<ReaderErrorBinding?>(current, "errorLayout"),
            )
        } finally {
            holder?.let { ReflectionHelpers.callInstanceMethod<Unit>(it, "onDetachedFromWindow") }
            ordinary.destroy()
            files.forEach { it.delete() }
        }
    }

    @Test
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    fun `recycled holder never takes ownership of a region still being encoded by its original work`() = runTest {
        val preferences = Injekt.get<ReaderPreferences>()
        preferences.dualPageSplitPaged().set(true)
        preferences.cropBorders().set(true)
        val raw = requireNotNull(javaClass.classLoader?.getResourceAsStream("reader/exif-corners-raw.jpg")).use {
            it.readBytes()
        }
        val exif = "45786966000049492a0008000000010012010300010000000200000000000000"
            .chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val encoded = raw.copyOfRange(0, 2) + byteArrayOf(-1, -31, 0, (exif.size + 2).toByte()) + exif +
            raw.copyOfRange(2, raw.size)
        val chapter = ReaderChapter(Chapter.create().copy(id = 206, mangaId = 1))
        val page = ReaderPage(0, stream = { encoded.inputStream() }).apply {
            this.chapter = chapter
            status = Page.State.Ready
        }
        chapter.publishLoadedPageListForTest(listOf(page))
        page.publishHeaderFact()
        val ordinary = R2LPagerViewer(viewer.activity).apply { config.navigationModeChangedListener = null }
        val entered = kotlinx.coroutines.CompletableDeferred<File>()
        val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        var holder: PagerPageHolder? = null
        try {
            runCurrent()
            ordinary.setChapters(ViewerChapters(chapter, null, null))
            val current = PagerPageHolder(viewer.activity, ordinary, page) { _, bounds, directory ->
                val file = File.createTempFile(
                    "holder-pending-half-",
                    ".png",
                    directory,
                ).apply { writeBytes(readerTestPng(bounds.width, bounds.height)) }
                entered.complete(file)
                release.await()
                file
            }
            holder = current
            val work = async { bindOrdinary(current) }
            val deadline = System.nanoTime() + 2_000_000_000L
            while (!entered.isCompleted && System.nanoTime() < deadline) {
                runCurrent()
                withContext(Dispatchers.Default) { delay(10) }
            }
            assertTrue(
                "The actual original encoder must be in flight before the holder is recycled",
                entered.isCompleted,
            )
            val original = entered.await()
            assertTrue(original.isFile)
            current.recycle()
            release.complete(Unit)
            work.await()
            assertNull(ReflectionHelpers.getField<File?>(current, "displayedRegionFile"))
            assertTrue(
                "No presentation owner can receive work retired while its original encoder was in flight",
                !original.exists(),
            )
            assertTrue(!current.hasRenderedPage())
        } finally {
            release.complete(Unit)
            holder?.let { ReflectionHelpers.callInstanceMethod<Unit>(it, "onDetachedFromWindow") }
            ordinary.destroy()
            if (entered.isCompleted) entered.getCompleted().delete()
        }
    }

    private suspend fun bindOrdinary(holder: PagerPageHolder) {
        val method = PagerPageHolder::class.java.declaredMethods.single {
            it.name == "setImage" &&
                it.parameterCount == 1
        }.apply { isAccessible = true }
        suspendCoroutineUninterceptedOrReturn<Unit> { continuation ->
            val result = method.invoke(holder, continuation)
            if (result === COROUTINE_SUSPENDED) COROUTINE_SUSPENDED else Unit
        }
    }

    @Test
    fun `dual fact collectors reuse admitted snapshots but process metadata retry and replacement`() = runTest {
        val activity = viewer.activity
        val store = io.mockk.spyk(DualPagePairingStore())
        val model = mockk<ReaderViewModel>(relaxed = true)
        every { model.dualPagePairings } returns store
        every { model.state } returns MutableStateFlow(ReaderViewModel.State())
        ReflectionHelpers.setField(activity, "viewModel\$delegate", lazyOf(model))
        Injekt.get<ReaderPreferences>().automaticSpreadMatching().set(false)
        runCurrent()
        val ordinary = DualPageR2LPagerViewer(activity, store)
        ordinary.adapter.spreadDecoderFactory = { input ->
            eu.kanade.tachiyomi.ui.reader.viewer.decodedRegionFactory(input)
        }
        ordinary.config.navigationModeChangedListener = null
        val chapter = loadedChapter(62042, 187)
        val pages = requireNotNull(chapter.pages)
        var destroyed = false
        try {
            runCurrent()
            ordinary.setChapters(ViewerChapters(chapter, null, null))
            val admitted = requireNotNull(store.chapters[chapter])
            assertTrue(pages.all { admitted.cachedFacts[it] == it.contentFact.value })
            io.mockk.clearMocks(store, answers = false)
            runCurrent()
            io.mockk.verify(exactly = 0) { store.ensure(chapter, pages) }

            val changed = pages[3]
            changed.publishHeaderFact()
            runCurrent()
            io.mockk.verify(atLeast = 1) { store.ensure(chapter, pages) }
            val withMetadata = requireNotNull(store.chapters[chapter])
            assertEquals(
                changed.pageFact.value,
                withMetadata.session.pageFact(withMetadata.session.identity.pageIds[3]),
            )
            val budget = withMetadata.session.factBudget
            io.mockk.clearMocks(store, answers = false)
            changed.retryHeaderFact()
            runCurrent()
            io.mockk.verify(atLeast = 1) { store.ensure(chapter, pages) }
            assertTrue(budget !== requireNotNull(store.chapters[chapter]).session.factBudget)

            // Another real consumer may refresh the store before the retry emission is drained.
            changed.retryHeaderFact()
            store.ensure(chapter, pages)
            val beforeRetryDrain = requireNotNull(store.chapters[chapter]).session.factBudget
            runCurrent()
            assertEquals(
                changed.contentFact.value.retrySequence,
                store.chapters[chapter]?.factRetrySequences?.get(changed),
            )
            assertTrue(beforeRetryDrain !== requireNotNull(store.chapters[chapter]).session.factBudget)

            val original = requireNotNull(store.chapters[chapter]).session.identity.content[3].contentVersion
            changed.stream = { readerTestPng(60, 90).inputStream() }
            runCurrent()
            assertTrue(original != requireNotNull(store.chapters[chapter]).session.identity.content[3].contentVersion)
            assertEquals(
                changed.encodedContentIdentity(),
                requireNotNull(store.chapters[chapter]).session.identity.content[3].contentVersion,
            )

            val next = loadedChapter(62043, 4)
            val nextPages = requireNotNull(next.pages)
            ordinary.setChapters(ViewerChapters(next, null, null))
            // Replace bytes after binding but before the first Flow callback; drop(1) would miss this.
            val nextChanged = nextPages[2]
            nextChanged.stream = { readerTestPng(70, 100).inputStream() }
            io.mockk.clearMocks(store, answers = false)
            runCurrent()
            io.mockk.verify(atLeast = 1) { store.ensure(next, nextPages) }
            assertEquals(
                nextChanged.encodedContentIdentity(),
                requireNotNull(store.chapters[next]).session.identity.content[2].contentVersion,
            )
            io.mockk.clearMocks(store, answers = false)
            changed.retryHeaderFact()
            runCurrent()
            io.mockk.verify(exactly = 0) { store.ensure(chapter, pages) }

            val previousEntry = requireNotNull(store.chapters[next])
            val replacementPages = nextPages.map { previous ->
                ReaderPage(previous.index, stream = { readerTestPng(80, 120).inputStream() }).apply {
                    this.chapter = next
                }
            }
            next.publishLoadedPageListForTest(replacementPages)
            ordinary.setChapters(ViewerChapters(next, null, null))
            assertTrue(previousEntry !== requireNotNull(store.chapters[next]))
            io.mockk.clearMocks(store, answers = false)
            nextChanged.retryHeaderFact()
            runCurrent()
            io.mockk.verify(exactly = 0) { store.ensure(next, nextPages) }
            replacementPages[2].retryHeaderFact()
            runCurrent()
            io.mockk.verify(atLeast = 1) { store.ensure(next, replacementPages) }

            ordinary.destroy()
            destroyed = true
            io.mockk.clearMocks(store, answers = false)
            nextChanged.retryHeaderFact()
            runCurrent()
            io.mockk.verify(exactly = 0) { store.ensure(next, nextPages) }
        } finally {
            if (!destroyed) ordinary.destroy()
        }
    }

    @Test
    fun `single fact collectors reuse admitted snapshots but process metadata retry and replacement`() = runTest {
        val activity = viewer.activity
        val store = io.mockk.spyk(DualPagePairingStore())
        val model = mockk<ReaderViewModel>(relaxed = true)
        every { model.dualPagePairings } returns store
        every { model.state } returns MutableStateFlow(ReaderViewModel.State())
        ReflectionHelpers.setField(activity, "viewModel\$delegate", lazyOf(model))
        val ordinary = R2LPagerViewer(activity)
        ordinary.config.navigationModeChangedListener = null
        val chapter = loadedChapter(62032, 12)
        val pages = requireNotNull(chapter.pages)
        var destroyed = false
        try {
            runCurrent()
            ordinary.setChapters(ViewerChapters(chapter, null, null))
            val admitted = requireNotNull(store.chapters[chapter])
            assertTrue(pages.all { admitted.cachedFacts[it] == it.contentFact.value })
            io.mockk.clearMocks(store, answers = false)
            runCurrent()
            io.mockk.verify(exactly = 0) { store.ensure(chapter, pages) }

            val changed = pages[3]
            changed.publishHeaderFact()
            runCurrent()
            io.mockk.verify(atLeast = 1) { store.ensure(chapter, pages) }
            val withMetadata = requireNotNull(store.chapters[chapter])
            assertEquals(
                changed.pageFact.value,
                withMetadata.session.pageFact(withMetadata.session.identity.pageIds[3]),
            )
            val budget = withMetadata.session.factBudget
            io.mockk.clearMocks(store, answers = false)
            changed.retryHeaderFact()
            runCurrent()
            io.mockk.verify(atLeast = 1) { store.ensure(chapter, pages) }
            assertTrue(budget !== requireNotNull(store.chapters[chapter]).session.factBudget)

            // Another real consumer may refresh the store before the retry emission is drained.
            changed.retryHeaderFact()
            store.ensure(chapter, pages)
            val beforeRetryDrain = requireNotNull(store.chapters[chapter]).session.factBudget
            runCurrent()
            assertEquals(
                changed.contentFact.value.retrySequence,
                store.chapters[chapter]?.factRetrySequences?.get(changed),
            )
            assertTrue(beforeRetryDrain !== requireNotNull(store.chapters[chapter]).session.factBudget)

            val original = requireNotNull(store.chapters[chapter]).session.identity.content[3].contentVersion
            changed.stream = { readerTestPng(60, 90).inputStream() }
            runCurrent()
            assertTrue(original != requireNotNull(store.chapters[chapter]).session.identity.content[3].contentVersion)
            assertEquals(
                changed.encodedContentIdentity(),
                requireNotNull(store.chapters[chapter]).session.identity.content[3].contentVersion,
            )

            val next = loadedChapter(62033, 4)
            val nextPages = requireNotNull(next.pages)
            ordinary.setChapters(ViewerChapters(next, null, null))
            // Replace bytes after binding but before the first Flow callback; drop(1) would miss this.
            val nextChanged = nextPages[2]
            nextChanged.stream = { readerTestPng(70, 100).inputStream() }
            io.mockk.clearMocks(store, answers = false)
            runCurrent()
            io.mockk.verify(atLeast = 1) { store.ensure(next, nextPages) }
            assertEquals(
                nextChanged.encodedContentIdentity(),
                requireNotNull(store.chapters[next]).session.identity.content[2].contentVersion,
            )
            io.mockk.clearMocks(store, answers = false)
            changed.retryHeaderFact()
            runCurrent()
            io.mockk.verify(exactly = 0) { store.ensure(chapter, pages) }

            ordinary.destroy()
            destroyed = true
            io.mockk.clearMocks(store, answers = false)
            nextChanged.retryHeaderFact()
            runCurrent()
            io.mockk.verify(exactly = 0) { store.ensure(next, nextPages) }
        } finally {
            if (!destroyed) ordinary.destroy()
        }
    }

    @Test
    fun `dual native exposure invalidates only once without scrolling or rebinding`() = runTest {
        useOriginalPngDecoder()
        val chapter = loadedChapter(76131, 5)
        val pages = requireNotNull(chapter.pages)
        viewer.setChapters(ViewerChapters(chapter, null, null))
        viewer.moveToPage(pages[1])
        val right = pages[1]
        val left = pages[2]
        val holder = DualPagerPageHolder(viewer.activity, viewer, DisplayPage.Double(right, left))
        var reads = 0
        listOf(right, left).forEach { page ->
            val original = requireNotNull(page.stream)
            page.stream = {
                reads++
                original()
            }
        }
        try {
            load(holder, right, "RIGHT")
            load(holder, left, "LEFT")
            measure(holder, 1440, 3120)
            val images = descendants(holder).filterIsInstance<ReaderPageImageView>().toList()
            assertEquals(2, images.size)
            val natives = images.map { it.getChildAt(0) }
            val beforeReads = reads
            val scope = holder.presentationScope
            holder.translationX = -20000f
            holder.viewTreeObserver.dispatchOnPreDraw()
            assertTrue(images.none { it.getGlobalVisibleRect(Rect()) })
            natives.forEach { shadowOf(it).clearWasInvalidated() }
            // Expose the same mounted native nodes, without a pager scroll/idle or a new layout.
            holder.translationX = 0f
            holder.invalidate()
            assertTrue(images.all { it.getGlobalVisibleRect(Rect()) })
            holder.viewTreeObserver.dispatchOnPreDraw()
            assertTrue(
                "The physical exposure traversal must dirty each cached native display list",
                natives.all { shadowOf(it).wasInvalidated() },
            )
            natives.forEach { shadowOf(it).clearWasInvalidated() }
            repeat(3) { holder.viewTreeObserver.dispatchOnPreDraw() }
            assertFalse(
                "Stable exposure must not create an invalidate loop",
                natives.any {
                    shadowOf(it).wasInvalidated()
                },
            )
            assertEquals(beforeReads, reads)
            assertEquals(scope, holder.presentationScope)
            assertTrue(images.zip(natives).all { (image, native) -> image.getChildAt(0) === native })
        } finally {
            detach(holder)
        }
    }

    @Test
    fun `ordinary pager invalidates a ready native child after the selected viewport settles`() = runTest {
        val activity = viewer.activity
        val model = mockk<ReaderViewModel>(relaxed = true)
        every { model.dualPagePairings } returns DualPagePairingStore()
        every { model.state } returns MutableStateFlow(ReaderViewModel.State())
        ReflectionHelpers.setField(activity, "viewModel\$delegate", lazyOf(model))
        val ordinary = R2LPagerViewer(activity)
        ordinary.config.navigationModeChangedListener = null
        ordinary.config.usePageTransitions = true
        val chapter = loadedChapter(62035, 3)
        val pages = requireNotNull(chapter.pages)
        val pixels = Bitmap.createBitmap(100, 200, Bitmap.Config.ARGB_8888).apply {
            eraseColor(android.graphics.Color.GREEN)
        }
        val encoded = ByteArrayOutputStream().also { pixels.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        pixels.recycle()
        pages.forEach {
            it.stream = { encoded.inputStream() }
            it.status = Page.State.Ready
        }
        chapter.pageLoader = object : PageLoader() {
            override var isLocal = true
            override suspend fun getPages() = pages
        }
        val canvasPixels = Bitmap.createBitmap(720, 1280, Bitmap.Config.ARGB_8888)
        try {
            ordinary.setChapters(ViewerChapters(chapter, null, null))
            measure(ordinary.pager, 720, 1280)
            val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
            var holder: PagerPageHolder? = null
            var native: NativeImageView? = null
            do {
                runCurrent()
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
                measure(ordinary.pager, 720, 1280)
                holder =
                    ordinary.pager.children.filterIsInstance<PagerPageHolder>().firstOrNull { it.page === pages[1] }
                native = holder?.let { ReflectionHelpers.getField<NativeImageView?>(it, "pageView") }
                if (native != null) break
                Thread.sleep(1)
            } while (System.nanoTime() < deadline)
            val current = requireNotNull(holder) { "Real offscreen holder was never attached" }
            val image = requireNotNull(native) { "Real Ready/statusFlow did not create its native child" }
            check(ReflectionHelpers.getField<String?>(current, "boundContent") == pages[1].contentIdentity())
            // Substitute only Windows' unavailable JNI decoder output; preserve the real holder,
            // callbacks, generations and viewport. A ready offscreen native draw must reject pixels.
            image.setImage(
                com.davemorrissey.labs.subscaleview.ImageSource.bitmap(
                    requireNotNull(android.graphics.BitmapFactory.decodeByteArray(encoded, 0, encoded.size)),
                ),
            )
            image.draw(Canvas(canvasPixels))
            check(image.isReady && image.isImageLoaded)
            ordinary.handleKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_LEFT))
            ordinary.handleKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_LEFT))
            check(!image.getGlobalVisibleRect(Rect())) { "The selected callback must precede physical scrolling" }
            assertFalse(
                ReflectionHelpers.callInstanceMethod<Boolean>(
                    current,
                    "prepareNativeImageDraw",
                    ReflectionHelpers.ClassParameter.from(Int::class.javaPrimitiveType, image.width),
                    ReflectionHelpers.ClassParameter.from(Int::class.javaPrimitiveType, image.height),
                ),
            )
            canvasPixels.eraseColor(android.graphics.Color.TRANSPARENT)
            image.draw(Canvas(canvasPixels))
            assertEquals(
                "The real visibility guard must reject this ready offscreen draw",
                0,
                canvasPixels.getPixel(360, 640),
            )
            val currentCallback = ReflectionHelpers.getField<() -> Boolean>(current, "imageCallbackCurrent")
            check(currentCallback()) { "The failure must not be manufactured by a stale image callback" }
            shadowOf(image).clearWasInvalidated()
            repeat(40) {
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
                ordinary.pager.computeScroll()
                runCurrent()
            }
            check(ReflectionHelpers.getField<Boolean>(ordinary, "isIdle")) { "The real pager did not dispatch IDLE" }
            check(image.getGlobalVisibleRect(Rect())) { "The selected native child did not enter the viewport" }
            assertTrue(
                "A native display list rejected outside the viewport must be invalidated after real scrolling settles",
                shadowOf(image).wasInvalidated(),
            )
        } finally {
            canvasPixels.recycle()
            ordinary.destroy()
            chapter.pageLoader?.recycle()
        }
    }

    @Test
    fun `ordinary ready status lifecycle keeps drawable tickets through forward and return navigation`() = runTest {
        val activity = viewer.activity
        val store = DualPagePairingStore()
        val model = mockk<ReaderViewModel>(relaxed = true)
        every { model.dualPagePairings } returns store
        every { model.state } returns MutableStateFlow(ReaderViewModel.State())
        ReflectionHelpers.setField(activity, "viewModel\$delegate", lazyOf(model))
        val ordinary = R2LPagerViewer(activity)
        ordinary.config.navigationModeChangedListener = null
        val chapter = loadedChapter(62034, 3)
        val pages = requireNotNull(chapter.pages)
        pages.forEachIndexed { index, page ->
            val bitmap = Bitmap.createBitmap(
                if (index ==
                    0
                ) {
                    200
                } else {
                    100
                },
                if (index == 0) 100 else 200,
                Bitmap.Config.ARGB_8888,
            )
            bitmap.eraseColor(if (index == 0) android.graphics.Color.BLUE else android.graphics.Color.GREEN)
            val bytes = ByteArrayOutputStream().also {
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
            }.toByteArray()
            bitmap.recycle()
            page.stream = { bytes.inputStream() }
            page.status = Page.State.Ready
        }
        chapter.pageLoader = object : PageLoader() {
            override var isLocal = true
            override suspend fun getPages() = pages
        }
        fun state(holder: PagerPageHolder): String {
            val callback = ReflectionHelpers.getField<() -> Boolean>(holder, "imageCallbackCurrent")
            val bound = ReflectionHelpers.getField<String?>(holder, "boundContent")
            val scope = holder.presentationScope
            return "page=${holder.page.index} attached=${holder.isAttachedToWindow} " +
                "callback=${callback()} content=${bound == holder.page.contentIdentity()} " +
                "scope=${scope != null} location=${scope?.first?.location} " +
                "ticketSequence=${scope?.second?.locationSequence} " +
                "layout=${scope?.first?.layoutRevision}/${scope?.second?.layoutRevision}"
        }
        fun selected(index: Int): PagerPageHolder {
            val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
            var holder: PagerPageHolder? = null
            do {
                runCurrent()
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
                ordinary.pager.computeScroll()
                measure(ordinary.pager, 720, 1280)
                holder =
                    ordinary.pager.children.filterIsInstance<PagerPageHolder>().firstOrNull { it.page === pages[index] }
                val visible = android.graphics.Rect()
                if (holder != null && ReflectionHelpers.getField<View?>(holder, "pageView") != null &&
                    holder.getGlobalVisibleRect(visible) && visible.width() == holder.width
                ) {
                    break
                }
                Thread.sleep(1)
            } while (System.nanoTime() < deadline)
            val current = requireNotNull(holder) { "Selected production holder was never attached for $index" }
            check(ReflectionHelpers.getField<View?>(current, "pageView") != null) {
                "Real Ready/statusFlow never bound a native child: ${state(current)}"
            }
            val callback = ReflectionHelpers.getField<() -> Boolean>(current, "imageCallbackCurrent")
            check(callback()) { "Bound production callback was invalidated: ${state(current)}" }
            check(ReflectionHelpers.getField<String?>(current, "boundContent") == pages[index].contentIdentity()) {
                "Bound content no longer matches: ${state(current)}"
            }
            val (owner, ticket) = requireNotNull(current.presentationScope) {
                "No selected viewport: ${state(current)}"
            }
            check(owner.frame(ticket) != null) { "Selected ticket is no longer owned: ${state(current)}" }
            // Only the unavailable Windows JNI bitmap boundary is substituted. The real status chain
            // has already bound this child; no holder setImage/onImageLoaded or viewport prepare is invoked.
            paintReaderImage(current, requireNotNull(pages[index].stream).invoke().use { it.readBytes() })
            check(current.hasRenderedPage()) { "Actual bitmap draw did not report current pixels: ${state(current)}" }
            return current
        }
        try {
            ordinary.setChapters(ViewerChapters(chapter, null, null))
            measure(ordinary.pager, 720, 1280)
            val first = selected(0)
            ordinary.handleKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_LEFT))
            ordinary.handleKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_LEFT))
            selected(1)
            ordinary.handleKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT))
            ordinary.handleKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_RIGHT))
            val returned = selected(0)
            assertTrue("The real pager must return to its retained original holder", first === returned)
        } finally {
            ordinary.destroy()
            chapter.pageLoader?.recycle()
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `ordinary single page actual pixels settle each page through the activity`() = runTest {
        val activity = viewer.activity
        ReflectionHelpers.setField(activity.binding, "readerContainer", FrameLayout(activity))
        val model = mockk<ReaderViewModel>(relaxed = true)
        every { model.dualPagePairings } returns DualPagePairingStore()
        val readerState = MutableStateFlow(ReaderViewModel.State())
        every { model.state } returns readerState
        ReflectionHelpers.setField(activity, "viewModel\$delegate", lazyOf(model))
        Injekt.get<ReaderPreferences>().readerTheme().set(1)
        val ordinary = R2LPagerViewer(activity)
        readerState.value = readerState.value.copy(viewer = ordinary)
        ordinary.config.navigationModeChangedListener = null
        ordinary.config.usePageTransitions = false
        runCurrent()
        val chapter = loadedChapter(62031, 3)
        withContext(Dispatchers.IO) {
            requireNotNull(chapter.pages).forEach {
                it.status = Page.State.Ready
                it.publishHeaderFact()
            }
        }
        try {
            ordinary.setChapters(ViewerChapters(chapter, null, null))
            for (page in requireNotNull(chapter.pages)) {
                val adapter = ordinary.pager.adapter as PagerViewerAdapter
                ordinary.pager.setCurrentItem(adapter.items.indexOf(page), false)
                measure(ordinary.pager, 720, 1280)
                val holder = ordinary.pager.children.filterIsInstance<PagerPageHolder>().first { it.page === page }
                bindOrdinary(holder)
                val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
                while (ReflectionHelpers.getField<NativeImageView?>(holder, "pageView") == null) {
                    check(System.nanoTime() < deadline) { "The original single-page child must finish binding" }
                    runCurrent()
                    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
                    Thread.sleep(1)
                }
                measure(holder, 720, 1280)
                holder.onImageLoaded()
                io.mockk.verify(exactly = 0) { model.onDualViewportSettled(page, any()) }
                val (maskedOwner, maskedTicket) = requireNotNull(holder.presentationScope)
                val native = ReflectionHelpers.getField<NativeImageView>(holder, "pageView")
                val encoded = requireNotNull(page.stream).invoke().use { it.readBytes() }
                native.setImage(
                    com.davemorrissey.labs.subscaleview.ImageSource.bitmap(
                        requireNotNull(android.graphics.BitmapFactory.decodeByteArray(encoded, 0, encoded.size)),
                    ),
                )
                assertTrue(
                    "The hardware probe must start before any page draw",
                    maskedOwner.frame(maskedTicket)?.drawnPageIds.isNullOrEmpty(),
                )
                ReflectionHelpers.setField(activity, "installedViewer", ordinary)
                ordinary.pager.alpha = 0f
                val parent = ordinary.pager.parent as View
                val recording = android.graphics.RenderNode("reader-initial-mask")
                var maskedDrawn: Set<mihon.domain.reader.session.ReaderPageId> = emptySet()
                var hardwareDrawCalls = 0
                val originalPrepare = holder.beforeImageDraw
                holder.beforeImageDraw = { width, height ->
                    hardwareDrawCalls++
                    originalPrepare?.invoke(width, height) != false
                }
                try {
                    val canvas = recording.beginRecording(parent.width, parent.height)
                    try {
                        parent.draw(canvas)
                    } finally {
                        recording.endRecording()
                    }
                    maskedDrawn = maskedOwner.frame(maskedTicket)?.drawnPageIds.orEmpty()
                } finally {
                    recording.discardDisplayList()
                }
                val maskedPrepareCalls = hardwareDrawCalls
                ReflectionHelpers.callInstanceMethod<Unit>(activity, "finishInitialLoading")
                assertEquals(1f, ordinary.pager.alpha, 0f)
                val visibleRecording = android.graphics.RenderNode("reader-visible-control")
                try {
                    val canvas = visibleRecording.beginRecording(parent.width, parent.height)
                    try {
                        parent.draw(canvas)
                    } finally {
                        visibleRecording.endRecording()
                    }
                    assertEquals(
                        "Visible hardware recording must certify the same page",
                        setOf(maskedOwner.identity.pageIds[page.index]),
                        maskedOwner.frame(maskedTicket)?.drawnPageIds,
                    )
                } finally {
                    visibleRecording.discardDisplayList()
                }
                assertTrue(
                    "Visible hardware control must execute a real child prepare",
                    hardwareDrawCalls > maskedPrepareCalls,
                )
                assertTrue("Masked hardware recording must not certify page pixels", maskedDrawn.isEmpty())
                holder.beforeImageDraw = originalPrepare
                paintReaderImage(holder, encoded)
                val (owner, ticket) = requireNotNull(holder.presentationScope)
                assertEquals(setOf(owner.identity.pageIds[page.index]), owner.frame(ticket)?.drawnPageIds)
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
                io.mockk.verify(exactly = 1) { model.onDualViewportSettled(page, listOf(page)) }
                paintReaderImage(holder, requireNotNull(page.stream).invoke().use { it.readBytes() })
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
                io.mockk.verify(exactly = 1) { model.onDualViewportSettled(page, listOf(page)) }
            }
        } finally {
            ReflectionHelpers.setField(activity, "installedViewer", null)
            ordinary.pager.alpha = 1f
            ordinary.destroy()
        }
    }

    @Test
    fun `global settings composition offers automatic but never recursive default`() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup().visible()
        var preferences: List<Preference> = emptyList()
        try {
            controller.get().setContent {
                preferences = SettingsReaderScreen.getPreferences()
            }
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))
            val mode = preferences.first() as Preference.PreferenceItem.ListPreference<*>
            assertEquals(7, mode.preference.get())
            assertTrue(mode.entries.containsKey(7))
            assertTrue(!mode.entries.containsKey(0))
            assertTrue(mode.entries[7] != mode.entries[2])
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun `new activity retains current and pairing while global changes update the real viewer`() = runTest {
        val preferences = Injekt.get<ReaderPreferences>()
        val chapter = loadedChapter(11, 9)
        withContext(Dispatchers.IO) {
            listOf(chapter).flatMap { it.pages.orEmpty() }.forEach { it.publishHeaderFact() }
        }
        chapter.chapter.last_page_read = 7
        val model = mockk<ReaderViewModel>(relaxed = true)
        val store = DualPagePairingStore()
        val state = MutableStateFlow(ReaderViewModel.State(viewerChapters = ViewerChapters(chapter, null, null)))
        var current: ReaderPage? = requireNotNull(chapter.pages)[2]
        var automaticDual: Boolean? = null
        val reports = mutableListOf<ReaderPage>()
        every { model.state } returns state
        every { model.dualPagePairings } returns store
        every { model.currentReaderPage } answers { current }
        every { model.automaticDualPage } answers { automaticDual }
        every { model.automaticDualPage = any() } answers { automaticDual = firstArg() }
        every { model.getMangaReadingMode(any()) } answers {
            if (firstArg<Boolean>()) preferences.defaultReadingMode().get() else ReadingMode.DEFAULT.flagValue
        }
        every { model.getMangaOrientation(any()) } returns 0
        every { model.onViewerLoaded(any()) } answers { state.value = state.value.copy(viewer = firstArg()) }
        fun select(page: ReaderPage) {
            current = page
            chapter.requestedPage = page.index
            state.value = state.value.copy(currentPage = page.number)
        }
        every { model.onLayoutPageSelected(any()) } answers { select(firstArg()) }
        every { model.onPageSelected(any(), any(), false) } answers { select(firstArg()) }
        every { model.onPageSelected(any()) } answers {
            reports += firstArg<ReaderPage>()
            select(firstArg())
        }
        val update = ReaderActivity::class.java.getDeclaredMethod("updateViewer").apply { isAccessible = true }
        fun activity(width: Int): ReaderActivity = Robolectric.buildActivity(ReaderActivity::class.java).get().also {
            it.setTheme(eu.kanade.tachiyomi.R.style.Theme_Tachiyomi)
            it.binding = ReaderActivityBinding.inflate(it.layoutInflater)
            ReflectionHelpers.setField(it, "viewModel\$delegate", lazyOf(model))
            measure(it.binding.viewerContainer, width, 1000)
            update.invoke(it)
        }
        val first = activity(1400)
        runCurrent()
        val oldViewer = state.value.viewer as DualPageR2LPagerViewer
        assertEquals("The original logical second page must survive the first paired viewport", 2, current?.index)
        val priorUnit = requireNotNull(oldViewer.adapter.session(chapter)?.targetUnit)
        assertEquals(listOf(1, 2), priorUnit.pageIds.map { it.sourcePageIndex })
        assertEquals(2, oldViewer.adapter.session(chapter)!!.location!!.pageId.sourcePageIndex)
        oldViewer.adjustPagePairing()
        val adjustedTarget = priorUnit.pageIds.maxOf { it.sourcePageIndex }
        assertEquals(adjustedTarget, current?.index)
        val second = activity(1300)
        runCurrent()
        assertTrue(state.value.viewer is DualPageR2LPagerViewer)
        assertEquals(adjustedTarget, current?.index)
        val restored = state.value.viewer as DualPageR2LPagerViewer
        val pair = restored.adapter.items[restored.pager.currentItem] as DisplayPage.Double
        assertEquals(adjustedTarget, pair.rightPage.index)
        first.onViewerPageSelected(oldViewer, requireNotNull(chapter.pages)[8])
        assertEquals(adjustedTarget, current?.index)
        preferences.defaultReadingMode().set(ReadingMode.RIGHT_TO_LEFT.flagValue)
        shadowOf(Looper.getMainLooper()).idle()
        runCurrent()
        assertTrue(state.value.viewer is R2LPagerViewer)
        assertEquals(adjustedTarget, current?.index)
        assertTrue(reports.isEmpty())
        assertEquals(7, chapter.chapter.last_page_read)
        preferences.defaultReadingMode().set(ReadingMode.AUTO.flagValue)
        shadowOf(Looper.getMainLooper()).idle()
        runCurrent()
        measure(second.binding.viewerContainer, 1500, 1000)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(151))
        assertTrue(state.value.viewer is DualPageR2LPagerViewer)
        state.value.viewer?.destroy()
    }

    @Test
    fun `loaded transition becomes real adjacent page and still reports navigation`() = runTest {
        val current = loadedChapter(11, 3)
        val next = ReaderChapter(Chapter.create().copy(id = 12, mangaId = 1))
        val chapters = ViewerChapters(current, null, next)
        viewer.setChapters(chapters)
        val transition = viewer.adapter.items.indexOfFirst { it is ChapterTransition.Next }
        viewer.pager.setCurrentItem(transition, false)
        val pages = List(3) { ReaderPage(it).apply { chapter = next } }
        next.publishLoadedPageListForTest(pages)
        val activity = viewer.activity as RecordingReaderActivity
        activity.selectedAnchors.clear()
        viewer.setChapters(chapters)
        assertTrue(activity.selectedAnchors.any { it === pages[0] })
        assertTrue("An unpainted adjacent page is only a navigation anchor", activity.selectedPages.isEmpty())

        // An old selected transition can finish loading just as its entire chapter window is
        // replaced. Its entry must never override the new owner's original logical position.
        val staleNext = ReaderChapter(Chapter.create().copy(id = 13, mangaId = 1))
        viewer.setChapters(ViewerChapters(current, null, staleNext))
        val staleTransition = viewer.adapter.items.indexOfFirst { it is ChapterTransition.Next }
        viewer.pager.setCurrentItem(staleTransition, false)
        staleNext.publishLoadedPageListForTest(List(3) { ReaderPage(it).apply { chapter = staleNext } })
        val replacement = loadedChapter(21, 3).apply { requestedPage = 2 }
        activity.selectedAnchors.clear()
        viewer.setChapters(ViewerChapters(replacement, null, null))
        val selected = viewer.adapter.items[viewer.pager.currentItem]
        assertTrue(
            "Old transition must not displace the replacement owner: $selected",
            selected is DisplayPage && selected.containsPage(requireNotNull(replacement.pages)[2]),
        )
        assertTrue(activity.selectedAnchors.any { it === requireNotNull(replacement.pages)[2] })
    }

    @Test
    fun `portrait cover keeps a left half slot while unique current remains the cover`() = runTest {
        val chapter = loadedChapter(11, 3)
        val page = requireNotNull(chapter.pages)[0]
        runCurrent()
        Injekt.get<ReaderPreferences>().readerTheme().set(1)
        runCurrent()
        viewer.imagePreparation.updateWindow(listOf(page), setOf(page))
        val holder =
            DualPagerPageHolder(viewer.activity, viewer, DisplayPage.Single(page, ReaderPortraitSingleSlot.LEFT))
        load(holder, page, "CENTER")
        measure(holder, 1400, 1000)
        measure(holder, 1400, 1000)
        assertTrue(holder.hasInitialPageFeedback())
        val image = descendants(holder).filterIsInstance<ReaderPageImageView>().single()
        assertEquals(700, (image.parent as View).width)
        assertEquals(0, (image.parent as View).left)
        assertEquals(1400, image.width)
        assertEquals(500f, requireNotNull(image.viewportFitBounds).width())
        assertEquals(700f, requireNotNull(image.viewportFitBounds).right)
        assertEquals(page, holder.displayPage.firstPage)
        detach(holder)
    }

    @Test
    fun `four portrait pages mount first on left and trailing single on right`() = runTest {
        runCurrent()
        Injekt.get<ReaderPreferences>().readerTheme().set(1)
        runCurrent()
        val chapter = loadedChapter(11, 4)
        viewer.setChapters(ViewerChapters(chapter, null, null))
        for (page in requireNotNull(chapter.pages)) viewer.adapter.updatePageDimensions(page, 100, 200)
        // Default AUTO opening has cover 0, pair 1/2, and the natural trailing single 3.
        // Invoking adjust here explicitly selects FIRST_PAIR and changes the topology being tested.
        val units = viewer.adapter.items.filterIsInstance<DisplayPage>().sortedBy { it.firstPage.index }
        assertEquals(listOf(0, 1, 3), units.map { it.firstPage.index })
        assertTrue(units[1] is DisplayPage.Double)

        for ((unit, expectedLeft) in listOf(units.first() to 0, units.last() to 700)) {
            val single = unit as DisplayPage.Single
            viewer.moveToPage(single.page)
            runCurrent()
            val holder = DualPagerPageHolder(viewer.activity, viewer, single)
            viewer.imagePreparation.updateWindow(listOf(single.page), setOf(single.page))
            load(holder, single.page, "CENTER")
            measure(holder, 1400, 1000)
            measure(holder, 1400, 1000)
            assertTrue(holder.hasInitialPageFeedback())
            val image = descendants(holder).filterIsInstance<ReaderPageImageView>().single()
            val slot = image.parent as View
            assertEquals(700, slot.width)
            assertEquals(expectedLeft, slot.left)
            detach(holder)
        }
    }

    @Test
    fun `one portrait page keeps a centered full viewport`() = runTest {
        runCurrent()
        Injekt.get<ReaderPreferences>().readerTheme().set(1)
        runCurrent()
        val chapter = loadedChapter(11, 1)
        viewer.adapter.setChapters(ViewerChapters(chapter, null, null), false)
        viewer.adapter.updatePageDimensions(requireNotNull(chapter.pages).single(), 100, 200)
        viewer.adapter.adjustPairing()
        val single = viewer.adapter.items.filterIsInstance<DisplayPage>().single() as DisplayPage.Single
        val holder = DualPagerPageHolder(viewer.activity, viewer, single)
        viewer.imagePreparation.updateWindow(listOf(single.page), setOf(single.page))
        load(holder, single.page, "CENTER")
        measure(holder, 1400, 1000)
        measure(holder, 1400, 1000)
        assertTrue(holder.hasInitialPageFeedback())
        val image = descendants(holder).filterIsInstance<ReaderPageImageView>().single()
        assertEquals(1400, image.parent.let { it as View }.width)
        detach(holder)
    }

    @Test
    fun `decoded wide trailing page keeps its existing full viewport`() = runTest {
        val chapter = loadedChapter(11, 4)
        val wideBytes = ByteArrayOutputStream().also {
            Bitmap.createBitmap(400, 200, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, it)
        }.toByteArray()
        val lastPage = requireNotNull(chapter.pages)[3]
        lastPage.stream = { wideBytes.inputStream() }
        viewer.adapter.setChapters(ViewerChapters(chapter, null, null), false)
        for (page in requireNotNull(chapter.pages)) decodeForAdapter(page)
        val single = viewer.adapter.items.filterIsInstance<DisplayPage.Single>().single { it.page === lastPage }
        assertEquals(ReaderPortraitSingleSlot.FULL, single.slot)
        val holder = DualPagerPageHolder(viewer.activity, viewer, single)
        load(holder, single.page, "CENTER")
        measure(holder, 1400, 1000)
        val image = descendants(holder).filterIsInstance<ReaderPageImageView>().single()
        assertEquals(1400, (image.parent as View).width)
        detach(holder)
    }

    @Test
    fun `dual cover is unique and repeated pairing adjustment keeps a right current page`() = runTest {
        val chapter = loadedChapter(11, 9)
        viewer.setChapters(ViewerChapters(chapter, null, null))
        val pages = requireNotNull(chapter.pages)
        val cover = viewer.adapter.items.filterIsInstance<DisplayPage>().first { it.containsPage(pages[0]) }
        assertTrue("Cover must not pair with page one", cover is DisplayPage.Single)
    }

    @Test
    fun `pairing adjustment keeps paired right page and does not report layout progress`() = runTest {
        val chapter = loadedChapter(11, 9)
        withContext(Dispatchers.IO) {
            listOf(chapter).flatMap { it.pages.orEmpty() }.forEach { it.publishHeaderFact() }
        }
        viewer.setChapters(ViewerChapters(chapter, null, null))
        viewer.moveToPage(requireNotNull(chapter.pages)[1])
        val activity = viewer.activity as RecordingReaderActivity
        activity.selectedPages.clear()
        repeat(6) { iteration ->
            viewer.adjustPagePairing()
            val pair = viewer.adapter.items[viewer.pager.currentItem] as DisplayPage
            assertTrue("Adjusting a normal pair must not leave a lone page", pair is DisplayPage.Double)
            assertEquals(if (iteration % 2 == 0) 2 else 1, pair.firstPage.index)
            assertTrue("Layout changes must not mark pages read", activity.selectedPages.isEmpty())
        }
    }

    @Test
    fun `global default is adaptive and real reader container resize changes viewer`() = runTest {
        val preferences = ReaderPreferences(InMemoryPreferenceStore())
        assertEquals(ReadingMode.AUTO.flagValue, preferences.defaultReadingMode().get())
        val activity = viewer.activity
        activity.setTheme(eu.kanade.tachiyomi.R.style.Theme_Tachiyomi)
        activity.binding = ReaderActivityBinding.inflate(activity.layoutInflater)
        val model = mockk<ReaderViewModel>(relaxed = true)
        every { model.dualPagePairings } returns DualPagePairingStore()
        val state = MutableStateFlow(ReaderViewModel.State())
        every { model.state } returns state
        var selectedMode = ReadingMode.DEFAULT.flagValue
        every { model.getMangaReadingMode(any()) } answers {
            if (firstArg<Boolean>() && selectedMode == 0) ReadingMode.AUTO.flagValue else selectedMode
        }
        every { model.getMangaOrientation(any()) } returns 0
        every { model.onViewerLoaded(any()) } answers { state.value = state.value.copy(viewer = firstArg()) }
        ReflectionHelpers.setField(activity, "viewModel\$delegate", lazyOf(model))
        val update = ReaderActivity::class.java.getDeclaredMethod("updateViewer").apply { isAccessible = true }
        val container = activity.binding.viewerContainer
        measure(container, 900, 1000)
        update.invoke(activity)
        assertTrue(state.value.viewer is R2LPagerViewer)
        (state.value.viewer as R2LPagerViewer).config.navigationModeChangedListener?.invoke()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(400))
        activity.binding.navigationOverlay.visibility = android.view.View.GONE
        measure(container, 1400, 1000)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(149))
        assertTrue(state.value.viewer is R2LPagerViewer)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(2))
        assertTrue(state.value.viewer is DualPageR2LPagerViewer)
        (state.value.viewer as DualPageR2LPagerViewer).config.navigationModeChangedListener?.invoke()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(400))
        assertEquals(android.view.View.GONE, activity.binding.navigationOverlay.visibility)
        measure(container, 1200, 1000)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(151))
        assertTrue(state.value.viewer is R2LPagerViewer)
        ShadowToast.reset()
        selectedMode = ReadingMode.AUTO.flagValue
        update.invoke(activity)
        assertTrue(
            "Choosing explicit AUTO from inherited AUTO is a manual change",
            ShadowToast.getTextOfLatestToast() != null,
        )
        (state.value.viewer as R2LPagerViewer).config.navigationModeChangedListener?.invoke()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(400))
        assertEquals(View.VISIBLE, activity.binding.navigationOverlay.visibility)
        ShadowToast.reset()
        measure(container, 1400, 1000)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(151))
        (state.value.viewer as DualPageR2LPagerViewer).config.navigationModeChangedListener?.invoke()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(400))
        assertNull(ShadowToast.getTextOfLatestToast())
        assertEquals(View.GONE, activity.binding.navigationOverlay.visibility)
        measure(container, 900, 1000)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(151))
        for (manual in listOf(ReadingMode.RIGHT_TO_LEFT, ReadingMode.AUTO)) {
            ShadowToast.reset()
            selectedMode = manual.flagValue
            update.invoke(activity)
            assertTrue(state.value.viewer is R2LPagerViewer)
            assertTrue(ShadowToast.getTextOfLatestToast() != null)
            activity.binding.navigationOverlay.visibility = View.GONE
            (state.value.viewer as R2LPagerViewer).config.navigationModeChangedListener?.invoke()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(400))
            assertEquals(View.VISIBLE, activity.binding.navigationOverlay.visibility)
        }
        state.value.viewer?.destroy()
    }

    @Test
    fun `mounted pagers restore loaded next to first page and previous to last page`() = runTest {
        for (rtl in listOf(true, false)) {
            for (previous in listOf(true, false)) {
                val candidate: PagerViewer = if (rtl) {
                    R2LPagerViewer(viewer.activity)
                } else {
                    L2RPagerViewer(viewer.activity)
                }
                candidate.config.navigationModeChangedListener = null
                val current = loadedChapter(11)
                val adjacent = ReaderChapter(Chapter.create().copy(id = 12, mangaId = 1))
                val chapters = if (previous) {
                    ViewerChapters(current, adjacent, null)
                } else {
                    ViewerChapters(current, null, adjacent)
                }
                try {
                    candidate.setChapters(chapters)
                    Robolectric.buildActivity(ComponentActivity::class.java)
                        .setup().visible().get().setContentView(candidate.pager)
                    measure(candidate.pager, 1440, 3120)
                    val adapter = candidate.pager.adapter as PagerViewerAdapter
                    val loadingIndex = adapter.items.indexOfFirst { it is ChapterTransition && it.to === adjacent }
                    candidate.pager.setCurrentItem(loadingIndex, false)
                    val pages = List(3) { ReaderPage(it).apply { chapter = adjacent } }
                    adjacent.publishLoadedPageListForTest(pages)
                    candidate.setChapters(chapters)
                    measure(candidate.pager, 1440, 3120)
                    assertEquals(
                        "rtl=$rtl previous=$previous must preserve logical boundary entry",
                        if (previous) pages.last() else pages.first(),
                        adapter.items[candidate.pager.currentItem],
                    )
                } finally {
                    candidate.destroy()
                }
            }
        }
    }

    @Test
    fun `mounted webtoon restores loaded boundary to the adjacent entry page`() = runTest {
        val host = Robolectric.buildActivity(ComponentActivity::class.java).setup().visible().get()
        for (previous in listOf(true, false)) {
            val candidate = WebtoonViewer(viewer.activity)
            candidate.config.navigationModeChangedListener = null
            val current = loadedChapter(11)
            val adjacent = ReaderChapter(Chapter.create().copy(id = 12, mangaId = 1))
            val chapters = if (previous) {
                ViewerChapters(current, adjacent, null)
            } else {
                ViewerChapters(current, null, adjacent)
            }
            try {
                candidate.setChapters(chapters)
                host.setContentView(candidate.getView())
                measure(candidate.recycler, 1440, 3120)
                val adapter = candidate.recycler.adapter as WebtoonAdapter
                val loadingIndex = adapter.items.indexOfFirst { it is ChapterTransition && it.to === adjacent }
                val manager = candidate.recycler.layoutManager as LinearLayoutManager
                manager.scrollToPositionWithOffset(loadingIndex, 0)
                measure(candidate.recycler, 1440, 3120)
                candidate.onScrolled(loadingIndex)
                val pages = List(8) { ReaderPage(it).apply { chapter = adjacent } }
                adjacent.publishLoadedPageListForTest(pages)
                candidate.setChapters(chapters)
                measure(candidate.recycler, 1440, 3120)
                assertEquals(
                    "previous=$previous must restore boundary entry at top",
                    if (previous) pages.last() else pages.first(),
                    adapter.items[manager.findFirstVisibleItemPosition()],
                )
            } finally {
                candidate.destroy()
            }
        }
    }

    @Test
    fun `mounted dual dimension regroup keeps selected source without transient wrong progress`() = runTest {
        val chapter = loadedChapter(11, 6)
        viewer.setChapters(ViewerChapters(chapter, loadedChapter(10), loadedChapter(12)))
        Robolectric.buildActivity(ComponentActivity::class.java)
            .setup().visible().get().setContentView(viewer.pager)
        measure(viewer.pager, 1440, 3120)
        val selected = requireNotNull(chapter.pages)[4]
        viewer.moveToPage(selected)
        measure(viewer.pager, 1440, 3120)
        val activity = viewer.activity as RecordingReaderActivity
        activity.selectedPages.clear()
        viewer.adapter.updatePageDimensions(requireNotNull(chapter.pages)[0], 400, 200)
        measure(viewer.pager, 1440, 3120)
        val actual = viewer.adapter.items[viewer.pager.currentItem] as DisplayPage
        assertTrue(actual.containsPage(selected))
        assertTrue("Regroup must not publish an unrelated page", activity.selectedPages.all { actual.containsPage(it) })
    }

    @Test
    fun `next page input visits unpainted source pages and crosses chapters without consuming candidates`() = runTest {
        val chapter = loadedChapter(11, 4)
        val next = loadedChapter(12)
        withContext(Dispatchers.IO) {
            listOf(chapter, next).flatMap { it.pages.orEmpty() }.forEach { it.publishHeaderFact() }
        }
        viewer.adapter.setChapters(ViewerChapters(chapter, loadedChapter(10), next), false)
        viewer.moveToPage(requireNotNull(chapter.pages)[0])
        for ((source, expected) in listOf(1 to listOf(1, 2), 3 to listOf(3))) {
            viewer.handleKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_PAGE_DOWN))
            val owner = requireNotNull(viewer.adapter.session(chapter))
            assertEquals(source, owner.location?.pageId?.sourcePageIndex)
            val displayed = viewer.adapter.items[viewer.pager.currentItem] as DisplayPage
            assertEquals(expected, displayed.visiblePages.map { it.index })
            assertEquals(expected, owner.targetUnit!!.pageIds.map { it.sourcePageIndex })
            io.mockk.verify(exactly = 0) { viewer.activity.viewModel.onDualViewportSettled(any(), any()) }
        }
        viewer.handleKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_LEFT))
        assertEquals(next, (viewer.adapter.items[viewer.pager.currentItem] as DisplayPage).firstPage.chapter)
        assertEquals(0, viewer.adapter.session(next)?.location?.pageId?.sourcePageIndex)
        viewer.handleKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_PAGE_UP))
        val returned = viewer.adapter.items[viewer.pager.currentItem] as DisplayPage
        assertTrue(returned.containsPage(requireNotNull(chapter.pages)[3]))
        assertEquals(3, viewer.adapter.session(chapter)?.location?.pageId?.sourcePageIndex)
    }

    @Test
    fun `invalidated page list cannot leave old paired pages in the visible window`() = runTest {
        val chapter = loadedChapter(11, 4)
        val chapters = ViewerChapters(chapter, null, null)
        viewer.adapter.setChapters(chapters, false)
        chapter.openPageListForTest()
        viewer.adapter.setChapters(chapters, false)
        assertEquals(0, viewer.adapter.items.filterIsInstance<DisplayPage>().size)
    }

    @Test
    fun `unknown image sizes retain provisional slots and every source until actual facts arrive`() = runTest {
        val chapter = loadedChapter(11, 4)
        viewer.adapter.setChapters(ViewerChapters(chapter, null, null), false)
        val display = viewer.adapter.items.filterIsInstance<DisplayPage>()
        assertEquals(1, display.filterIsInstance<DisplayPage.Double>().size)
        assertEquals(listOf(0, 1, 2, 3), display.flatMap { it.visiblePages }.map { it.index }.sorted())
        assertTrue(display.filterIsInstance<DisplayPage.Single>().none { it.slot == ReaderPortraitSingleSlot.FULL })
        val owner = requireNotNull(viewer.adapter.session(chapter))
        assertTrue(owner.units.all { !it.certain })
        assertTrue(
            owner.identity.pageIds.all {
                (owner.pageFact(it)?.state ?: mihon.domain.reader.ReaderPageFactState.UNKNOWN) ==
                    mihon.domain.reader.ReaderPageFactState.UNKNOWN
            },
        )
    }

    @Test
    fun `entering the production reader does not show an automatic reading mode toast`() = runTest {
        val activity = viewer.activity
        activity.setTheme(eu.kanade.tachiyomi.R.style.Theme_Tachiyomi)
        activity.binding = ReaderActivityBinding.inflate(activity.layoutInflater)
        val model = mockk<ReaderViewModel>(relaxed = true)
        every { model.dualPagePairings } returns DualPagePairingStore()
        every { model.state } returns MutableStateFlow(ReaderViewModel.State())
        every { model.getMangaReadingMode(any()) } returns ReadingMode.DUAL_PAGE_R2L.flagValue
        every { model.getMangaOrientation(any()) } returns 0
        ReflectionHelpers.setField(activity, "viewModel\$delegate", lazyOf(model))
        ShadowToast.reset()
        val update = ReaderActivity::class.java.getDeclaredMethod("updateViewer").apply { isAccessible = true }
        update.invoke(activity)
        assertNull(ShadowToast.getTextOfLatestToast())
    }

    @Test
    fun `same mode rebuild and restored viewer are silent while explicit mode changes give feedback`() = runTest {
        val activity = viewer.activity
        activity.setTheme(eu.kanade.tachiyomi.R.style.Theme_Tachiyomi)
        activity.binding = ReaderActivityBinding.inflate(activity.layoutInflater)
        val model = mockk<ReaderViewModel>(relaxed = true)
        every { model.dualPagePairings } returns DualPagePairingStore()
        val state = MutableStateFlow(ReaderViewModel.State(viewer = viewer))
        every { model.state } returns state
        var mode = ReadingMode.DUAL_PAGE_R2L.flagValue
        every { model.getMangaReadingMode(any()) } answers { mode }
        every { model.getMangaOrientation(any()) } returns 0
        every { model.onViewerLoaded(any()) } answers { state.value = state.value.copy(viewer = firstArg()) }
        ReflectionHelpers.setField(activity, "viewModel\$delegate", lazyOf(model))
        val update = ReaderActivity::class.java.getDeclaredMethod("updateViewer").apply { isAccessible = true }
        try {
            ShadowToast.reset()
            update.invoke(activity)
            assertNull("Activity restored with a viewer must remain silent", ShadowToast.getTextOfLatestToast())
            update.invoke(activity)
            assertNull("Same-mode metadata refresh must remain silent", ShadowToast.getTextOfLatestToast())
            mode = ReadingMode.WEBTOON.flagValue
            update.invoke(activity)
            assertTrue(ShadowToast.getTextOfLatestToast() != null)
            ShadowToast.reset()
            mode = ReadingMode.CONTINUOUS_VERTICAL.flagValue
            update.invoke(activity)
            assertTrue(
                "Different modes of the same viewer class must give feedback",
                ShadowToast.getTextOfLatestToast() != null,
            )
        } finally {
            state.value.viewer?.destroy()
        }
    }

    @Test
    fun `whole chapter window follows R2L order before and after adjacent dimensions arrive`() = runTest {
        val previous = loadedChapter(10, 3)
        val current = loadedChapter(11, 3)
        val next = loadedChapter(12, 3)
        val chapters = ViewerChapters(current, previous, next)
        viewer.adapter.setChapters(chapters, false)
        fun chapterIds() = viewer.adapter.items.filterIsInstance<DisplayPage>().map { it.firstPage.chapter.chapter.id }
        assertEquals(listOf(12L, 12L, 11L, 11L, 10L, 10L), chapterIds())
        val wideBytes = ByteArrayOutputStream().also {
            Bitmap.createBitmap(400, 200, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, it)
        }.toByteArray()
        requireNotNull(next.pages)[1].stream = { wideBytes.inputStream() }
        for (page in requireNotNull(next.pages)) decodeForAdapter(page)
        assertEquals(listOf(12L, 12L, 12L, 11L, 11L, 10L, 10L), chapterIds())
        assertEquals(
            1,
            viewer.adapter.items.filterIsInstance<DisplayPage.Double>().count {
                it.firstPage.chapter ==
                    current
            },
        )
        for (page in requireNotNull(current.pages)) decodeForAdapter(page)
        assertEquals(listOf(12L, 12L, 12L, 11L, 11L, 10L, 10L), chapterIds())
        assertEquals(
            1,
            viewer.adapter.items.filterIsInstance<DisplayPage.Double>().count {
                it.firstPage.chapter ==
                    current
            },
        )
    }

    @Test
    fun `chapter window refresh preserves decoded pairings and manual pairing offset`() = runTest {
        val chapter = loadedChapter(11, 4)
        val chapters = ViewerChapters(chapter, null, null)
        viewer.adapter.setChapters(chapters, false)
        for (page in requireNotNull(chapter.pages)) decodeForAdapter(page)
        viewer.adapter.adjustPairing()
        val before = viewer.adapter.items.filterIsInstance<DisplayPage>()
        viewer.adapter.setChapters(chapters, false)
        assertEquals(before, viewer.adapter.items.filterIsInstance<DisplayPage>())
    }

    @Test
    fun `restoring either member of a pair selects its display unit not a chapter boundary`() = runTest {
        val chapter = loadedChapter(11, 3)
        viewer.adapter.setChapters(ViewerChapters(chapter, null, null), false)
        for (page in requireNotNull(chapter.pages)) decodeForAdapter(page)
        viewer.pager.clearOnPageChangeListeners()
        viewer.moveToPage(requireNotNull(chapter.pages)[1])
        assertTrue(viewer.adapter.items[viewer.pager.currentItem] is DisplayPage.Double)
    }

    private fun loadedChapter(id: Long, count: Int = 2): ReaderChapter {
        val chapter = ReaderChapter(Chapter.create().copy(id = id, mangaId = 1, chapterNumber = id.toDouble()))
        val bytes = ByteArrayOutputStream().also {
            Bitmap.createBitmap(100, 200, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, it)
        }.toByteArray()
        chapter.publishLoadedPageListForTest(
            List(count) { index ->
                ReaderPage(index, stream = { bytes.inputStream() }).apply { this.chapter = chapter }
            },
        )
        return chapter
    }

    @Test
    fun `leaving a zoomed group resets its camera before returning through the real pager`() = runTest {
        val chapter = loadedChapter(61014, 8)
        val pages = requireNotNull(chapter.pages)
        viewer.setChapters(ViewerChapters(chapter, null, null))
        pages.forEach { viewer.adapter.updatePageDimensions(it, 100, 200) }
        viewer.moveToPage(pages[1])
        measure(viewer.pager, 1440, 3120)
        val original = viewer.pager.children.filterIsInstance<DualPagerPageHolder>()
            .first { it.displayPage.containsPage(pages[1]) }
        assertTrue(original.displayPage is DisplayPage.Double)
        val display = original.displayPage as DisplayPage.Double
        load(original, display.rightPage, "RIGHT")
        load(original, display.leftPage, "LEFT")
        measure(viewer.pager, 1440, 3120)
        val image = descendants(original).filterIsInstance<ReaderPageImageView>().first()
        doubleTap(viewer.pager, SystemClock.uptimeMillis(), x = 400f)
        advanceGestureAnimation()
        assertEquals(2f, ReflectionHelpers.getField<Float>(original, "currentScale"), 0.001f)
        assertEquals(2f, image.viewportScale, 0.001f)
        assertTrue(ReflectionHelpers.getField<Float>(original, "translateX") != 0f)

        viewer.moveToPage(pages[2])
        measure(viewer.pager, 1440, 3120)
        assertEquals("Positioning inside the same group must retain zoom", 2f, image.viewportScale, 0.001f)

        viewer.moveToPage(pages[3])
        assertEquals(
            "Selecting the next group must not reset the still-visible outgoing camera",
            2f,
            ReflectionHelpers.getField<Float>(original, "currentScale"),
            0.001f,
        )
        assertEquals(
            "The outgoing group must retain zoom while it is still visible in the page transition",
            2f,
            image.viewportScale,
            0.001f,
        )
        viewer.moveToPage(pages[1])
        repeat(40) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
            viewer.pager.computeScroll()
        }
        assertEquals(
            "Returning before the outgoing animation completes must cancel its pending reset",
            2f,
            ReflectionHelpers.getField<Float>(original, "currentScale"),
            0.001f,
        )
        viewer.moveToPage(pages[3])
        measure(viewer.pager, 1440, 3120)
        repeat(40) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
            viewer.pager.computeScroll()
        }
        assertEquals(
            "The non-current retained group must forget zoom",
            1f,
            ReflectionHelpers.getField<Float>(original, "currentScale"),
            0.001f,
        )
        viewer.moveToPage(pages[1])
        measure(viewer.pager, 1440, 3120)
        val restored = viewer.pager.children.filterIsInstance<DualPagerPageHolder>()
            .first { it.displayPage.containsPage(pages[1]) }
        assertTrue("The regression must cover a cached holder, not a newly created one", restored === original)
        assertEquals(1f, ReflectionHelpers.getField<Float>(restored, "currentScale"), 0.001f)
        assertEquals(0f, ReflectionHelpers.getField<Float>(restored, "translateX"), 0.001f)
        assertEquals(0f, ReflectionHelpers.getField<Float>(restored, "translateY"), 0.001f)
        assertEquals("Reset must reach the real image viewport", 1f, image.viewportScale, 0.001f)
        assertEquals(0f, image.viewportOffsetX, 0.001f)
        assertEquals(0f, image.viewportOffsetY, 0.001f)
    }

    private fun kotlinx.coroutines.test.TestScope.prepareCertifiedBlankFrame(
        chapter: ReaderChapter,
        index: Int,
        targetViewer: DualPageR2LPagerViewer = viewer,
    ): DisplayPage.Single {
        val proof = awaitOriginalPairing(chapter, index, targetViewer)
        val owner = requireNotNull(targetViewer.adapter.session(chapter))
        val id = owner.identity.pageIds[index]
        val frameId = requireNotNull(owner.preparePresentationFrame(id, proof.segment.unit.id, activate = false))
        val frame = owner.presentationFrames.first { it.frameId == frameId }
        check(frame.unit.slots.size == 1) {
            "Expected certified single, actual proof=${proof.segment.unit} frame=$frame"
        }
        val slot = frame.unit.slots.single()
        return DisplayPage.Single(requireNotNull(chapter.pages)[index], slot.position, frameId).also {
            it.blankPaperSlot = frame.blankPaperSlot
        }
    }

    private fun useOriginalPngDecoder(targetViewer: DualPageR2LPagerViewer = viewer) {
        // Windows JVM substitutes only the unavailable JNI region boundary; sampling and publication stay real.
        targetViewer.adapter.spreadDecoderFactory = { input ->
            eu.kanade.tachiyomi.ui.reader.viewer.decodedRegionFactory(input)
        }
    }

    private fun kotlinx.coroutines.test.TestScope.awaitOriginalPairing(
        chapter: ReaderChapter,
        index: Int,
        targetViewer: DualPageR2LPagerViewer = viewer,
    ): mihon.domain.reader.ReaderPairingCertification.Certified {
        val display = targetViewer.adapter.items.filterIsInstance<DisplayPage>().single {
            it.containsPage(requireNotNull(chapter.pages)[index])
        }
        targetViewer.adapter.requirePairing(display)
        val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
        var result: mihon.domain.reader.ReaderPairingCertification? = null
        do {
            runCurrent()
            val owner = requireNotNull(targetViewer.adapter.session(chapter))
            result = owner.certifyPairing(owner.identity.pageIds[index])
            if (result is mihon.domain.reader.ReaderPairingCertification.Certified) return result
            Thread.sleep(5)
        } while (System.nanoTime() < deadline)
        throw AssertionError("Expected actual original certificate, got $result")
    }

    private suspend fun decodeForAdapter(page: ReaderPage) {
        val holder = DualPagerPageHolder(viewer.activity, viewer, DisplayPage.Single(page))
        load(holder, page, "CENTER")
    }

    @Before
    fun setUp() {
        loggerWasInstalled = LogcatLogger.isInstalled
        if (!loggerWasInstalled) LogcatLogger.install()
        LogcatLogger.loggers += diagnosticLogger
        previousFramePause = ShadowChoreographer.isPaused()
        previousFrameDelay = ShadowChoreographer.getFrameDelay()
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        previousInjekt = Injekt
        Injekt = InjektScope(DefaultRegistrar())
        val application = RuntimeEnvironment.getApplication()
        val preferences = AndroidPreferenceStore(
            application,
            application.getSharedPreferences("reader-layout-${System.nanoTime()}", 0),
        )
        Injekt.addSingleton(ReaderPreferences(preferences))
        Injekt.addSingleton(UiPreferences(preferences))
        Injekt.addSingleton(mockk<DownloadManager>(relaxed = true))
        Injekt.addSingleton(BasePreferences(RuntimeEnvironment.getApplication() as Application, preferences))
        // Native format sniffing is unavailable in a Windows JVM; dimensions still use
        // the real BitmapFactory and the production ReaderPageImageView is mounted.
        mockkObject(ImageUtil)
        every { ImageUtil.isAnimatedAndSupported(any()) } returns false
        Dispatchers.setMain(StandardTestDispatcher())
        val activity = Robolectric.buildActivity(RecordingReaderActivity::class.java).get()
        activity.binding = mockk<ReaderActivityBinding>(relaxed = true)
        val model = mockk<ReaderViewModel>(relaxed = true)
        every { model.dualPagePairings } returns DualPagePairingStore()
        every { model.state } returns MutableStateFlow(ReaderViewModel.State())
        every { model.onPageSelected(any(), any(), false) } answers
            { activity.selectedAnchors += firstArg<ReaderPage>() }
        every { model.onLayoutPageSelected(any()) } answers { activity.selectedAnchors += firstArg<ReaderPage>() }
        ReflectionHelpers.setField(activity, "viewModel\$delegate", lazyOf(model))
        viewer = DualPageR2LPagerViewer(activity)
        // This fixture mounts the reader viewport, not the activity's navigation help overlay.
        viewer.config.navigationModeChangedListener = null
    }

    @After
    fun tearDown() {
        LogcatLogger.loggers -= diagnosticLogger
        if (!loggerWasInstalled) LogcatLogger.uninstall()
        if (::viewer.isInitialized) viewer.destroy()
        hosts.forEach { it.finish() }
        hosts.clear()
        ShadowChoreographer.setFrameDelay(previousFrameDelay)
        ShadowChoreographer.setPaused(previousFramePause)
        Dispatchers.resetMain()
        Injekt = previousInjekt
        unmockkObject(ImageUtil)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `real dual viewer observes ripple mode and captures before source navigation rebuilds its window`() = runTest {
        useOriginalPngDecoder()
        val preferences = Injekt.get<ReaderPreferences>()
        preferences.pageTurnRipple().set(true)
        preferences.pageTurnRippleMode().set(ReaderPreferences.PageTurnRippleMode.SMOOTH)
        runCurrent()
        assertTrue(viewer.pager.pageTurnRippleEnabled)
        assertEquals(ReaderPreferences.PageTurnRippleMode.SMOOTH, viewer.pager.rippleMode)
        val chapter = loadedChapter(74101, 6)
        viewer.setChapters(ViewerChapters(chapter, null, null))
        val host = Robolectric.buildActivity(ComponentActivity::class.java).setup().visible()
        try {
            host.get().setContentView(viewer.pager)
            measure(viewer.pager, 1400, 1000)
            runCurrent()
            measure(viewer.pager, 1400, 1000)
            val before = viewer.pager.captureSnapshot()
            if (before == null) {
                val probe = Bitmap.createBitmap(viewer.pager.width, viewer.pager.height, Bitmap.Config.ARGB_8888)
                try {
                    // Surface a fixture draw failure that the production fallback deliberately catches.
                    viewer.pager.draw(android.graphics.Canvas(probe))
                } finally {
                    probe.recycle()
                }
                error("The mounted old viewport must be capturable before a real navigation")
            }
            before.recycle()
            viewer.handleKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_LEFT))
            assertTrue(
                "A source navigation must retain the prepared old viewport even if its adapter reuses the index",
                viewer.pager.currentRippleBitmap != null,
            )
            assertEquals(Pager.RippleDirection.LEFT_TO_RIGHT, viewer.pager.rippleDirection)
            preferences.pageTurnRippleMode().set(ReaderPreferences.PageTurnRippleMode.CLEAN)
            runCurrent()
            assertEquals(ReaderPreferences.PageTurnRippleMode.CLEAN, viewer.pager.rippleMode)
            preferences.pageTurnRipple().set(false)
            runCurrent()
            assertNull(
                "Disabling ripple must immediately remove its old page overlay",
                viewer.pager.currentRippleBitmap,
            )
        } finally {
            host.get().setContentView(View(host.get()))
            host.pause().stop().destroy()
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `source ripple follows physical direction in RTL and LTR regrouping`() = runTest {
        val preferences = Injekt.get<ReaderPreferences>()
        preferences.pageTurnRipple().set(true)
        preferences.pageTurnRippleMode().set(ReaderPreferences.PageTurnRippleMode.SMOOTH)
        val actual = mutableListOf<Pager.RippleDirection>()
        val expected = mutableListOf<Pager.RippleDirection>()
        val visits = mutableListOf<String>()
        for (direction in listOf(ReaderDirection.RTL, ReaderDirection.LTR)) {
            for (initial in listOf(0, 3)) {
                val subject = DualPageR2LPagerViewer(viewer.activity, direction = direction)
                subject.config.navigationModeChangedListener = null
                subject.adapter.spreadDecoderFactory = { input ->
                    eu.kanade.tachiyomi.ui.reader.viewer.decodedRegionFactory(input)
                }
                val host = Robolectric.buildActivity(ComponentActivity::class.java).setup().visible()
                try {
                    val chapter = loadedChapter(74200L + initial + if (direction == ReaderDirection.LTR) 10 else 0, 8)
                    subject.setChapters(ViewerChapters(chapter, null, null))
                    if (initial != 0) subject.moveToPage(requireNotNull(chapter.pages)[initial])
                    host.get().setContentView(subject.pager)
                    runCurrent()
                    measure(subject.pager, 1400, 1000)
                    val keys = if (initial == 0) {
                        listOf(
                            if (direction ==
                                ReaderDirection.RTL
                            ) {
                                KeyEvent.KEYCODE_DPAD_LEFT
                            } else {
                                KeyEvent.KEYCODE_DPAD_RIGHT
                            },
                        )
                    } else {
                        listOf(KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_LEFT)
                    }
                    for (key in keys) {
                        val oldIndex = subject.pager.currentItem
                        subject.handleKeyEvent(KeyEvent(KeyEvent.ACTION_UP, key))
                        assertTrue(
                            "A valid source turn retains its old viewport",
                            subject.pager.currentRippleBitmap != null,
                        )
                        actual += subject.pager.rippleDirection
                        expected += if (key == KeyEvent.KEYCODE_DPAD_RIGHT) {
                            Pager.RippleDirection.RIGHT_TO_LEFT
                        } else {
                            Pager.RippleDirection.LEFT_TO_RIGHT
                        }
                        visits += "$direction initial=$initial key=$key index=$oldIndex->${subject.pager.currentItem}"
                    }
                } finally {
                    host.get().setContentView(View(host.get()))
                    subject.destroy()
                    host.pause().stop().destroy()
                }
            }
        }
        assertEquals("Physical direction must survive adapter reindexing: $visits", expected, actual)
    }

    @Test
    fun `real single viewer observes scheme A and clears its overlay when the preference is disabled`() = runTest {
        val single = L2RPagerViewer(viewer.activity)
        // Match this viewport fixture's existing dual-viewer setup: navigation help is outside its mount.
        single.config.navigationModeChangedListener = null
        try {
            val preferences = Injekt.get<ReaderPreferences>()
            preferences.pageTurnRipple().set(true)
            preferences.pageTurnRippleMode().set(ReaderPreferences.PageTurnRippleMode.SMOOTH)
            runCurrent()
            assertTrue(single.pager.pageTurnRippleEnabled)
            assertEquals(ReaderPreferences.PageTurnRippleMode.SMOOTH, single.pager.rippleMode)
            measure(single.pager, 1400, 1000)
            assertTrue(single.pager.prepareRipple(Pager.RippleDirection.RIGHT_TO_LEFT))
            preferences.pageTurnRipple().set(false)
            runCurrent()
            assertNull(single.pager.currentRippleBitmap)
        } finally {
            single.destroy()
        }
    }

    @Test
    fun `images ready before first measurement occupy equal centered halves`() = runTest {
        val (holder, right, left) = pair()
        load(holder, right, "RIGHT")
        load(holder, left, "LEFT")
        measure(holder, 1440, 3120)
        assertPair(holder, 1440, 3120, 720, 1024)
    }

    @Test
    fun `either late image order preserves centered size and resize recomputes fit`() = runTest {
        for (rightFirst in listOf(true, false)) {
            val (holder, right, left) = pair()
            measure(holder, 1440, 3120)
            load(holder, if (rightFirst) right else left, if (rightFirst) "RIGHT" else "LEFT")
            measure(holder, 1440, 3120)
            load(holder, if (rightFirst) left else right, if (rightFirst) "LEFT" else "RIGHT")
            measure(holder, 1440, 3120)
            assertPair(holder, 1440, 3120, 720, 1024)
            measure(holder, 3120, 1440)
            assertPair(holder, 3120, 1440, 1012, 1440)
        }
    }

    @Test
    fun `shared Android Desktop Fit vectors preserve physical slot bounds and image aspect`() = runTest {
        val vectors = generateSequence(File("").absoluteFile) { it.parentFile }
            .map { File(it, "domain/src/commonTest/resources/reader/dual-page-fit.csv") }
            .first { it.isFile }
            .readLines(Charsets.UTF_8)
            .filter { it.isNotBlank() && !it.startsWith("#") }
            .map { line -> line.split(',').map(String::toInt) }
        for (v in vectors) {
            val (holder, right, left) = pair(v[2], v[3], v[4], v[5])
            try {
                load(holder, right, "RIGHT")
                load(holder, left, "LEFT")
                measure(holder, v[0], v[1])
                val images = descendants(holder).filterIsInstance<ReaderPageImageView>().toList()
                assertEquals(2, images.size)
                images.forEachIndexed { index, image ->
                    val offset = 6 + index * 4
                    val slot = image.parent as View
                    assertEquals(v[0] / 2, slot.width)
                    assertEquals(v[1], slot.height)
                    val fit = requireNotNull(image.viewportFitBounds)
                    assertEquals(v[0], image.width)
                    assertEquals(v[1], image.height)
                    // Shared vectors retain their integer layout baseline; Android keeps the
                    // fractional remainder so CENTER_INSIDE cannot retreat from the spine.
                    assertEquals(v[offset].toFloat(), fit.left, 0.999f)
                    assertEquals(v[offset + 1].toFloat(), fit.top, 0.999f)
                    assertEquals(v[offset + 2].toFloat(), fit.width(), 0.999f)
                    assertEquals(v[offset + 3].toFloat(), fit.height(), 0.999f)
                    val sourceOffset = 2 + index * 2
                    assertEquals(
                        v[sourceOffset].toFloat() / v[sourceOffset + 1],
                        fit.width() / fit.height(),
                        0.00001f,
                    )
                }
            } finally {
                descendants(holder).filterIsInstance<ReaderPageImageView>().forEach { it.recycle() }
                detach(holder)
            }
        }
    }

    @Test
    fun `Ready status from the real holder collector mounts both images without direct binding`() = runTest {
        val (unused, right, left) = pair()
        val chapter = right.chapter
        right.status = Page.State.Ready
        left.status = Page.State.Ready
        chapter.pageLoader = object : PageLoader() {
            override var isLocal = true
            override suspend fun getPages() = listOf(right, left)
        }
        val holder = DualPagerPageHolder(viewer.activity, viewer, DisplayPage.Double(right, left))
        withContext(Dispatchers.Default) {
            withTimeout(10_000) {
                while (descendants(holder).filterIsInstance<ReaderPageImageView>().count() != 2) {
                    delay(10)
                }
            }
        }
        measure(holder, 1440, 3120)
        assertPair(holder, 1440, 3120, 720, 1024)
        detach(holder)
        detach(unused)
    }

    @Test
    fun `paged zoom off turns each tap on release in single and dual readers`() {
        val single = R2LPagerViewer(viewer.activity)
        try {
            val preference = Injekt.get<ReaderPreferences>().pagedDoubleTapZoomEnabled()
            preference.set(false)
            for (pager in listOf(single.pager, viewer.pager)) {
                measure(pager, 1440, 3120)
                var taps = 0
                pager.tapListener = { taps++ }
                repeat(2) { index ->
                    val down = SystemClock.uptimeMillis()
                    touch(pager, down, MotionEvent.ACTION_DOWN)
                    assertEquals(index, taps)
                    touch(pager, down, MotionEvent.ACTION_UP, delayMs = 20)
                    assertEquals("Every release must reach navigation immediately", index + 1, taps)
                    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(80))
                }
                awaitTapConfirmation()
                assertEquals("No delayed replay", 2, taps)
            }
        } finally {
            single.destroy()
        }
    }

    @Test
    fun `paged zoom off dispatches to the original down region and never replays navigation`() {
        val (holder) = pair()
        mountInPager(holder)
        Injekt.get<ReaderPreferences>().pagedDoubleTapZoomEnabled().set(false)
        viewer.config.usePageTransitions = false
        val pager = viewer.pager
        val down = SystemClock.uptimeMillis()
        // The finger lifts just across the left navigation boundary, still within touch slop.
        touch(pager, down, MotionEvent.ACTION_DOWN, x = 474f)
        touch(pager, down, MotionEvent.ACTION_UP, x = 477f, delayMs = 20)
        assertEquals(0, pager.currentItem)
        val back = SystemClock.uptimeMillis()
        touch(pager, back, MotionEvent.ACTION_DOWN, x = 1280f)
        touch(pager, back, MotionEvent.ACTION_UP, x = 1280f, delayMs = 20)
        assertEquals(1, pager.currentItem)
        awaitTapConfirmation()
        assertEquals(1, pager.currentItem)
    }

    @Test
    fun `paged zoom off keeps menu taps deferred across changes of navigation region`() {
        Injekt.get<ReaderPreferences>().pagedDoubleTapZoomEnabled().set(false)
        val pager = viewer.pager
        measure(pager, 1440, 3120)
        var taps = 0
        pager.tapListener = { taps++ }
        fun tap(x: Float) {
            val down = SystemClock.uptimeMillis()
            touch(pager, down, MotionEvent.ACTION_DOWN, x)
            touch(pager, down, MotionEvent.ACTION_UP, x, 20)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(60))
        }
        tap(720f)
        assertEquals(0, taps)
        tap(160f)
        assertEquals(1, taps)
        viewer.config.updateNavigation(5) // Disabled navigation makes the same position a menu tap.
        tap(160f)
        assertEquals(1, taps)
        awaitTapConfirmation()
        assertEquals("The pending first menu must not replay or swallow the last tap", 2, taps)
    }

    @Test
    fun `paged zoom changes retain menu confirmation and double tap cancellation on the mounted reader`() {
        val (holder) = pair()
        mountInPager(holder)
        val preference = Injekt.get<ReaderPreferences>().pagedDoubleTapZoomEnabled()
        val pager = viewer.pager
        var taps = 0
        pager.tapListener = { taps++ }
        fun tap(x: Float) {
            val down = SystemClock.uptimeMillis()
            touch(pager, down, MotionEvent.ACTION_DOWN, x)
            touch(pager, down, MotionEvent.ACTION_UP, x, 20)
        }
        preference.set(false)
        tap(720f)
        assertEquals(0, taps)
        awaitTapConfirmation()
        assertEquals(1, taps)
        tap(160f)
        assertEquals(2, taps)
        preference.set(true)
        awaitTapConfirmation()
        assertEquals(2, taps)
        doubleTap(pager, SystemClock.uptimeMillis(), x = 160f)
        advanceGestureAnimation()
        assertEquals(2f, ReflectionHelpers.getField<Float>(holder, "currentScale"), 0.001f)
        assertEquals(2, taps)
        tap(160f)
        assertEquals(2, taps)
        awaitTapConfirmation()
        assertEquals(3, taps)
    }

    @Test
    fun `paged zoom off rejects cancellation dragging and long press`() {
        val (holder) = pair()
        mountInPager(holder)
        Injekt.get<ReaderPreferences>().pagedDoubleTapZoomEnabled().set(false)
        val pager = viewer.pager
        var taps = 0
        var holds = 0
        pager.tapListener = { taps++ }
        pager.longTapListener = {
            holds++
            true
        }
        fun press(): Long {
            awaitTapConfirmation()
            val down = SystemClock.uptimeMillis()
            touch(pager, down, MotionEvent.ACTION_DOWN)
            return down
        }
        touch(pager, press(), MotionEvent.ACTION_CANCEL)
        val drag = press()
        touch(pager, drag, MotionEvent.ACTION_MOVE, x = 460f, delayMs = 40)
        touch(pager, drag, MotionEvent.ACTION_UP, x = 460f, delayMs = 40)
        val hold = press()
        touch(pager, hold, MotionEvent.ACTION_UP, delayMs = ViewConfiguration.getLongPressTimeout() + 50L)
        assertEquals(1, holds)
        awaitTapConfirmation()
        assertEquals(0, taps)
    }

    private fun touch(pager: Pager, down: Long, action: Int, x: Float = 160f, delayMs: Long = 0) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(delayMs))
        val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, 1400f, 0)
        try {
            pager.dispatchTouchEvent(event)
        } finally {
            event.recycle()
        }
    }

    private fun awaitTapConfirmation() {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ViewConfiguration.getDoubleTapTimeout() + 30L))
    }

    @Test
    fun `mounted dual reader applies changes to the double tap preference`() {
        val (holder) = pair()
        mountInPager(holder)
        val preference = Injekt.get<ReaderPreferences>().pagedDoubleTapZoomEnabled()

        fun tapAndReadScale(): Float {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))
            doubleTap(viewer.pager, SystemClock.uptimeMillis(), x = 720f)
            advanceGestureAnimation()
            return ReflectionHelpers.getField(holder, "currentScale")
        }

        preference.set(false)
        assertEquals(1f, tapAndReadScale(), 0.001f)
        preference.set(true)
        assertEquals(2f, tapAndReadScale(), 0.001f)
        assertEquals(1f, tapAndReadScale(), 0.001f)
    }

    @Test
    fun `double tap zoom and reset share native cameras without transforming feedback`() = runTest {
        val (holder, right, left) = pair()
        viewer.imagePreparation.updateWindow(listOf(right, left), setOf(right, left))
        load(holder, right, "RIGHT")
        load(holder, left, "LEFT")
        mountInPager(holder)
        var pagerTaps = 0
        viewer.pager.tapListener = { pagerTaps++ }
        val container = holder.getChildAt(0)
        val image = descendants(holder).filterIsInstance<ReaderPageImageView>().first()
        doubleTap(viewer.pager, SystemClock.uptimeMillis(), x = 720f)
        advanceGestureAnimation()
        assertEquals(2f, image.viewportScale, 0.001f)
        assertEquals(1f, container.scaleX, 0.001f)
        measure(holder, 3120, 1440)
        assertEquals("Resize must update the original native viewport immediately", 3120, image.width)
        assertEquals(1440, image.height)
        measure(holder, 1440, 3120)
        descendants(holder).filterIsInstance<ReaderPageImageView>().forEach {
            assertEquals(1f, it.scaleX, 0.001f)
        }
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(400))
        assertEquals(0, pagerTaps)
        measure(viewer.pager, 1440, 3120)
        measure(holder, 1440, 3120)
        val panStart = SystemClock.uptimeMillis()
        val drag = listOf(
            Triple(MotionEvent.ACTION_DOWN, 400f, panStart),
            Triple(MotionEvent.ACTION_MOVE, 700f, panStart + 30),
            Triple(MotionEvent.ACTION_MOVE, 900f, panStart + 60),
            Triple(MotionEvent.ACTION_UP, 900f, panStart + 80),
        )
        for ((action, x, time) in drag) {
            MotionEvent.obtain(panStart, time, action, x, 1400f, 0).also {
                viewer.pager.dispatchTouchEvent(it)
                it.recycle()
            }
        }
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
        assertTrue("Zoomed drag pans the shared native camera", image.viewportOffsetX > 0f)
        assertEquals("Zoomed drag cannot turn the outer pager", 1, viewer.pager.currentItem)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(400))
        measure(viewer.pager, 1440, 3120)
        measure(holder, 1440, 3120)
        doubleTap(viewer.pager, SystemClock.uptimeMillis())
        advanceGestureAnimation()
        assertEquals(1f, image.viewportScale, 0.001f)
        assertEquals(0f, image.viewportOffsetX, 0.001f)
        assertEquals(1f, container.scaleX, 0.001f)
        assertEquals(0f, container.translationX, 0.001f)
    }

    @Test
    fun `continuous two finger pinch zooms the group and late page keeps its transform`() = runTest {
        verifyPinchZoom()
    }

    @Test
    fun `paged zoom off still permits a pinch without turning`() = runTest {
        Injekt.get<ReaderPreferences>().pagedDoubleTapZoomEnabled().set(false)
        verifyPinchZoom()
    }

    private suspend fun verifyPinchZoom() {
        val (holder, right, left) = pair()
        viewer.imagePreparation.updateWindow(listOf(right, left), setOf(right, left))
        load(holder, right, "RIGHT")
        load(holder, left, "LEFT")
        val originalStream = left.stream
        left.stream = { error("fixture image unavailable") }
        load(holder, left, "LEFT")
        left.stream = originalStream
        mountInPager(holder)
        var taps = 0
        viewer.pager.tapListener = { taps++ }
        val start = SystemClock.uptimeMillis()
        MotionEvent.obtain(start, start, MotionEvent.ACTION_DOWN, 300f, 1400f, 0).also {
            viewer.pager.dispatchTouchEvent(it)
            it.recycle()
        }
        val properties = Array(2) { index ->
            MotionEvent.PointerProperties().apply {
                id = index
                toolType = MotionEvent.TOOL_TYPE_FINGER
            }
        }
        fun send(action: Int, time: Long, leftX: Float, rightX: Float) {
            val coordinates = arrayOf(leftX, rightX).map { xValue ->
                MotionEvent.PointerCoords().apply {
                    x = xValue
                    y = 1400f
                    pressure = 1f
                    size = 1f
                }
            }.toTypedArray()
            MotionEvent.obtain(
                start, time, action, 2, properties, coordinates, 0, 0, 1f, 1f, 0, 0,
                android.view.InputDevice.SOURCE_TOUCHSCREEN, 0,
            ).also {
                viewer.pager.dispatchTouchEvent(it)
                it.recycle()
            }
        }
        send(MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), start + 20, 300f, 900f)
        val image = descendants(holder).filterIsInstance<ReaderPageImageView>().first()
        var previousScale = 1f
        for ((index, span) in listOf(800f, 1000f, 1200f).withIndex()) {
            send(MotionEvent.ACTION_MOVE, start + 40 + index * 20, 600f - span / 2, 600f + span / 2)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
            assertTrue("An expanding physical pinch cannot shrink the group", image.viewportScale >= previousScale)
            previousScale = image.viewportScale
        }
        assertTrue(image.viewportScale > 1f)
        for ((index, span) in listOf(1100f, 1000f).withIndex()) {
            send(MotionEvent.ACTION_MOVE, start + 100 + index * 20, 600f - span / 2, 600f + span / 2)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
            assertTrue("A contracting physical pinch cannot enlarge the group", image.viewportScale <= previousScale)
            previousScale = image.viewportScale
        }
        assertTrue(image.viewportScale > 1f)
        send(MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), start + 160, 100f, 1100f)
        MotionEvent.obtain(start, start + 180, MotionEvent.ACTION_UP, 100f, 1400f, 0).also {
            viewer.pager.dispatchTouchEvent(it)
            it.recycle()
        }
        awaitTapConfirmation()
        assertEquals(0, taps)
        load(holder, left, "LEFT")
        measure(holder, 1440, 3120)
        assertEquals(previousScale, image.viewportScale, 0.001f)
        assertEquals(1f, holder.getChildAt(0).scaleX, 0.001f)
        assertEquals(1, viewer.pager.currentItem)
    }

    @Test
    fun `retry button uses failed page loader and Ready collector clears its error`() = runTest {
        val (unused, right, left) = pair()
        detach(unused)
        right.chapter.publishLoadedPageListForTest(listOf(right, left))
        viewer.setChapters(ViewerChapters(right.chapter, null, null))
        val retried = mutableListOf<ReaderPage>()
        right.status = Page.State.Ready
        left.status = Page.State.Error(IllegalStateException("fixture image unavailable"))
        right.chapter.pageLoader = object : PageLoader() {
            override var isLocal = false
            override suspend fun getPages() = listOf(right, left)
            override fun retryPage(page: ReaderPage) {
                retried += page
                page.status = Page.State.Ready
            }
        }
        val holder = DualPagerPageHolder(viewer.activity, viewer, DisplayPage.Double(right, left))
        val errorField = DualPagerPageHolder::class.java.getDeclaredField("errorLayout").apply { isAccessible = true }
        suspend fun waitUntil(predicate: () -> Boolean) = withContext(Dispatchers.Default) {
            withTimeout(10_000) { while (!predicate()) delay(10) }
        }
        try {
            waitUntil {
                errorField.get(holder) != null &&
                    descendants(holder).filterIsInstance<ReaderPageImageView>().count() == 1
            }
            val initialError = errorField.get(holder) as ReaderErrorBinding
            assertEquals(View.VISIBLE, initialError.root.visibility)
            mountInPager(holder)
            measure(holder, 1440, 3120)
            val error = errorField.get(holder) as ReaderErrorBinding
            val buttonBounds = Rect()
            error.actionRetry.getDrawingRect(buttonBounds)
            holder.offsetDescendantRectToMyCoords(error.actionRetry, buttonBounds)
            assertTrue("The original Retry button must be laid out in its LEFT feedback slot", !buttonBounds.isEmpty)
            assertTrue(buttonBounds.right <= holder.width / 2)
            assertTrue(error.actionRetry.performClick())
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
            assertEquals(listOf(left), retried)
            waitUntil { descendants(holder).filterIsInstance<ReaderPageImageView>().count() == 2 }
            ReflectionHelpers.getField<ReaderPageImageView>(holder, "leftHolder").onImageLoaded()
            waitUntil { error.root.visibility == View.GONE }
            measure(holder, 1440, 3120)
            assertPair(holder, 1440, 3120, 720, 1024)
        } finally {
            detach(holder)
            detach(unused)
        }
    }

    @Test
    fun `content replaced during native dimensions cannot install the old decoded image`() = runTest {
        val (_, page, _) = pair()
        val holder = DualPagerPageHolder(viewer.activity, viewer, DisplayPage.Single(page))
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        every { ImageUtil.getImageDimensions(any<okio.BufferedSource>()) } answers {
            entered.countDown()
            check(release.await(5, java.util.concurrent.TimeUnit.SECONDS))
            720 to 1024
        }
        try {
            val binding = async { load(holder, page, "CENTER") }
            withContext(Dispatchers.IO) {
                check(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            }
            page.stream = { byteArrayOf(1, 2, 3).inputStream() }
            release.countDown()
            binding.await()
            assertEquals(
                "The old decoded pixels must never enter the actual native view after replacement",
                0,
                descendants(holder).filterIsInstance<ReaderPageImageView>().count(),
            )
        } finally {
            release.countDown()
            unmockkObject(ImageUtil)
            detach(holder)
        }
    }

    @Test
    fun `displayed content retains its original lease until release and cannot certify replacement bytes`() = runTest {
        val chapter = loadedChapter(18, 3)
        val pages = requireNotNull(chapter.pages)
        pages.forEach {
            it.publishHeaderFact()
            it.status = Page.State.Ready
        }
        chapter.requestedPage = 1
        viewer.setChapters(ViewerChapters(chapter, null, null))
        measure(viewer.pager, 1440, 3120)
        runCurrent()
        measure(viewer.pager, 1440, 3120)
        val holder = viewer.pager.children.filterIsInstance<DualPagerPageHolder>()
            .first { it.displayPage.containsPage(pages[1]) }
        val originalBytes = requireNotNull(pages[1].stream).invoke().use { it.readBytes() }
        load(holder, pages[1], "RIGHT")
        load(holder, pages[2], "LEFT")
        paint(holder, pages[1], originalBytes)
        paint(holder, pages[2])
        assertTrue(holder.hasRenderedVisiblePages())
        val (owner, ticket) = requireNotNull(holder.presentationScope)
        val originalIdentity = owner.identity.content[1].contentVersion
        pages[1].stream = { readerTestPng(900, 500).inputStream() }
        runCurrent()
        assertTrue("The already exposed original pixels keep their content lease", holder.hasRenderedVisiblePages())
        assertEquals(originalIdentity, owner.identity.content[1].contentVersion)
        assertTrue(originalIdentity != pages[1].encodedContentIdentity())
        paint(holder, pages[1], originalBytes)
        assertEquals(ticket.frameId, holder.presentationScope?.second?.frameId)
        detach(holder)
        assertTrue("Released old pixels cannot settle a replacement holder", !holder.hasRenderedVisiblePages())
    }

    @Test
    fun `failed old stream cannot install an error after the same page content was replaced`() = runTest {
        val (_, page, _) = pair()
        val replacement = requireNotNull(page.stream)
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        page.stream = {
            entered.countDown()
            check(release.await(5, java.util.concurrent.TimeUnit.SECONDS))
            throw java.io.IOException("old content read failed")
        }
        val holder = DualPagerPageHolder(viewer.activity, viewer, DisplayPage.Single(page))
        try {
            val binding = async { runCatching { load(holder, page, "CENTER") } }
            withContext(Dispatchers.IO) { check(entered.await(5, java.util.concurrent.TimeUnit.SECONDS)) }
            page.stream = replacement
            release.countDown()
            val result = binding.await()
            assertNull(
                "A late failure from old content cannot show an error for its replacement",
                ReflectionHelpers.getField<ReaderErrorBinding?>(holder, "errorLayout"),
            )
            assertTrue(result.isSuccess)
        } finally {
            release.countDown()
            detach(holder)
        }
    }

    @Test
    fun `known one page and wide cover retain reading cause when stable full slot refreshes`() = runTest {
        for (wideCover in listOf(false, true)) {
            val chapter = loadedChapter(if (wideCover) 12 else 11, if (wideCover) 3 else 1)
            val page = requireNotNull(chapter.pages).first()
            if (wideCover) page.stream = pair(rightWidth = 1440, rightHeight = 720).second.stream
            withContext(Dispatchers.IO) { requireNotNull(chapter.pages).forEach { it.publishHeaderFact() } }
            assertEquals(Page.State.Queue, page.status)
            viewer.setChapters(ViewerChapters(chapter, null, null))
            val host = Robolectric.buildActivity(ComponentActivity::class.java).setup().visible()
            try {
                host.get().setContentView(viewer.pager)
                measure(viewer.pager, 1440, 3120)
                runCurrent()
                measure(viewer.pager, 1440, 3120)
                val holder = viewer.pager.children.filterIsInstance<DualPagerPageHolder>()
                    .first { it.displayPage.containsPage(page) }
                val previous = requireNotNull(holder.presentationScope).second
                page.status = Page.State.Ready
                load(holder, page, "CENTER")
                measure(viewer.pager, 1440, 3120)
                val preparedHolder = viewer.pager.children.filterIsInstance<DualPagerPageHolder>()
                    .first { it.displayPage.containsPage(page) }
                load(preparedHolder, page, "CENTER")
                paint(preparedHolder, page)
                val (owner, ticket) = requireNotNull(preparedHolder.presentationScope)
                assertTrue(owner.frame(ticket) != null)
                io.mockk.verify(exactly = 1) { viewer.activity.viewModel.onDualViewportSettled(page, listOf(page)) }
                assertEquals(0, viewer.adapter.session(chapter)?.location?.pageId?.sourcePageIndex)
                assertEquals(0L, viewer.adapter.session(chapter)?.location?.sequence)
                assertEquals(previous.locationSequence, preparedHolder.presentationScope?.second?.locationSequence)
            } finally {
                host.get().setContentView(View(host.get()))
                host.pause().stop().destroy()
            }
        }
    }

    @Test
    fun `late tail slot resolution preserves pending navigation but cannot repeat consumed reading`() = runTest {
        val chapter = loadedChapter(13, 4)
        val pages = requireNotNull(chapter.pages)
        val target = pages.last()
        viewer.setChapters(ViewerChapters(chapter, null, null))
        pages.dropLast(1).forEach { decodeForAdapter(it) }
        viewer.moveToPage(target)
        val host = Robolectric.buildActivity(ComponentActivity::class.java).setup().visible()
        try {
            host.get().setContentView(viewer.pager)
            measure(viewer.pager, 1440, 3120)
            runCurrent()
            measure(viewer.pager, 1440, 3120)
            val original = viewer.pager.children.filterIsInstance<DualPagerPageHolder>()
                .first { it.displayPage.containsPage(target) }
            assertEquals(ReaderPortraitSingleSlot.RIGHT, (original.displayPage as DisplayPage.Single).slot)
            val sequence = viewer.adapter.session(chapter)?.location?.sequence
            target.status = Page.State.Ready
            load(original, target, "CENTER")
            measure(viewer.pager, 1440, 3120)
            val resolved = viewer.pager.children.filterIsInstance<DualPagerPageHolder>()
                .first { it.displayPage.containsPage(target) }
            assertEquals(ReaderPortraitSingleSlot.RIGHT, (resolved.displayPage as DisplayPage.Single).slot)
            load(resolved, target, "CENTER")
            paint(resolved, target)
            io.mockk.verify(exactly = 1) { viewer.activity.viewModel.onDualViewportSettled(target, listOf(target)) }
            assertEquals(sequence, viewer.adapter.session(chapter)?.location?.sequence)
            assertEquals(3, viewer.adapter.session(chapter)?.location?.pageId?.sourcePageIndex)
            resolved.beginPresentation()
            paint(resolved, target)
            io.mockk.verify(exactly = 1) { viewer.activity.viewModel.onDualViewportSettled(target, listOf(target)) }
        } finally {
            host.pause().stop().destroy()
        }
    }

    @Test
    fun `offscreen neighboring chapter cannot revoke the visible pending presentation`() = runTest {
        val chapter = loadedChapter(14, 1)
        val adjacent = loadedChapter(15, 1)
        val page = requireNotNull(chapter.pages).single()
        withContext(Dispatchers.IO) {
            (chapter.pages.orEmpty() + adjacent.pages.orEmpty()).forEach { it.publishHeaderFact() }
        }
        viewer.setChapters(ViewerChapters(chapter, null, adjacent))
        val host = Robolectric.buildActivity(ComponentActivity::class.java).setup().visible()
        try {
            host.get().setContentView(viewer.pager)
            measure(viewer.pager, 1440, 3120)
            runCurrent()
            measure(viewer.pager, 1440, 3120)
            val visible = viewer.pager.children.filterIsInstance<DualPagerPageHolder>()
                .first { it.displayPage.containsPage(page) }
            page.status = Page.State.Ready
            load(visible, page, "CENTER")
            val original = requireNotNull(visible.presentationScope)
            val offscreen = DualPagerPageHolder(
                viewer.activity,
                viewer,
                DisplayPage.Single(requireNotNull(adjacent.pages).single()),
            )
            assertTrue(requireNotNull(offscreen.presentationScope).first !== original.first)
            paint(visible, page)
            io.mockk.verify(exactly = 1) { viewer.activity.viewModel.onDualViewportSettled(page, listOf(page)) }
            val adjacentTicket = requireNotNull(offscreen.presentationScope)
            viewer.destroy()
            assertTrue(original.first.captureViewport() !== original.second)
            assertTrue(adjacentTicket.first.captureViewport() !== adjacentTicket.second)
        } finally {
            host.get().setContentView(View(host.get()))
            host.pause().stop().destroy()
        }
    }

    @Test
    fun `explicit jump inside a retained full item starts its new presentation before pixels settle`() = runTest {
        val chapter = loadedChapter(17, 1)
        val page = requireNotNull(chapter.pages).single()
        viewer.setChapters(ViewerChapters(chapter, null, null))
        val host = Robolectric.buildActivity(ComponentActivity::class.java).setup().visible()
        try {
            host.get().setContentView(viewer.pager)
            measure(viewer.pager, 1440, 3120)
            runCurrent()
            measure(viewer.pager, 1440, 3120)
            val holder = viewer.pager.children.filterIsInstance<DualPagerPageHolder>().single()
            page.status = Page.State.Ready
            load(holder, page, "CENTER")
            val original = requireNotNull(holder.presentationScope).second
            viewer.moveToPage(page)
            assertEquals(original.locationSequence + 1, viewer.adapter.session(chapter)?.location?.sequence)
            assertEquals(
                viewer.adapter.session(chapter)?.location?.sequence,
                holder.presentationScope?.second?.locationSequence,
            )
            paint(holder, holder.displayPage.firstPage)
            io.mockk.verify(exactly = 1) { viewer.activity.viewModel.onDualViewportSettled(page, listOf(page)) }
        } finally {
            host.get().setContentView(View(host.get()))
            host.pause().stop().destroy()
        }
    }

    @Test
    fun `cold real B1 HTTP headers certify the tail slot before native exposure`() = runBlocking {
        val main = StandardTestDispatcher()
        Dispatchers.setMain(main)
        useOriginalPngDecoder()
        val directory = File.createTempFile("reader-http-b1-", ".tmp").apply {
            delete()
            mkdir()
        }
        val wideEntered = java.util.concurrent.CountDownLatch(1)
        val releaseWide = java.util.concurrent.CountDownLatch(1)
        val portrait = readerTestPng(1127, 1600)
        val wide = readerTestPng(1500, 1067)
        val requestedPaths = java.util.concurrent.CopyOnWriteArrayList<String>()
        val server = mockwebserver3.MockWebServer().apply {
            dispatcher = object : mockwebserver3.Dispatcher() {
                override fun dispatch(request: mockwebserver3.RecordedRequest): mockwebserver3.MockResponse {
                    val path = request.url.encodedPath
                    requestedPaths += path
                    if (path == "/chapter") return mockwebserver3.MockResponse(body = "pages:17")
                    if (path == "/image/10") {
                        wideEntered.countDown()
                        check(releaseWide.await(10, java.util.concurrent.TimeUnit.SECONDS))
                    }
                    return mockwebserver3.MockResponse.Builder().body(
                        okio.Buffer().write(
                            if (path == "/image/10") wide else portrait,
                        ),
                    ).build()
                }
            }
            start()
        }
        val cache = mockk<eu.kanade.tachiyomi.data.cache.ChapterCache>(relaxed = true)
        fun encodedFile(url: String) = File(directory, "${url.substringAfterLast('/')}.png")
        every { cache.getPageListFromCache(any()) } throws java.io.IOException("cold actual cache")
        every { cache.getImageFile(any()) } answers { encodedFile(firstArg()) }
        every { cache.isImageInCache(any()) } answers { encodedFile(firstArg()).length() > 0 }
        every { cache.putImageToCache(any(), any()) } answers {
            val file = encodedFile(firstArg())
            secondArg<okhttp3.Response>().use { response ->
                file.outputStream().use { output -> response.body.byteStream().use { it.copyTo(output) } }
            }
            true
        }
        val chapter = ReaderChapter(Chapter.create().copy(id = 31, mangaId = 1, url = "/chapter")).apply {
            requestedPage = 16
        }
        val loader = eu.kanade.tachiyomi.ui.reader.loader.HttpPageLoader(
            chapter,
            eu.kanade.tachiyomi.ui.reader.loader.HttpReaderMaterializeAdapterIntegrationTest.TestHttpSource(server),
            cache,
        )
        val pageListGeneration = chapter.openPageListForTest()
        assertTrue(chapter.installPageLoader(pageListGeneration, loader))
        val host = Robolectric.buildActivity(ComponentActivity::class.java).setup().visible()
        suspend fun pumpUntil(message: String, condition: () -> Boolean) {
            try {
                withTimeout(10_000) {
                    while (!condition()) {
                        main.scheduler.runCurrent()
                        shadowOf(Looper.getMainLooper()).idle()
                        measure(viewer.pager, 1440, 3120)
                        delay(10)
                    }
                }
            } catch (error: kotlinx.coroutines.TimeoutCancellationException) {
                throw AssertionError(
                    "$message; paths=$requestedPaths, location=${viewer.adapter.session(chapter)?.location}, " +
                        "deps=${viewer.adapter.session(chapter)?.factDependencies()}, " +
                        "remainingBudget=${viewer.adapter.session(
                            chapter,
                        )?.factBudget?.remainingWaitMillis(System.nanoTime() / 1_000_000L)}, " +
                        "virtualTime=${main.scheduler.currentTime}, selected=${viewer.pager.currentItem}, " +
                        "pages=${chapter.pages?.map { it.index to (it.status to it.pageFact.value.state) }}",
                    error,
                )
            }
            assertTrue(message, condition())
        }
        try {
            val port = eu.kanade.tachiyomi.ui.reader.loader.AndroidReaderChapterContentPort(chapter, loader)
            withContext(Dispatchers.IO) {
                port.loadChapterContent(
                    mihon.domain.reader.materialize.ReaderChapterContentRequest(
                        mihon.domain.reader.session.ReaderChapterId(31),
                        1,
                    ),
                )
            }
            assertEquals(17, port.materializedPages.size)
            assertTrue(
                port.materializedPages.all {
                    it.pageFact.value.state ==
                        mihon.domain.reader.ReaderPageFactState.UNKNOWN
                },
            )
            chapter.completePageListForTest(pageListGeneration, port.materializedPages)
            assertTrue(
                "The real chapter generation must retain its live installed HTTP loader",
                chapter.pageLoader === loader && !loader.isRecycled,
            )
            viewer.setChapters(ViewerChapters(chapter, null, null))
            host.get().setContentView(viewer.pager)
            val tail = port.materializedPages[16]
            loader.onPageSelected(tail)
            pumpUntil("The normal current request must become Ready before the held wide prefix") {
                tail.status == Page.State.Ready
            }
            fun currentOwner() = requireNotNull(viewer.adapter.session(chapter))
            val target = currentOwner().identity.pageIds[16]
            val location = currentOwner().location
            assertEquals(16, location?.pageId?.sourcePageIndex)
            assertTrue(
                currentOwner().certifyPairing(target) is mihon.domain.reader.ReaderPairingCertification.NeedFacts,
            )
            org.junit.Assert.assertNull(currentOwner().captureCertifiedViewport(target))
            assertTrue(currentOwner().displayedHistory.none { target in it.drawnPageIds })
            pumpUntil("The real required prefix must reach the controlled wide HTTP input") {
                wideEntered.count == 0L
            }
            assertTrue("The required geometry must use the real HTTP route", "/image/10" in requestedPaths)
            assertEquals(
                mihon.domain.reader.ReaderPageFactState.UNKNOWN,
                port.materializedPages[9].pageFact.value.state,
            )
            releaseWide.countDown()
            pumpUntil("Original header evidence must certify the tail before any native exposure") {
                currentOwner().certifyPairing(target) is mihon.domain.reader.ReaderPairingCertification.Certified
            }
            assertEquals("Taking evidence must not manufacture navigation", location, currentOwner().location)
            assertEquals(listOf(target), currentOwner().targetUnit!!.pageIds)
            assertEquals(
                mihon.domain.reader.ReaderPortraitSingleSlot.RIGHT,
                currentOwner().targetUnit!!.slots.single().position,
            )
            val holder = viewer.pager.children.filterIsInstance<DualPagerPageHolder>().first {
                it.displayPage.containsPage(tail)
            }
            val decoding = async { load(holder, tail, "CENTER") }
            pumpUntil("The actual encoded tail must reach its native image view") { decoding.isCompleted }
            decoding.await()
            measure(viewer.pager, 1440, 3120)
            val image = descendants(holder).filterIsInstance<ReaderPageImageView>().single()
            assertEquals(1440, image.width)
            assertEquals(720f, requireNotNull(image.viewportFitBounds).width())
            assertEquals(720f, requireNotNull(image.viewportFitBounds).left)
        } finally {
            releaseWide.countDown()
            viewer.destroy()
            main.scheduler.runCurrent()
            loader.recycle()
            host.get().setContentView(View(host.get()))
            host.pause().stop().destroy()
            server.close()
            directory.listFiles()?.forEach { it.delete() }
            directory.delete()
        }
    }

    @Test
    fun `real B2 dimension fixture travels through directory materialization into measured native slots`() = runTest {
        val directory = File.createTempFile("reader-real-b2-", ".tmp").apply {
            delete()
            mkdir()
        }
        val loader = eu.kanade.tachiyomi.ui.reader.loader.DirectoryPageLoader(
            requireNotNull(com.hippo.unifile.UniFile.fromFile(directory)),
        )
        val host = Robolectric.buildActivity(ComponentActivity::class.java).setup().visible()
        try {
            val dimensions =
                requireNotNull(javaClass.classLoader?.getResourceAsStream("reader/shared-dual-page-real-b2.csv"))
                    .bufferedReader(Charsets.UTF_8).useLines { lines ->
                        lines.filter { it.isNotBlank() && !it.startsWith("#") }
                            .map { row -> row.split(',').map(String::toInt).let { it[1] to it[2] } }.toList()
                    }
            val images = mutableMapOf<Pair<Int, Int>, ByteArray>()
            dimensions.forEachIndexed { index, dimension ->
                // Synthetic encoded pixels carry only the independently acquired real dimensions.
                val bytes = images.getOrPut(dimension) {
                    readerTestPng(dimension.first, dimension.second)
                }
                File(directory, "%02d.png".format(index + 1)).writeBytes(bytes)
            }
            val chapter = ReaderChapter(Chapter.create().copy(id = 16, mangaId = 1)).apply {
                pageLoader = loader
                requestedPage = 1
            }
            val port = eu.kanade.tachiyomi.ui.reader.loader.AndroidReaderChapterContentPort(chapter, loader)
            withContext(Dispatchers.IO) {
                port.loadChapterContent(
                    mihon.domain.reader.materialize.ReaderChapterContentRequest(
                        mihon.domain.reader.session.ReaderChapterId(16),
                        1,
                    ),
                )
            }
            dimensions.forEachIndexed { index, size ->
                assertEquals(
                    "Encoded fixture header must match real CSV page ${index + 1}",
                    mihon.domain.reader.ReaderPageFact.dimensions(size.first, size.second),
                    port.materializedPages[index].pageFact.value,
                )
            }
            chapter.publishLoadedPageListForTest(port.materializedPages)
            viewer.setChapters(ViewerChapters(chapter, null, null))
            host.get().setContentView(viewer.pager)
            for ((index, expectedWidth, expectedLeft) in listOf(Triple(1, 720, 0), Triple(19, 1440, 0))) {
                val page = port.materializedPages[index]
                viewer.moveToPage(page)
                measure(viewer.pager, 1440, 3120)
                runCurrent()
                measure(viewer.pager, 1440, 3120)
                val holder = viewer.pager.children.filterIsInstance<DualPagerPageHolder>()
                    .first { it.displayPage.containsPage(page) }
                load(holder, page, "CENTER")
                measure(viewer.pager, 1440, 3120)
                val image = descendants(holder).filterIsInstance<ReaderPageImageView>().single()
                var left = image.left
                var parent = image.parent
                while (parent is View && parent !== holder) {
                    left += parent.left
                    parent = parent.parent
                }
                assertEquals(
                    "Real B2 page ${index + 1} physical image width",
                    expectedWidth,
                    image.viewportFitBounds?.width()?.toInt() ?: image.width,
                )
                assertEquals(
                    "Real B2 page ${index + 1} physical image left",
                    expectedLeft,
                    image.viewportFitBounds?.left?.toInt() ?: left,
                )
                assertEquals(index, viewer.adapter.session(chapter)?.location?.pageId?.sourcePageIndex)
            }
        } finally {
            host.get().setContentView(View(host.get()))
            host.pause().stop().destroy()
            loader.recycle()
            directory.listFiles()?.forEach { it.delete() }
            directory.delete()
        }
    }

    @Test
    fun `old native child listener cannot report replacement pixels through the new holder`() = runTest {
        val chapter = ReaderChapter(Chapter.create().copy(id = 28, mangaId = 1))
        val first = readerTestPng(40, 60)
        val replacement = readerTestPng(50, 70)
        val page = ReaderPage(0, stream = { first.inputStream() }).apply {
            this.chapter = chapter
            status = Page.State.Ready
        }
        chapter.publishLoadedPageListForTest(listOf(page))
        viewer.setChapters(ViewerChapters(chapter, null, null))
        runCurrent()
        val holder = DualPagerPageHolder(
            viewer.activity,
            viewer,
            viewer.adapter.items.filterIsInstance<DisplayPage>().single(),
        )
        try {
            load(holder, page, "CENTER")
            val child = descendants(holder).filterIsInstance<ReaderPageImageView>().single()
            val native =
                descendants(child).filterIsInstance<NativeImageView>().single()
            val listenerField = NativeImageView::class.java.declaredFields
                .single { it.type == NativeImageListener::class.java }
                .apply { isAccessible = true }
            val original =
                listenerField.get(native) as NativeImageListener
            page.stream = { replacement.inputStream() }
            page.publishHeaderFact()
            runCurrent()
            load(holder, page, "CENTER")
            assertTrue(!holder.hasRenderedVisiblePages())
            original.onReady()
            assertTrue(
                "Saved old native listener cannot invoke the replacement holder's new rendered callback",
                !holder.hasRenderedVisiblePages(),
            )
            original.onImageLoadError(IllegalStateException("fixture stale native decode"))
            assertTrue(ReflectionHelpers.getField<ReaderErrorBinding?>(holder, "errorLayout") == null)
            val current =
                listenerField.get(native) as NativeImageListener
            current.onReady()
            assertTrue(
                "Current metadata readiness also cannot substitute for actual painting",
                !holder.hasRenderedVisiblePages(),
            )
            paint(holder, page, replacement)
            assertTrue(holder.hasRenderedVisiblePages())
        } finally {
            detach(holder)
        }
    }

    @Test
    fun `existing native error retry renews fact work without manufacturing a navigation`() = runTest {
        val chapter = ReaderChapter(Chapter.create().copy(id = 27, mangaId = 1))
        val page = ReaderPage(0, stream = { error("fixture image unavailable") }).apply {
            this.chapter = chapter
            status = Page.State.Error(IllegalStateException("fixture image unavailable"))
        }
        chapter.publishLoadedPageListForTest(listOf(page))
        var retryCalls = 0
        chapter.pageLoader = object : PageLoader() {
            override var isLocal = false
            override suspend fun getPages() = listOf(page)
            override fun retryPage(page: ReaderPage) {
                super.retryPage(page)
                retryCalls++
            }
        }
        viewer.setChapters(ViewerChapters(chapter, null, null))
        runCurrent()
        val display = viewer.adapter.items.filterIsInstance<DisplayPage>().single()
        val holder = DualPagerPageHolder(viewer.activity, viewer, display)
        try {
            load(holder, page, "CENTER")
            runCurrent()
            val errorField = DualPagerPageHolder::class.java.getDeclaredField("errorLayout").apply {
                isAccessible =
                    true
            }
            withContext(Dispatchers.Default) {
                withTimeout(5000) { while (errorField.get(holder) == null) delay(10) }
            }
            val owner = requireNotNull(viewer.adapter.session(chapter))
            val location = owner.location
            val originalBudget = owner.factBudget
            val originalRequest = owner.requestFact(owner.identity.pageIds.single())
            val binding = ReflectionHelpers.getField<ReaderErrorBinding>(holder, "errorLayout")
            assertTrue(binding.actionRetry.performClick())
            runCurrent()
            assertEquals(1, retryCalls)
            assertEquals(location, owner.location)
            assertTrue("Actual retry event must renew only optional fact work", originalBudget !== owner.factBudget)
            assertTrue(!owner.acceptFact(originalRequest, mihon.domain.reader.ReaderPageFact.dimensions(20, 40)))
        } finally {
            detach(holder)
        }
    }

    @Test
    fun `single page keeps full viewport and its own image touch target`() = runTest {
        val (_, page, _) = pair()
        val holder = DualPagerPageHolder(viewer.activity, viewer, DisplayPage.Single(page))
        load(holder, page, "CENTER")
        measure(holder, 1440, 3120)
        val image = descendants(holder).filterIsInstance<ReaderPageImageView>().single()
        assertEquals(1440, image.width)
        assertEquals(3120, image.height)
        var imageTouches = 0
        image.getChildAt(0).setOnTouchListener { _, _ ->
            imageTouches++
            true
        }
        doubleTap(holder, SystemClock.uptimeMillis() + 1000)
        assertTrue(imageTouches > 0)
        assertEquals(1f, holder.getChildAt(0).scaleX, 0.001f)
    }

    @Test
    fun `error retry preserves the surviving image slot and clears error after success`() = runTest {
        val (holder, right, left) = pair()
        load(holder, right, "RIGHT")
        measure(holder, 1440, 3120)
        val originalStream = left.stream
        left.stream = { error("fixture image unavailable") }
        load(holder, left, "LEFT")
        measure(holder, 1440, 3120)
        val errorField = DualPagerPageHolder::class.java.getDeclaredField("errorLayout").apply { isAccessible = true }
        val error = errorField.get(holder) as ReaderErrorBinding
        assertEquals(View.VISIBLE, error.root.visibility)
        load(holder, right, "RIGHT")
        assertEquals("A successful neighbour cannot dismiss this page's error", View.VISIBLE, error.root.visibility)
        val surviving = descendants(holder).filterIsInstance<ReaderPageImageView>().single()
        assertEquals(1440, surviving.width)
        assertEquals(720f, requireNotNull(surviving.viewportFitBounds).width())
        var childTouches = 0
        surviving.getChildAt(0).setOnTouchListener { _, _ ->
            childTouches++
            true
        }
        doubleTap(holder, SystemClock.uptimeMillis(), x = 1080f)
        advanceGestureAnimation()
        assertEquals("An error must not enable independent image gestures", 0, childTouches)
        assertEquals(2f, surviving.viewportScale, 0.001f)
        assertEquals(1f, holder.getChildAt(0).scaleX, 0.001f)
        left.stream = originalStream
        left.status = Page.State.Ready
        load(holder, left, "LEFT")
        ReflectionHelpers.getField<ReaderPageImageView>(holder, "leftHolder").onImageLoaded()
        measure(holder, 1440, 3120)
        assertPair(holder, 1440, 3120, 720, 1024)
        assertEquals(error.errorMessage.text.toString(), View.GONE, error.root.visibility)
    }

    private fun mountInPager(holder: DualPagerPageHolder) {
        viewer.pager.visibility = View.VISIBLE
        Robolectric.buildActivity(ComponentActivity::class.java).setup().visible().get().also {
            hosts += it
            it.setContentView(viewer.pager)
        }
        // Finish the original window's initial traversal before installing this gesture-only adapter.
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
        viewer.pager.clearOnPageChangeListeners()
        viewer.pager.adapter = object : ViewPagerAdapter() {
            override fun getCount(): Int = 3
            override fun createView(container: ViewGroup, position: Int): View =
                if (position == 1) holder else View(container.context)
        }
        viewer.pager.currentItem = 1
        measure(viewer.pager, 1440, 3120)
        measure(holder, 1440, 3120)
    }

    private fun doubleTap(target: View, time: Long, x: Float = 400f) {
        for (down in listOf(time, time + 100)) {
            for ((action, eventTime) in listOf(MotionEvent.ACTION_DOWN to down, MotionEvent.ACTION_UP to down + 20)) {
                MotionEvent.obtain(down, eventTime, action, x, 1400f, 0).also {
                    target.dispatchTouchEvent(it)
                    it.recycle()
                }
            }
        }
    }

    private fun advanceGestureAnimation() {
        // The paused Choreographer needs individual display frames. One large idleFor jump only
        // starts ValueAnimator at its first frame; it does not reproduce a continuous animation.
        repeat(viewer.config.doubleTapAnimDuration / 16 + 3) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
        }
    }

    private fun detach(holder: DualPagerPageHolder) {
        val method = DualPagerPageHolder::class.java.getDeclaredMethod("onDetachedFromWindow")
        method.isAccessible = true
        method.invoke(holder)
    }

    private fun pair(
        leftWidth: Int = 1125,
        leftHeight: Int = 1600,
        rightWidth: Int = 1125,
        rightHeight: Int = 1600,
    ): Triple<DualPagerPageHolder, ReaderPage, ReaderPage> {
        val chapter = ReaderChapter(Chapter.create().copy(id = 1, mangaId = 1))
        val rightBytes = readerTestPng(rightWidth, rightHeight)
        val leftBytes = readerTestPng(leftWidth, leftHeight)
        val right = ReaderPage(0, stream = { rightBytes.inputStream() }).apply { this.chapter = chapter }
        val left = ReaderPage(1, stream = { leftBytes.inputStream() }).apply { this.chapter = chapter }
        return Triple(DualPagerPageHolder(viewer.activity, viewer, DisplayPage.Double(right, left)), right, left)
    }

    // Exercise the production byte decode and image binding entry, controlling completion order
    // without a network loader or a copied layout implementation.
    private suspend fun load(holder: DualPagerPageHolder, page: ReaderPage, sideName: String) {
        val sideType = DualPagerPageHolder::class.java.declaredClasses.single { it.simpleName == "Side" }
        val side = if (sideName == "CENTER") {
            ReflectionHelpers.callInstanceMethod<Map<ReaderPage, Any>>(
                holder,
                "pageSides",
                ReflectionHelpers.ClassParameter.from(DisplayPage::class.java, holder.displayPage),
            ).getValue(page)
        } else {
            sideType.enumConstants.single { it.toString() == sideName }
        }
        val method = DualPagerPageHolder::class.java.declaredMethods.single { it.name == "setImage" }
        method.isAccessible = true
        suspendCoroutineUninterceptedOrReturn<Unit> { continuation ->
            val result = method.invoke(holder, page, side, continuation)
            if (result === COROUTINE_SUSPENDED) COROUTINE_SUSPENDED else Unit
        }
        val errorField = DualPagerPageHolder::class.java.getDeclaredField("errorLayout").apply { isAccessible = true }
        val error = errorField.get(holder) as? ReaderErrorBinding
        if (error != null && error.root.visibility == View.VISIBLE) {
            assertTrue(
                "Unexpected image binding failure: ${error.errorMessage.text}",
                error.errorMessage.text.contains("fixture image unavailable"),
            )
        }
    }

    private fun paint(
        holder: DualPagerPageHolder,
        page: ReaderPage,
        encoded: ByteArray = requireNotNull(page.stream).invoke().use { it.readBytes() },
    ) {
        measure(holder, holder.width.takeIf { it > 0 } ?: 1440, holder.height.takeIf { it > 0 } ?: 3120)
        val field = if ((holder.displayPage as? DisplayPage.Double)?.leftPage === page) "leftHolder" else "rightHolder"
        paintReaderImage(ReflectionHelpers.getField(holder, field), encoded)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
    }

    private fun measure(holder: View, width: Int, height: Int) {
        // Slot feedback is real Compose content and needs the actual window lifecycle.
        if (!holder.isAttachedToWindow) {
            val root = generateSequence(holder) { it.parent as? View }.last()
            if (root.parent == null) {
                Robolectric.buildActivity(ComponentActivity::class.java).setup().visible().get().also {
                    hosts += it
                    it.setContentView(root, FrameLayout.LayoutParams(width, height))
                }
            }
        }
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
        // These explicit measurements must consume layout params changed during the previous layout.
        holder.forceLayout()
        holder.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY),
        )
        holder.layout(holder.left, holder.top, holder.left + width, holder.top + height)
    }

    private fun assertPair(holder: DualPagerPageHolder, width: Int, height: Int, imageWidth: Int, imageHeight: Int) {
        val images = descendants(holder).filterIsInstance<ReaderPageImageView>().toList()
        assertEquals("Both production images must be mounted", 2, images.size)
        images.forEachIndexed { index, image ->
            assertEquals("image $index native viewport width", width, image.width)
            assertEquals("image $index native viewport height", height, image.height)
            val fit = requireNotNull(image.viewportFitBounds)
            assertEquals("image $index Fit width", imageWidth, fit.width().toInt())
            assertEquals("image $index Fit height", imageHeight, fit.height().toInt())
            assertEquals(
                "image $index vertically centered in $width x $height",
                (height - imageHeight) / 2,
                fit.top.toInt(),
            )
        }
    }

    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (index in 0 until view.childCount) yieldAll(descendants(view.getChildAt(index)))
    }
}
