package mihon.desktop.ui.reader

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asComposeImageBitmap
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.WindowInfo
import cafe.adriel.voyager.navigator.Navigator
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import mihon.desktop.DesktopUiDependencies
import mihon.desktop.LocalDesktopUiDependencies
import mihon.desktop.reader.DesktopReaderImageAsset
import mihon.desktop.reader.DesktopReaderPageContentOwner
import mihon.desktop.reader.DesktopReaderPageImageDecoder
import mihon.desktop.reader.DesktopReaderPageImagePipeline
import mihon.desktop.reader.DesktopReaderPresentationImageOwner
import mihon.desktop.reader.ReaderPageIoObserver
import mihon.desktop.reader.ReaderPreferences
import mihon.desktop.reader.ReadingMode
import mihon.desktop.reader.desktopReaderSessionState
import mihon.desktop.reader.readerChapterSession
import mihon.desktop.settings.DesktopAppPreferences
import mihon.desktop.ui.reader.presentation.DesktopReaderPresentationRegistry
import mihon.desktop.ui.reader.presentation.ReaderPresentationMode
import mihon.desktop.ui.reader.presentation.desktopReaderPresentationRequest
import mihon.desktop.ui.reader.presentation.withSharedOwner
import mihon.desktop.ui.tutorial.DesktopTutorial
import mihon.domain.reader.ReaderDirection
import mihon.domain.reader.observability.ReaderIoProbe
import mihon.domain.reader.observability.ReaderIoReporter
import mihon.domain.reader.observability.ReaderMonotonicClock
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.Canvas
import org.jetbrains.skia.EncodedImageFormat
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import tachiyomi.core.common.preference.DesktopPreferenceStore
import java.awt.event.InputEvent
import java.awt.event.MouseWheelEvent
import java.io.File
import java.util.concurrent.CopyOnWriteArraySet
import java.util.prefs.Preferences
import org.jetbrains.skia.Image as SkiaImage

@OptIn(ExperimentalComposeUiApi::class, ExperimentalCoroutinesApi::class)
class ReaderPageTurnPresentationTest {
    @ParameterizedTest
    @CsvSource("false,false", "false,true", "true,false", "true,true")
    fun `unfocused reader wheel uses a discrete page turn without scrolling the pager`(
        dual: Boolean,
        rtl: Boolean,
    ) = runTest {
        Fixture(this, dual, rtl, mountUnfocusedViewport = true).use { fixture ->
            fixture.preferences.pageTurnAnimation.set(false)
            fixture.frames(40)

            fixture.horizontalWheel()
            repeat(40) {
                fixture.frame()
                assertEquals(
                    0f,
                    fixture.horizontalPagerOffset() % 400f,
                    0.01f,
                    "An instant wheel turn must stay on a page boundary",
                )
                assertTrue(
                    !fixture.bothPageColorsDrawn,
                    "An instant wheel turn must not move the pager between pages: ${fixture.diagnostic()}",
                )
                runCurrent()
            }
            assertEquals(if (dual) 3 else 1, fixture.page)
            assertTrue(GREEN in fixture.frame())
        }
    }

    @ParameterizedTest
    @CsvSource("false", "true")
    fun `vertical mode mounts a real vertical pager and keeps image progress wiring`(animated: Boolean) = runTest {
        Fixture(this, false, false, vertical = true).use { fixture ->
            fixture.preferences.pageTurnAnimation.set(animated)
            fixture.frames(40)
            assertTrue(fixture.hasVerticalPager(), "Mode 3 must mount vertical scrolling rather than horizontal paging")
            fixture.page = 1
            fixture.frames(40)
            assertEquals(1, fixture.page)
            assertTrue(1 in fixture.presented)
            assertTrue(1 in fixture.reports)
            fixture.verticalTap()
            fixture.frames(40)
            assertEquals(2, fixture.page)
            fixture.key(forward = true, rtl = false, vertical = true)
            fixture.frames(40)
            assertEquals(3, fixture.page)
            assertTrue(3 in fixture.reports)
            fixture.key(forward = false, rtl = false, vertical = true)
            fixture.frames(40)
            assertEquals(2, fixture.page)
        }
    }

    @ParameterizedTest
    @CsvSource("false", "true")
    fun `settled feedback resumes after a blocked page becomes reportable without moving`(dual: Boolean) = runTest {
        val mode = if (dual) ReaderPresentationMode.DUAL_PAGED else ReaderPresentationMode.SINGLE_PAGED
        val presentation = DesktopReaderPresentationRegistry.require(mode).present(
            desktopReaderPresentationRequest(
                chapter = readerChapterSession(pageCount = 7),
                direction = ReaderDirection.LTR,
            )
                .let { if (dual) it.withSharedOwner() else it },
        )
        var reportable by mutableStateOf(false)
        var reports = 0
        val scene = ImageComposeScene(400, 400, coroutineContext = coroutineContext) {}
        try {
            scene.setContent {
                if (dual) {
                    DualPageSettledVisiblePageReporter(presentation, false, { 1 }, { reportable }) { reports++ }
                } else {
                    SinglePageSettledVisiblePageReporter(presentation, false, { 1 }, { reportable }) { reports++ }
                }
            }
            repeat(6) {
                scene.render().close()
                runCurrent()
            }
            assertEquals(0, reports)
            reportable = true
            repeat(6) {
                scene.render().close()
                runCurrent()
            }
            assertEquals(1, reports, "Releasing the pending-target gate must publish the already settled page")
        } finally {
            scene.close()
        }
    }

    @ParameterizedTest
    @CsvSource("false,false", "false,true", "true,false", "true,true")
    fun `external page requests animate just like taps`(dual: Boolean, rtl: Boolean) = runTest {
        Fixture(this, dual, rtl).use { fixture ->
            repeat(40) {
                fixture.frame()
                runCurrent()
            }
            fixture.page = if (dual) 3 else 1
            var sawTransition = false
            repeat(40) {
                val colors = fixture.frame()
                sawTransition = sawTransition || fixture.bothPageColorsDrawn
                runCurrent()
            }
            assertTrue(sawTransition, "An animated turn must draw both departing and arriving pages in a frame")
        }
    }

    @ParameterizedTest
    @CsvSource("false,false", "false,true", "true,false", "true,true")
    fun `adjacent pages are decoded before an instant turn`(dual: Boolean, rtl: Boolean) = runTest {
        Fixture(this, dual, rtl).use { fixture ->
            repeat(40) {
                fixture.frame()
                runCurrent()
            }
            val nextPage = if (dual) 3 else 1
            assertTrue(nextPage in fixture.decoded, "Next viewport must already hold a decoded image")
        }
    }

    @ParameterizedTest
    @CsvSource(
        "false,false,request", "false,true,request", "true,false,request", "true,true,request",
        "false,false,tap", "false,true,tap", "true,false,tap", "true,true,tap",
        "false,false,key", "false,true,key", "true,false,key", "true,true,key",
        "false,false,wheel", "false,true,wheel", "true,false,wheel", "true,true,wheel",
    )
    fun `live animation preference controls taps and external requests without blank instant frames`(
        dual: Boolean,
        rtl: Boolean,
        input: String,
    ) = runTest {
        Fixture(this, dual, rtl).use { fixture ->
            repeat(40) {
                fixture.frame()
                runCurrent()
            }
            for (animated in listOf(false, true, false)) {
                fixture.preferences.pageTurnAnimation.set(animated)
                repeat(6) {
                    fixture.frame()
                    runCurrent()
                }
                if (!animated && !dual && !rtl && input == "request") {
                    fixture.writeFrame("reader-page-turn-before.png")
                }
                val forward = fixture.page < (if (dual) 3 else 1)
                val target = if (forward) {
                    (if (dual) 3 else 1)
                } else {
                    if (dual && input != "request") {
                        2
                    } else if (dual) {
                        1
                    } else {
                        0
                    }
                }
                if (dual && !forward && input != "request") {
                    assertEquals(3, fixture.page)
                    assertTrue(
                        setOf(3, 4).all {
                            it in fixture.presented
                        },
                        "Reverse source target is based on the pair actually drawn",
                    )
                }
                when (input) {
                    "tap" -> fixture.tap(forward, rtl)
                    "key" -> fixture.key(forward, rtl)
                    "wheel" -> fixture.wheel(forward)
                    else -> fixture.page = target
                }
                var sawTransition = false
                repeat(40) {
                    val colors = fixture.frame()
                    sawTransition = sawTransition || fixture.bothPageColorsDrawn
                    if (!animated) {
                        assertTrue(
                            colors.all {
                                it == RED || it == GREEN
                            },
                            "Instant frame exposed background: $colors ${fixture.diagnostic()}",
                        )
                    }
                    runCurrent()
                }
                if (!animated && !dual && !rtl && input == "request") {
                    fixture.writeFrame("reader-page-turn-after.png")
                }
                assertEquals(animated, sawTransition, "Animation preference must control the mounted production reader")
                assertEquals(target, fixture.page)
                assertEquals(setOf(if (forward) GREEN else RED), fixture.frame())
            }
        }
    }

    @ParameterizedTest
    @CsvSource("false,false", "false,true", "true,false", "true,true")
    fun `latest rapid page request wins over settled page feedback`(dual: Boolean, rtl: Boolean) = runTest {
        Fixture(this, dual, rtl).use { fixture ->
            repeat(40) {
                fixture.frame()
                runCurrent()
            }
            fixture.page = if (dual) 3 else 1
            repeat(3) {
                fixture.frame()
                runCurrent()
            }
            fixture.page = if (dual) 5 else 3
            repeat(80) {
                fixture.frame()
                runCurrent()
            }

            assertEquals(if (dual) 5 else 3, fixture.page)
            assertEquals(setOf(GREEN), fixture.frame())
        }
    }

    @ParameterizedTest
    @CsvSource("false", "true")
    fun `user turn during external animation clears stale programmatic feedback`(rtl: Boolean) = runTest {
        repeat(12) { trial ->
            Fixture(this, dual = false, rtl).use { fixture ->
                repeat(40) {
                    fixture.frame()
                    runCurrent()
                }
                fixture.page = 1
                repeat(40) {
                    fixture.frame()
                    runCurrent()
                }
                fixture.page = 3
                repeat(3) {
                    fixture.frame()
                    runCurrent()
                }
                val beforeTap = fixture.page
                fixture.tap(forward = false, rtl = rtl)
                repeat(80) {
                    fixture.frame()
                    runCurrent()
                }

                assertEquals(0, fixture.page, "RTL=$rtl trial=$trial beforeTap=$beforeTap")
                assertEquals(setOf(RED), fixture.frame())
            }
        }
    }

    @ParameterizedTest
    @CsvSource("false,false", "false,true", "true,false", "true,true")
    fun `tap across animation frames still turns from the settled page`(dual: Boolean, rtl: Boolean) = runTest {
        Fixture(this, dual, rtl).use { fixture ->
            repeat(40) {
                fixture.frame()
                runCurrent()
            }
            fixture.page = 1
            repeat(40) {
                fixture.frame()
                runCurrent()
            }
            fixture.page = 3
            repeat(3) {
                fixture.frame()
                runCurrent()
            }
            if (dual) {
                assertEquals(3, fixture.page)
                assertTrue(setOf(1, 2).all { it in fixture.presented })
                assertTrue(
                    3 !in fixture.presented,
                    "The latest source request is still unpainted when the reverse press starts",
                )
            }
            fixture.press(forward = false, rtl = rtl)
            repeat(3) {
                fixture.frame()
                runCurrent()
            }
            fixture.release(forward = false, rtl = rtl)
            repeat(80) {
                fixture.frame()
                runCurrent()
            }

            assertEquals(
                if (dual) 2 else 0,
                fixture.page,
                "An adjacent turn follows the latest logical source target during animation",
            )
            assertEquals(setOf(RED), fixture.frame())
        }
    }

    @ParameterizedTest
    @CsvSource("false,false", "false,true", "true,false", "true,true")
    fun `rapid taps advance from the latest user turn target`(dual: Boolean, rtl: Boolean) = runTest {
        Fixture(this, dual, rtl).use { fixture ->
            repeat(40) {
                fixture.frame()
                runCurrent()
            }
            fixture.tap(forward = true, rtl = rtl)
            repeat(3) {
                fixture.frame()
                runCurrent()
            }
            if (dual) {
                assertEquals(3, fixture.page)
                assertTrue(
                    4 !in fixture.presented,
                    "The first group turn has not drawn its loading partner",
                )
            }
            fixture.tap(forward = true, rtl = rtl)
            repeat(80) {
                fixture.frame()
                runCurrent()
            }

            assertEquals(
                if (dual) 5 else 2,
                fixture.page,
                "Each turn advances beyond the whole current group even while its partner is loading",
            )
            assertEquals(setOf(GREEN), fixture.frame())
        }
    }

    @ParameterizedTest
    @CsvSource("false,false", "false,true", "true,false", "true,true")
    fun `rapid requests keep the latest viewport when animation is disabled mid flight`(
        dual: Boolean,
        rtl: Boolean,
    ) = runTest {
        Fixture(this, dual, rtl).use { fixture ->
            fixture.frames(40)
            val latestTarget = fixture.page
            val expectedSources = fixture.sourcesForPage(latestTarget)
            fixture.page = if (dual) 3 else 1
            fixture.awaitMixedFrame()

            fixture.preferences.pageTurnAnimation.set(false)
            fixture.page = if (dual) 5 else 3
            assertEquals(if (dual) 5 else 3, fixture.page, "The superseding request must reach production state")
            fixture.frame()
            runCurrent()
            fixture.page = latestTarget
            assertEquals(latestTarget, fixture.page, "The latest request must reach production state")
            fixture.frames(80)

            repeat(20) {
                assertEquals(setOf(RED), fixture.frame(), "An old animation must not replace the latest pixels")
                runCurrent()
                assertEquals(latestTarget, fixture.page)
                assertEquals(expectedSources, fixture.visibleSources())
            }
        }
    }

    @ParameterizedTest
    @CsvSource("false,false", "false,true", "true,false", "true,true")
    fun `animation toggle preserves a tap destination already in flight`(dual: Boolean, rtl: Boolean) = runTest {
        Fixture(this, dual, rtl).use { fixture ->
            fixture.frames(40)
            val expectedSources = fixture.nextSources()
            fixture.tap(forward = true, rtl = rtl)
            fixture.awaitMixedFrame()
            val requestedPage = fixture.page
            assertTrue(requestedPage in expectedSources, "The real tap must request the next shared unit")

            fixture.preferences.pageTurnAnimation.set(false)
            fixture.frames(80)

            repeat(20) {
                assertEquals(setOf(GREEN), fixture.frame(), "Disabling animation must finish the requested turn")
                runCurrent()
                assertEquals(requestedPage, fixture.page)
                assertEquals(expectedSources, fixture.visibleSources())
            }
        }
    }

    @ParameterizedTest
    @CsvSource("false", "true")
    fun `matching preference changes retain the mounted pixels and do not repeat reading`(rtl: Boolean) = runTest {
        Fixture(this, dual = true, rtl, distinctPages = true).use { fixture ->
            fixture.frames(50)
            fixture.page = 3
            fixture.frames(80)
            val before = fixture.currentState()
            val pixels = fixture.frame()
            assertEquals(setOf(GREEN, CYAN), pixels)
            val pixelLine = fixture.pixelLine
            val drawn = fixture.drawnSources()
            assertEquals(setOf(3, 4), drawn)
            val reports = fixture.reports.toList()
            for (enabled in listOf(true, false, true)) {
                fixture.matching(enabled)
                repeat(40) {
                    assertEquals(
                        pixels,
                        fixture.frame(),
                        "Matching preferences must not blank or replace displayed pixels",
                    )
                    assertEquals(pixelLine, fixture.pixelLine, "Matching preferences must retain fitted image geometry")
                    runCurrent()
                }
                assertEquals(before.currentPage, fixture.page)
                // visiblePageIds is a settlement cache, which a preference may clear.
                // Check the actual mounted draw receipts instead of demanding its old value.
                assertEquals(drawn, fixture.drawnSources())
                assertEquals(before.dualPageLocation, fixture.currentState().dualPageLocation)
                assertEquals(reports, fixture.reports, "A layout preference change is not another reading action")
            }
        }
    }

    private class Fixture(
        val scope: TestScope,
        val dual: Boolean,
        rtl: Boolean,
        distinctPages: Boolean = false,
        vertical: Boolean = false,
        mountUnfocusedViewport: Boolean = false,
    ) : AutoCloseable {
        private val root = Preferences.userRoot().node("/mihon/page-turn-test/${System.nanoTime()}")
        private val store = DesktopPreferenceStore(root.node("store"))
        val preferences = DesktopAppPreferences(store, root.node("app"))
        private val readerPreferences = ReaderPreferences(store, root.node("reader")).apply {
            readingMode = if (rtl) ReadingMode.RTL else ReadingMode.LTR
            autoSplitPages = false
            isAutoSpreadMatching = false
        }
        val reports = mutableListOf<Int>()
        private val model = ReaderScreenModel(
            prefs = readerPreferences,
            mangaViewerFlags = if (vertical) 3L else 0L,
            dualPageOverride = dual,
            initialSessionState = desktopReaderSessionState(pageCount = 7, initialPage = if (dual) 1 else 0),
            onViewportSettled = { _, active -> reports += active.sourcePageIndex },
        )
        fun currentState() = model.state.value
        fun hasVerticalPager(): Boolean {
            fun flatten(
                node: androidx.compose.ui.semantics.SemanticsNode,
            ): List<androidx.compose.ui.semantics.SemanticsNode> =
                listOf(node) + node.children.flatMap(::flatten)
            return scene.semanticsOwners.flatMap { flatten(it.rootSemanticsNode) }.any {
                it.config.contains(androidx.compose.ui.semantics.SemanticsProperties.VerticalScrollAxisRange)
            }
        }
        fun horizontalPagerOffset(): Float {
            val key = androidx.compose.ui.semantics.SemanticsProperties.HorizontalScrollAxisRange
            fun find(node: androidx.compose.ui.semantics.SemanticsNode): Float? =
                if (node.config.contains(key)) node.config[key].value() else node.children.firstNotNullOfOrNull(::find)

            return requireNotNull(scene.semanticsOwners.firstNotNullOfOrNull { find(it.rootSemanticsNode) })
        }
        fun matching(enabled: Boolean) = model.setAutoSpreadMatching(enabled, readerPreferences)
        var page: Int
            get() = model.state.value.currentPage
            set(value) {
                model.goToPage(value)
            }
        val decoded = CopyOnWriteArraySet<Int>()
        val presented = CopyOnWriteArraySet<Int>()
        var bothPageColorsDrawn = false
            private set
        var pixelLine: List<Int> = emptyList()
            private set
        fun drawnSources(): Set<Int> {
            fun flatten(
                node: androidx.compose.ui.semantics.SemanticsNode,
            ): List<androidx.compose.ui.semantics.SemanticsNode> =
                listOf(node) + node.children.flatMap(::flatten)
            val native = scene.semanticsOwners.flatMap { flatten(it.rootSemanticsNode) }
                .first { it.config.contains(ReaderPagerNativePresentationKey) }.config[ReaderPagerNativePresentationKey]

            @Suppress("UNCHECKED_CAST")
            val slots = ReaderPagerNativePresentation::class.java.getDeclaredField("rendered")
                .apply { isAccessible = true }.get(native) as Set<mihon.desktop.ui.reader.presentation.DisplaySlotId>
            return slots.mapNotNull { it.pageId?.sourcePageIndex }.toSet()
        }
        fun visibleSources(): Set<Int> = model.state.value.visiblePageIds.map { it.sourcePageIndex }.toSet()
        fun sourcesForPage(page: Int): Set<Int> = if (dual) {
            model.state.value.dualPageUnits.single { unit -> unit.pageIds.any { it.sourcePageIndex == page } }
                .pageIds.map { it.sourcePageIndex }.toSet()
        } else {
            setOf(page)
        }
        fun nextSources(): Set<Int> = if (dual) {
            val units = model.state.value.dualPageUnits
            val current = units.indexOfFirst { unit -> unit.pageIds.any { it.sourcePageIndex == page } }
            units[current + 1].pageIds.map { it.sourcePageIndex }.toSet()
        } else {
            setOf(page + 1)
        }
        fun frames(count: Int) = repeat(count) {
            frame()
            scope.runCurrent()
        }
        fun awaitMixedFrame() {
            repeat(40) {
                frame()
                scope.runCurrent()
                if (bothPageColorsDrawn) return
            }
            assertTrue(bothPageColorsDrawn, "The interruption requires a real mixed animation frame: ${diagnostic()}")
        }
        private val reporter = ReaderIoReporter(ReaderIoProbe.None, ReaderMonotonicClock { 0L })
        private val content = DesktopReaderPageContentOwner(scope, { byteArrayOf(1) }, reporter)
        private val pipeline = DesktopReaderPageImagePipeline(
            scope,
            content,
            reporter,
            decoder = DesktopReaderPageImageDecoder { _, key ->
                decoded += key.pageIndex
                val bitmap = Bitmap().apply { allocN32Pixels(32, 48) }
                Canvas(bitmap).use { canvas ->
                    val color = if (distinctPages) {
                        when (key.pageIndex) {
                            3 -> GREEN
                            4 -> CYAN // Distinguishes the partner from other decoded pages.
                            else -> RED
                        }
                    } else {
                        if (key.pageIndex < (if (dual) 3 else 1)) RED else GREEN
                    }
                    canvas.clear(color)
                }
                DesktopReaderImageAsset(
                    bitmap.asComposeImageBitmap(),
                    32,
                    48,
                    6144L,
                    false,
                    disposer = bitmap::close,
                )
            },
        )
        private val owner =
            DesktopReaderPresentationImageOwner(
                scope,
                pipeline,
                ReaderPageIoObserver(reporter) { page, _ ->
                    presented +=
                        page.sourcePageIndex
                },
            )
        private val scene = ImageComposeScene(400, 400, coroutineContext = scope.coroutineContext) {}
        private var time = 0L
        init {
            owner.beginGeneration(1L)
            // ReaderContent consumes the shared facts; the runtime factory's encoded/header
            // collector is outside this focused color-frame fixture.
            model.state.value.session.activeChapter.pages.forEach { page ->
                assertTrue(
                    model.acceptDualFact(
                        requireNotNull(model.captureDualFact(page.id)),
                        mihon.domain.reader.ReaderPageFact.dimensions(32, 48),
                    ),
                )
            }
            val dependencies = mockk<DesktopUiDependencies> { every { appPreferences } returns preferences }
            if (mountUnfocusedViewport) {
                preferences.acknowledgedTutorials.set(setOf(DesktopTutorial.READER_ADJUST_SPREAD.id))
            }
            val windowInfo = object : WindowInfo {
                override val isWindowFocused = false
            }
            val focusRequester = FocusRequester()
            val navigator = mockk<Navigator>(relaxed = true)
            scene.setContent {
                CompositionLocalProvider(LocalDesktopUiDependencies provides dependencies) {
                    val state by model.state.collectAsState()
                    if (mountUnfocusedViewport) {
                        CompositionLocalProvider(LocalWindowInfo provides windowInfo) {
                            ReaderViewport(
                                state, model, navigator, focusRequester, scope, "", "", owner, null, {}, {},
                            )
                        }
                    } else {
                        ReaderContent(
                            state = state, model = model, contextMenuScope = scope,
                            mangaTitle = "", chapterTitle = "", presentationImageOwner = owner,
                            readerNav = null, onPrevChapter = {}, onNextChapter = {},
                        )
                    }
                }
            }
        }
        fun horizontalWheel() {
            val wheel = MouseWheelEvent(
                java.awt.Canvas(), MouseWheelEvent.MOUSE_WHEEL, 0L, InputEvent.SHIFT_DOWN_MASK, 200, 200, 0, false,
                MouseWheelEvent.WHEEL_UNIT_SCROLL, 3, 1,
            )
            scene.sendPointerEvent(
                PointerEventType.Scroll,
                Offset(200f, 200f),
                scrollDelta = Offset(1f, 0f),
                nativeEvent = wheel,
            )
        }
        fun tap(forward: Boolean, rtl: Boolean) {
            press(forward, rtl)
            release(forward, rtl)
        }
        fun verticalTap() {
            val position = Offset(200f, 380f)
            scene.sendPointerEvent(PointerEventType.Press, position, button = PointerButton.Primary)
            scene.sendPointerEvent(PointerEventType.Release, position, button = PointerButton.Primary)
        }
        fun press(forward: Boolean, rtl: Boolean) {
            val position = Offset(if (forward != rtl) 380f else 20f, 200f)
            scene.sendPointerEvent(PointerEventType.Press, position, button = PointerButton.Primary)
        }
        fun release(forward: Boolean, rtl: Boolean) {
            val position = Offset(if (forward != rtl) 380f else 20f, 200f)
            scene.sendPointerEvent(PointerEventType.Release, position, button = PointerButton.Primary)
        }
        fun wheel(forward: Boolean) {
            val event = java.awt.event.MouseWheelEvent(
                java.awt.Canvas(), java.awt.event.MouseEvent.MOUSE_WHEEL, 0L, 0, 200, 200, 0, false,
                java.awt.event.MouseWheelEvent.WHEEL_UNIT_SCROLL, 1, if (forward) 1 else -1,
            )
            assertTrue(handleReaderWheelEvent(event, model.state.value, model, {}, {}))
        }
        fun key(forward: Boolean, rtl: Boolean, vertical: Boolean = false) {
            val key = if (vertical) {
                if (forward) {
                    androidx.compose.ui.input.key.Key.DirectionDown
                } else {
                    androidx.compose.ui.input.key.Key.DirectionUp
                }
            } else if (forward !=
                rtl
            ) {
                androidx.compose.ui.input.key.Key.DirectionRight
            } else {
                androidx.compose.ui.input.key.Key.DirectionLeft
            }
            val events = Class.forName("androidx.compose.ui.input.key.KeyEvent_desktopKt")
            val type = Class.forName(
                "androidx.compose.ui.input.key.KeyEventType",
            ).getMethod("access\$getKeyDown\$cp").invoke(null)
            val factory = events.declaredMethods.single {
                it.name.startsWith("KeyEvent-") &&
                    !it.name.endsWith("\$default")
            }
            val native = factory.invoke(null, key.keyCode, type, 0, false, false, false, false, null)
            assertTrue(
                handleReaderKeyEvent(
                    androidx.compose.ui.input.key.KeyEvent(
                        native,
                    ),
                    model.state.value,
                    model,
                    mockk(),
                    null,
                    {
                    },
                    {},
                ),
            )
        }
        fun frame(): Set<Int> {
            time += 16_000_000L
            val bitmap = renderBitmap()
            return try {
                val wholeViewport = (10 until 400 step 10).map { bitmap.getColor(it, 200) }.toSet()
                pixelLine = (0 until 400 step 4).map { bitmap.getColor(it, 200) }
                bothPageColorsDrawn = RED in wholeViewport && GREEN in wholeViewport
                // Sample inside the fitted portrait content, excluding legitimate outer bars.
                // This still includes both physical dual slots and catches an undrawn viewport.
                (100 until 301 step 10).map { bitmap.getColor(it, 200) }.toSet()
            } finally {
                bitmap.close()
            }
        }
        fun diagnostic(): String {
            fun flatten(
                node: androidx.compose.ui.semantics.SemanticsNode,
            ): List<androidx.compose.ui.semantics.SemanticsNode> =
                listOf(node) + node.children.flatMap(::flatten)
            val nodes = scene.semanticsOwners.flatMap { flatten(it.rootSemanticsNode) }
            val native = nodes.firstOrNull {
                it.config.contains(ReaderPagerNativePresentationKey)
            }?.config?.get(ReaderPagerNativePresentationKey)
            val positions = nodes.filter { it.config.contains(ReaderDisplayUnitIdKey) }.map { node ->
                node.config[ReaderDisplayUnitIdKey].slots.mapNotNull { it.pageId?.sourcePageIndex } to
                    node.boundsInRoot.left
            }
            val scroll = nodes.filter {
                it.config.contains(androidx.compose.ui.semantics.SemanticsProperties.HorizontalScrollAxisRange)
            }.map { it.config[androidx.compose.ui.semantics.SemanticsProperties.HorizontalScrollAxisRange].value() }

            @Suppress("UNCHECKED_CAST")
            val holders = DesktopReaderPresentationImageOwner::class.java.getDeclaredField("holders")
                .apply {
                    isAccessible = true
                }.get(owner) as Set<mihon.desktop.reader.DesktopReaderPresentationImageHolder>
            val imageStates = holders.map { it.identity.pageId.sourcePageIndex to it.state.value::class.simpleName }
            return "page=$page animation=${preferences.pageTurnAnimation.get()} positions=$positions " +
                "scroll=$scroll decoded=$decoded presented=$presented images=$imageStates native=${native?.describe()}"
        }
        fun writeFrame(path: String) {
            val bitmap = renderBitmap()
            try {
                val data = SkiaImage.makeFromBitmap(bitmap).use { image ->
                    image.encodeToData(EncodedImageFormat.PNG)
                } ?: error("Failed to encode reader frame")
                val outputDirectory = System.getenv("MIHON_READER_SAMPLE_DIR")
                    ?.takeIf(String::isNotBlank)
                    ?.let(::File)
                    ?: File(".gradle-coordinator")
                outputDirectory.resolve(path).apply { parentFile?.mkdirs() }.writeBytes(data.bytes)
            } finally {
                bitmap.close()
            }
        }
        private fun renderBitmap(): Bitmap {
            time += 16_000_000L
            return scene.render(time).toComposeImageBitmap().asSkiaBitmap()
        }
        override fun close() {
            scene.close()
            owner.close()
            pipeline.close()
            content.close()
            model.onDispose()
            root.removeNode()
        }
    }
    private companion object {
        const val RED = -65536
        const val GREEN = -16711936
        const val CYAN = -16711681
    }
}
