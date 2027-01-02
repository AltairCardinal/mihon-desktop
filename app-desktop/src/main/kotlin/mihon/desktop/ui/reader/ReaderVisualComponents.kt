package mihon.desktop.ui.reader

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.Button
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import mihon.desktop.reader.DesktopReaderChapterContext
import mihon.desktop.reader.DesktopReaderPresentationImageOwner
import mihon.desktop.reader.ReaderColorFilter
import mihon.desktop.reader.ScaleType
import mihon.desktop.reader.ZoomState
import mihon.desktop.ui.reader.presentation.DesktopReaderPresentationRegistry
import mihon.desktop.ui.reader.presentation.DisplayUnitId
import mihon.desktop.ui.reader.presentation.ReaderPresentationMode
import mihon.desktop.ui.reader.presentation.VisiblePageSet
import mihon.desktop.ui.reader.presentation.WebtoonScrollAnchor
import mihon.desktop.ui.reader.presentation.WebtoonViewportUpdate
import mihon.desktop.ui.reader.presentation.desktopReaderPresentationRequest
import mihon.desktop.ui.source.desktopSourceErrorMessage
import mihon.domain.error.AppError
import mihon.domain.reader.ReaderChapterState
import mihon.domain.reader.ReaderChapterTransitionModel
import mihon.domain.reader.ReaderDirection
import mihon.domain.reader.ReaderTransitionDirection
import mihon.domain.reader.session.ReaderChapterSession
import mihon.domain.reader.session.ReaderPageId
import mihon.domain.reader.session.ReaderPageSession
import tachiyomi.i18n.MR
import java.util.Locale

internal val LocalReaderChapterTransitionContext = staticCompositionLocalOf<DesktopReaderChapterContext?> { null }
internal val LocalReaderChapterTransitionContentColor = staticCompositionLocalOf { Color.Unspecified }

@Composable
internal fun ColorFilterOverlay(colorFilter: ReaderColorFilter) {
    if (!colorFilter.isEffective) return
    val overlayColor = if (colorFilter.tintEnabled && colorFilter.alpha > 0) {
        Color(
            red = colorFilter.r / 255f,
            green = colorFilter.g / 255f,
            blue = colorFilter.b / 255f,
            alpha =
            colorFilter.alpha / 255f,
        )
    } else {
        Color.Transparent
    }
    val brightnessColor = when {
        colorFilter.brightnessEnabled && colorFilter.brightness > 0f -> Color.White.copy(alpha = colorFilter.brightness)
        colorFilter.brightnessEnabled && colorFilter.brightness < 0f -> Color.Black.copy(
            alpha = -colorFilter.brightness,
        )
        else -> Color.Transparent
    }
    if (overlayColor != Color.Transparent) Box(Modifier.fillMaxSize().background(overlayColor))
    if (brightnessColor != Color.Transparent) Box(Modifier.fillMaxSize().background(brightnessColor))
}

internal fun Modifier.readerColorTransform(colorFilter: ReaderColorFilter): Modifier {
    val matrix = readerColorMatrix(colorFilter) ?: return this
    return drawWithContent {
        val paint = Paint().apply { this.colorFilter = ColorFilter.colorMatrix(matrix) }
        drawContext.canvas.saveLayer(Rect(0f, 0f, size.width, size.height), paint)
        drawContent()
        drawContext.canvas.restore()
    }
}

internal fun readerColorMatrix(colorFilter: ReaderColorFilter): ColorMatrix? {
    if (!colorFilter.grayscaleEnabled && !colorFilter.invertEnabled) return null
    val matrix = ColorMatrix()
    if (colorFilter.grayscaleEnabled) matrix.setToSaturation(0f)
    if (colorFilter.invertEnabled) {
        matrix *= ColorMatrix(
            floatArrayOf(
                -1f, 0f, 0f, 0f, 255f,
                0f, -1f, 0f, 0f, 255f,
                0f, 0f, -1f, 0f, 255f,
                0f, 0f, 0f, 1f, 0f,
            ),
        )
    }
    return matrix
}

@Composable
internal fun ZoomablePagerViewer(
    chapter: ReaderChapterSession,
    currentPage: Int,
    currentDisplayUnitId: DisplayUnitId? = null,
    isRtl: Boolean,
    isDualPage: Boolean,
    isVertical: Boolean = false,
    autoSplitPages: Boolean = false,
    cropBorders: Boolean = false,
    contextMenuScope: CoroutineScope? = null,
    mangaTitle: String = "",
    chapterTitle: String = "",
    zoomState: ZoomState,
    dualPageUnits: List<mihon.domain.reader.ReaderDualPageUnit>? = null,
    dualPageFrames: List<mihon.domain.reader.ReaderDualPagePresentationFrame>? = null,
    dualPageTargetFrameId: mihon.domain.reader.ReaderDualPageFrameId? = null,
    pagerPresentationBinding: ReaderPagerPresentationBinding? = null,
    splitPageIndices: Set<Int> = emptySet(),
    presentationImageOwner: DesktopReaderPresentationImageOwner,
    scaleType: ScaleType = ScaleType.FIT_SCREEN,
    navigationMode: NavigationMode = NavigationMode.RightAndLeft,
    onPageChange: (Int) -> Unit,
    onZoomChange: (ZoomState) -> Unit,
    onRetryPage: ((ReaderPageId) -> Unit)? = null,
    onSingleVisiblePagesChanged: ((VisiblePageSet) -> Unit)? = null,
    onDualVisiblePagesChanged: ((VisiblePageSet) -> Unit)? = null,
    onSpreadDetected: ((Int) -> Unit)? = null,
    onTapCenter: (() -> Unit)? = null,
    onPrevChapter: (() -> Unit)? = null,
    onNextChapter: (() -> Unit)? = null,
    hasPreviousChapter: Boolean = true,
    hasNextChapter: Boolean = true,
    pageTurnAnimation: Boolean = true,
    allowAdjacentViewport: Boolean = true,
    startupSingleViewport: Boolean = false,
    onStartupInputActiveChanged: (Boolean) -> Unit = {},
) {
    val viewportOptions = LocalReaderViewportOptions.current
    if (chapter.pages.isEmpty()) return
    val startupTarget = remember(presentationImageOwner, chapter.generation) {
        chapter.pages[currentPage.coerceIn(chapter.pages.indices)].id
    }
    var startupRetired by remember(presentationImageOwner, chapter.generation) { mutableStateOf(false) }
    var startupGestureActive by remember(presentationImageOwner, chapter.generation) { mutableStateOf(false) }
    val useStartup = (startupSingleViewport || startupGestureActive) &&
        !startupRetired && !isVertical && !isDualPage && !autoSplitPages &&
        chapter.pages[currentPage.coerceIn(chapter.pages.indices)].id == startupTarget &&
        currentDisplayUnitId?.slots?.none { it.transitionDirection != null } != false
    SideEffect {
        // A user move or mode switch hands control to the pager even before the first image is ready.
        if (!useStartup) startupRetired = true
    }
    if (useStartup) {
        StartupSinglePageViewport(
            page = chapter.pages[currentPage.coerceIn(chapter.pages.indices)],
            generation = chapter.generation,
            pagerPresentationBinding = pagerPresentationBinding,
            presentationImageOwner = presentationImageOwner,
            zoomState = zoomState,
            onZoomChange = onZoomChange,
            cropBorders = cropBorders,
            contextMenuScope = contextMenuScope,
            mangaTitle = mangaTitle,
            chapterTitle = chapterTitle,
            scaleType = scaleType,
            navigationMode = navigationMode,
            isRtl = isRtl,
            onRetryPage = { onRetryPage?.invoke(it) },
            onInputActiveChanged = {
                startupGestureActive = it
                onStartupInputActiveChanged(it)
            },
            onTapCenter = onTapCenter,
            onTapPrevious = { if (currentPage > 0) onPageChange(currentPage - 1) else onPrevChapter?.invoke() },
            onTapNext = {
                if (currentPage <
                    chapter.pages.lastIndex
                ) {
                    onPageChange(currentPage + 1)
                } else {
                    onNextChapter?.invoke()
                }
            },
            onVisiblePagesChanged = { visible ->
                onSingleVisiblePagesChanged?.invoke(visible)
                    ?: visible.activePageId?.let { onPageChange(it.sourcePageIndex) }
            },
        )
        return
    }
    val direction = if (isRtl) ReaderDirection.RTL else ReaderDirection.LTR
    if (isDualPage) {
        val request = remember(
            chapter,
            direction,
            hasPreviousChapter,
            hasNextChapter,
            splitPageIndices,
            viewportOptions,
            autoSplitPages,
            dualPageUnits,
            dualPageFrames,
            dualPageTargetFrameId,
            currentPage,
        ) {
            desktopReaderPresentationRequest(
                chapter = chapter,
                direction = direction,
                hasPreviousChapter = hasPreviousChapter,
                hasNextChapter = hasNextChapter,
                spreadPageIndices = splitPageIndices,
                splitWidePages = autoSplitPages,
                invertSplitPages = viewportOptions.singlePage && viewportOptions.display.splitInvert,
                alwaysShowChapterTransition = viewportOptions.display.alwaysShowChapterTransition,
            ).copy(
                dualPageUnits = dualPageUnits,
                dualPageFrames = dualPageFrames,
                dualPageTargetFrameId = dualPageTargetFrameId,
                dualPageTargetPageId = chapter.pages.getOrNull(currentPage)?.id,
            )
        }
        val presentation = remember(request) {
            DesktopReaderPresentationRegistry
                .require(ReaderPresentationMode.DUAL_PAGED)
                .present(request)
        }
        val currentPageId = request.chapter.pages[currentPage.coerceIn(chapter.pages.indices)].id
        DualPagePagerViewer(
            pagerPresentationBinding = pagerPresentationBinding,
            pageTurnAnimation = pageTurnAnimation,
            allowAdjacentViewport = allowAdjacentViewport,
            presentation = presentation, currentPageId = currentPageId,
            currentDisplayUnitId = currentDisplayUnitId, isRtl = isRtl,
            cropBorders = cropBorders, contextMenuScope = contextMenuScope,
            mangaTitle = mangaTitle, chapterTitle = chapterTitle, zoomState = zoomState,
            presentationImageOwner = presentationImageOwner,
            scaleType = scaleType, navigationMode = navigationMode,
            onVisiblePagesChanged = { visiblePages ->
                if (onDualVisiblePagesChanged != null) {
                    onDualVisiblePagesChanged(visiblePages)
                } else {
                    visiblePages.activePageId?.let { onPageChange(it.sourcePageIndex) }
                }
            },
            onZoomChange = onZoomChange,
            onRetryPage = { pageId -> onRetryPage?.invoke(pageId) },
            onSpreadDetected = onSpreadDetected,
            onTapCenter = onTapCenter, onPrevChapter = onPrevChapter, onNextChapter = onNextChapter,
            generation = chapter.generation,
        )
    } else {
        val request = remember(
            chapter,
            direction,
            hasPreviousChapter,
            hasNextChapter,
            autoSplitPages,
            splitPageIndices,
            viewportOptions,
        ) {
            desktopReaderPresentationRequest(
                chapter = chapter,
                direction = direction,
                hasPreviousChapter = hasPreviousChapter,
                hasNextChapter = hasNextChapter,
                splitPageIndices = if (autoSplitPages) splitPageIndices else emptySet(),
                invertSplitPages = viewportOptions.singlePage && viewportOptions.display.splitInvert,
                alwaysShowChapterTransition = viewportOptions.display.alwaysShowChapterTransition,
            )
        }
        val presentation = remember(request) {
            DesktopReaderPresentationRegistry
                .require(ReaderPresentationMode.SINGLE_PAGED)
                .present(request)
        }
        val currentPageId = request.chapter.pages[currentPage.coerceIn(chapter.pages.indices)]
            .id
        SinglePagePagerViewer(
            pagerPresentationBinding = pagerPresentationBinding,
            pageTurnAnimation = pageTurnAnimation,
            allowAdjacentViewport = allowAdjacentViewport,
            presentation = presentation, currentPageId = currentPageId,
            currentDisplayUnitId = currentDisplayUnitId, isRtl = isRtl, isVertical = isVertical,
            cropBorders = cropBorders, contextMenuScope = contextMenuScope,
            mangaTitle = mangaTitle, chapterTitle = chapterTitle, zoomState = zoomState,
            presentationImageOwner = presentationImageOwner, scaleType = scaleType,
            navigationMode = navigationMode, onZoomChange = onZoomChange,
            onVisiblePagesChanged = { visiblePages ->
                if (onSingleVisiblePagesChanged != null) {
                    onSingleVisiblePagesChanged(visiblePages)
                } else {
                    visiblePages.pageIds.singleOrNull()?.let { onPageChange(it.sourcePageIndex) }
                }
            },
            onRetryPage = { pageId -> onRetryPage?.invoke(pageId) },
            onSpreadDetected = onSpreadDetected, onTapCenter = onTapCenter,
            onPrevChapter = onPrevChapter, onNextChapter = onNextChapter,
            generation = chapter.generation,
        )
    }
}

@Composable
internal fun WebtoonPresentationViewer(
    chapter: ReaderChapterSession,
    currentPage: Int,
    currentDisplayUnitId: DisplayUnitId?,
    initialAnchor: WebtoonScrollAnchor?,
    pageGaps: Boolean = false,
    autoSplitPages: Boolean = false,
    splitPageIndices: Set<Int> = emptySet(),
    cropBorders: Boolean = false,
    sidePadding: mihon.desktop.reader.WebtoonSidePadding = mihon.desktop.reader.WebtoonSidePadding.NONE,
    autoScroll: Boolean = false,
    autoScrollSpeed: WebtoonAutoScrollSpeed = WebtoonAutoScrollSpeed.Normal,
    contextMenuScope: CoroutineScope? = null,
    mangaTitle: String = "",
    chapterTitle: String = "",
    presentationImageOwner: DesktopReaderPresentationImageOwner,
    onViewportChanged: (WebtoonViewportUpdate) -> Unit,
    onRetryPage: ((ReaderPageId) -> Unit)? = null,
    onSpreadDetected: ((Int) -> Unit)? = null,
    hasPreviousChapter: Boolean = true,
    hasNextChapter: Boolean = true,
    onNextChapter: (() -> Unit)? = null,
    onTapCenter: (() -> Unit)? = null,
) {
    val viewport = LocalReaderViewportOptions.current
    if (chapter.pages.isEmpty()) return
    val request =
        remember(
            chapter,
            hasPreviousChapter,
            hasNextChapter,
            autoSplitPages,
            splitPageIndices,
            viewport.display.alwaysShowChapterTransition,
        ) {
            desktopReaderPresentationRequest(
                chapter = chapter,
                direction = ReaderDirection.RTL,
                hasPreviousChapter = hasPreviousChapter,
                hasNextChapter = hasNextChapter,
                splitPageIndices = if (autoSplitPages) splitPageIndices else emptySet(),
                alwaysShowChapterTransition = viewport.display.alwaysShowChapterTransition,
            )
        }
    val presentation = remember(request) {
        DesktopReaderPresentationRegistry
            .require(ReaderPresentationMode.WEBTOON)
            .present(request)
    }
    val currentPageId = request.chapter.pages[currentPage.coerceIn(chapter.pages.indices)].id
    WebtoonViewer(
        presentation = presentation,
        currentPageId = currentPageId,
        currentDisplayUnitId = currentDisplayUnitId,
        initialAnchor = initialAnchor,
        pageGaps = pageGaps,
        cropBorders = cropBorders,
        sidePadding = sidePadding,
        autoScroll = autoScroll,
        autoScrollSpeed = autoScrollSpeed,
        contextMenuScope = contextMenuScope,
        mangaTitle = mangaTitle,
        chapterTitle = chapterTitle,
        presentationImageOwner = presentationImageOwner,
        onViewportChanged = onViewportChanged,
        onRetryPage = { pageId -> onRetryPage?.invoke(pageId) },
        onSpreadDetected = onSpreadDetected,
        onNextChapter = onNextChapter,
        onTapCenter = onTapCenter,
        generation = chapter.generation,
    )
}

@Composable
internal fun ReaderPageLoadingContent(
    page: ReaderPageSession,
    onRetry: (ReaderPageId) -> Unit,
    showIndicator: Boolean = true,
    visible: Boolean = true,
) {
    if (!visible) {
        if (showIndicator) CircularProgressIndicator(color = Color.White)
        return
    }
    var slow by remember(page.id, page.attemptGeneration) { mutableStateOf(false) }
    LaunchedEffect(page.id, page.attemptGeneration) {
        delay(8_000)
        slow = true
    }
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        if (showIndicator) CircularProgressIndicator(color = Color.White)
        if (slow) {
            val number = MR.strings.desktop_ui_page_number.localized(Locale.getDefault(), page.id.sourcePageIndex + 1)
            Text(
                "$number · ${MR.strings.loading.localized()}",
                color = Color.White,
                modifier = Modifier.padding(top = 12.dp),
                style = MaterialTheme.typography.bodySmall,
            )
            Button(
                onClick = { onRetry(page.id) },
                modifier = Modifier.padding(top = 8.dp),
            ) {
                Text(MR.strings.action_retry.localized())
            }
        }
    }
}

@Composable
internal fun ReaderPageRetryContent(
    onRetry: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    Box(modifier = modifier, contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(MR.strings.desktop_ui_failed_to_load_pages.localized(), color = Color.White)
            if (onRetry != null) {
                Button(
                    onClick = onRetry,
                    modifier = Modifier.padding(top = 16.dp),
                ) {
                    Text(MR.strings.action_retry.localized())
                }
            }
        }
    }
}

@Composable
internal fun LoadingState() {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            CircularProgressIndicator(color = Color.White)
            Text(
                MR.strings.transition_pages_loading.localized(),
                color = Color.White,
                modifier = Modifier.padding(top = 12.dp),
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

@Composable
internal fun ErrorState(message: String, onRetry: () -> Unit, onBack: () -> Unit) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(24.dp)) {
            Text(
                MR.strings.desktop_ui_failed_to_load_pages.localized(),
                color = Color.White,
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                message,
                color = Color.White.copy(alpha = 0.7f),
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(top = 8.dp),
            )
            Button(onClick = onRetry, modifier = Modifier.padding(top = 16.dp)) {
                Text(MR.strings.action_retry.localized())
            }
            Button(onClick = onBack, modifier = Modifier.padding(top = 8.dp)) {
                Text(MR.strings.desktop_ui_go_back.localized())
            }
        }
    }
}

@Composable
internal fun ReaderChapterTransitionItem(
    direction: ReaderTransitionDirection,
    modifier: Modifier = Modifier,
) {
    val context = LocalReaderChapterTransitionContext.current
    val contentColor = LocalReaderChapterTransitionContentColor.current
        .takeUnless { it == Color.Unspecified }
        ?: MaterialTheme.colorScheme.onSurface
    val viewport = LocalReaderViewportOptions.current
    val adjacent = if (direction == ReaderTransitionDirection.NEXT) viewport.nextChapter else viewport.previousChapter
    if (adjacent != null) {
        Column(modifier.widthIn(max = 460.dp).padding(32.dp)) {
            context?.let {
                ChapterText(
                    MR.strings.transition_current.localized(),
                    it.chapterTitle,
                    it.scanlator,
                    it.isDownloaded,
                    contentColor,
                )
                Spacer(Modifier.height(24.dp))
            }
            ChapterText(
                if (direction ==
                    ReaderTransitionDirection.NEXT
                ) {
                    MR.strings.transition_next.localized()
                } else {
                    MR.strings.transition_previous.localized()
                },
                adjacent.name,
                adjacent.scanlator,
                adjacent.isDownloaded,
                contentColor,
            )
        }
        return
    }
    val message = when (direction) {
        ReaderTransitionDirection.PREVIOUS -> MR.strings.transition_no_previous.localized()
        ReaderTransitionDirection.NEXT -> MR.strings.transition_no_next.localized()
    }
    Box(
        modifier = modifier,
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = 460.dp)
                .fillMaxWidth(),
        ) {
            when (direction) {
                ReaderTransitionDirection.PREVIOUS -> {
                    NoChapterNotification(
                        text = message,
                        modifier = Modifier.align(Alignment.CenterHorizontally),
                        contentColor = contentColor,
                    )
                    context?.let {
                        Spacer(Modifier.height(24.dp))
                        ChapterText(
                            header = MR.strings.transition_current.localized(),
                            name = it.chapterTitle,
                            scanlator = it.scanlator,
                            downloaded = it.isDownloaded,
                            contentColor = contentColor,
                        )
                    }
                }

                ReaderTransitionDirection.NEXT -> {
                    context?.let {
                        ChapterText(
                            header = MR.strings.transition_finished.localized(),
                            name = it.chapterTitle,
                            scanlator = it.scanlator,
                            downloaded = it.isDownloaded,
                            contentColor = contentColor,
                        )
                        Spacer(Modifier.height(24.dp))
                    }
                    NoChapterNotification(
                        text = message,
                        modifier = Modifier.align(Alignment.CenterHorizontally),
                        contentColor = contentColor,
                    )
                }
            }
        }
    }
}

@Composable
private fun NoChapterNotification(
    text: String,
    modifier: Modifier = Modifier,
    contentColor: Color,
) {
    OutlinedCard(
        modifier = modifier,
        colors = CardDefaults.outlinedCardColors(
            containerColor = Color.Transparent,
            contentColor = contentColor,
        ),
    ) {
        androidx.compose.foundation.layout.Row(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = Icons.Outlined.Info,
                tint = MaterialTheme.colorScheme.primary,
                contentDescription = null,
            )
            Text(text, color = contentColor, style = MaterialTheme.typography.bodyMedium)
        }
    }
}

@Composable
private fun ChapterText(
    header: String,
    name: String,
    scanlator: String?,
    downloaded: Boolean,
    contentColor: Color,
) {
    Column {
        Text(
            text = header,
            modifier = Modifier.padding(bottom = 4.dp),
            color = contentColor,
            style = MaterialTheme.typography.titleMedium,
        )
        Text(
            text = buildAnnotatedString {
                if (downloaded) {
                    appendInlineContent(DOWNLOADED_ICON_ID)
                    append(' ')
                }
                append(name)
            },
            color = contentColor,
            fontSize = 20.sp,
            maxLines = 5,
            overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.titleLarge,
            inlineContent = mapOf(
                DOWNLOADED_ICON_ID to InlineTextContent(
                    Placeholder(
                        width = 22.sp,
                        height = 22.sp,
                        placeholderVerticalAlign = PlaceholderVerticalAlign.Center,
                    ),
                ) {
                    Icon(
                        imageVector = Icons.Filled.CheckCircle,
                        tint = contentColor,
                        contentDescription = MR.strings.label_downloaded.localized(),
                    )
                },
            ),
        )
        scanlator?.takeIf(String::isNotBlank)?.let {
            Text(
                text = it,
                modifier = Modifier
                    .alpha(READER_SECONDARY_ALPHA)
                    .padding(top = 2.dp),
                color = contentColor,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

private const val DOWNLOADED_ICON_ID = "downloaded"

// Keep this in lockstep with presentation-core's SECONDARY_ALPHA.
private const val READER_SECONDARY_ALPHA = 0.78f

internal data class ChapterTransitionPresentation(
    val message: String,
    val showLoading: Boolean,
    val showRetry: Boolean,
    val showClose: Boolean,
    val isBoundary: Boolean,
    val missingChapterCount: Int,
)

internal fun chapterTransitionPresentation(
    transition: ReaderChapterTransitionModel,
): ChapterTransitionPresentation {
    val target = transition.to?.name
    val isBoundary = target == null
    val state = transition.state
    val message = when {
        isBoundary -> if (transition.direction == ReaderTransitionDirection.NEXT) {
            MR.strings.transition_no_next.localized()
        } else {
            MR.strings.transition_no_previous.localized()
        }
        state is ReaderChapterState.Error -> {
            val error = state.error
            MR.strings.desktop_ui_failed_to_load_target.localized(
                Locale.getDefault(),
                target,
                desktopSourceErrorMessage(error),
            )
        }
        transition.missingChapterCount > 0 -> MR.strings.desktop_ui_missing_chapters.localized(
            Locale.getDefault(),
            target,
            transition.missingChapterCount,
        )
        else -> target
    }
    return ChapterTransitionPresentation(
        message = message,
        showLoading = state is ReaderChapterState.Loading,
        showRetry = state is ReaderChapterState.Error,
        showClose = isBoundary || state is ReaderChapterState.Error,
        isBoundary = isBoundary,
        missingChapterCount = transition.missingChapterCount,
    )
}

@Composable
internal fun EmptyState(onBack: () -> Unit) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(MR.strings.desktop_ui_no_pages_available.localized(), color = Color.White)
            Button(onClick = onBack, modifier = Modifier.padding(top = 16.dp)) {
                Text(MR.strings.desktop_ui_go_back.localized())
            }
        }
    }
}
