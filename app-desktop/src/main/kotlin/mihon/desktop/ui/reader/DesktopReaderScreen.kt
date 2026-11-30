package mihon.desktop.ui.reader

import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.FullscreenExit
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.ComposeWindow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.WindowPlacement
import cafe.adriel.voyager.core.model.rememberScreenModel
import cafe.adriel.voyager.core.screen.Screen
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.Navigator
import cafe.adriel.voyager.navigator.currentOrThrow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import mihon.desktop.LocalDesktopUiDependencies
import mihon.desktop.domain.ReaderProgressTracker
import mihon.desktop.reader.DesktopReaderChapterContext
import mihon.desktop.reader.DesktopReaderPresentationImageOwner
import mihon.desktop.reader.DesktopReaderRuntimeFactory
import mihon.desktop.reader.ReaderBackgroundTheme
import mihon.desktop.reader.ReaderChapterRef
import mihon.desktop.reader.ReaderColorFilter
import mihon.desktop.reader.ReaderKeyboardAction
import mihon.desktop.reader.ReaderNavigator
import mihon.desktop.reader.ReaderPageAction
import mihon.desktop.reader.ReaderPreferences
import mihon.desktop.reader.ReadingMode
import mihon.desktop.reader.ScaleType
import mihon.desktop.reader.VirtualPage
import mihon.desktop.reader.WebtoonSidePadding
import mihon.desktop.reader.ZoomState
import mihon.desktop.reader.buildVirtualPageList
import mihon.desktop.reader.desktopReaderRuntimeFactory
import mihon.desktop.ui.reader.presentation.DesktopReaderPresentationRegistry
import mihon.desktop.ui.reader.presentation.ReaderPresentationMode
import mihon.desktop.ui.reader.presentation.ReaderPresentationSnapshot
import mihon.desktop.ui.reader.presentation.desktopReaderPresentationRequest
import mihon.desktop.ui.reader.presentation.dualDisplayUnitIndexForSourcePage
import mihon.desktop.ui.reader.presentation.firstDualPageIndex
import mihon.desktop.ui.source.desktopSourceErrorMessage
import mihon.desktop.ui.tutorial.DesktopTutorial
import mihon.desktop.ui.tutorial.DesktopTutorialBubble
import mihon.desktop.ui.tutorial.DesktopTutorialState
import mihon.desktop.ui.tutorial.DesktopTutorialToastBubble
import mihon.domain.reader.ReaderDirection
import mihon.domain.reader.ReaderTransitionDirection
import mihon.domain.reader.session.ReaderChapterLoadState
import tachiyomi.i18n.MR

@OptIn(ExperimentalMaterial3Api::class)
data class DesktopReaderScreen(
    val chapterTitle: String,
    val mangaTitle: String = "",
    val isWebtoon: Boolean = false,
    val sourceId: Long = 0L,
    val chapterUrl: String = "",
    val chapterId: Long = 0L,
    val mangaId: Long = 0L,
    val chapterNumber: Double = 0.0,
    /** All chapters for this manga (desc order = newest first), enables prev/next navigation. */
    val chapters: List<ReaderChapterRef> = emptyList(),
    /** Index of the current chapter within [chapters]. */
    val currentChapterIndex: Int = 0,
    /** Page to open first (resume from lastPageRead). */
    val initialPage: Int = 0,
    /** Per-manga viewer flags from Manga.viewerFlags (0 = use global default). */
    val mangaViewerFlags: Long = 0L,
    /** RTL (right-to-left) pager mode. */
    val isRtl: Boolean = false,
    /** Explicit dual-page override; null resolves per-manga flags, then the global preference. */
    val isDualPage: Boolean? = null,
    val localChapterPath: String? = null,
    @Transient val progressTracker: ReaderProgressTracker? = null,
    @Transient val resumeSnapshot: tachiyomi.domain.reader.model.ReadingSyncSnapshot? = null,
    @Transient val opening: tachiyomi.domain.reader.model.ReaderOpenContext? = null,
    val downloadedOnly: Boolean = false,
    @Transient val onProductionClosed: () -> Unit = {},
) : Screen {
    // Test-only correlation; excluded from data-class equality, navigation key and serialization.
    @Transient internal var testDetailClickSequence: Long? = null

    // 章节切换发生在同一 Screen/session 内；key 只标识最初打开的 reader entry。
    override val key: String get() = "DesktopReaderScreen-$chapterId-$chapterUrl"

    @OptIn(ExperimentalComposeUiApi::class)
    @Composable
    override fun Content() {
        val navigator = LocalNavigator.currentOrThrow
        val scope = rememberCoroutineScope()
        val runtimeFactory = remember { desktopReaderRuntimeFactory() }
        val entry = rememberScreenModel {
            mihon.desktop.test.http.ReaderIoTestModeBridge.withDetailClick(testDetailClickSequence) {
                runtimeFactory.createScreenEntry(
                    initialContext = initialContext(),
                    isWebtoon = isWebtoon,
                    mangaViewerFlags = mangaViewerFlags,
                    dualPageOverride = isDualPage,
                    progressTrackerOverride = progressTracker,
                    onProductionClosed = onProductionClosed,
                    chapters = chapters,
                    opening = opening,
                    downloadedOnly = downloadedOnly,
                )
            }
        }
        ReaderFirstComposition(
            runtime = entry.runtime,
            allowStartup = !entry.hasModel,
            isWebtoon = isWebtoon,
            mangaViewerFlags = mangaViewerFlags,
            dualPageOverride = isDualPage,
            contextMenuScope = scope,
            onBack = { navigator.pop() },
            createModel = {
                val before = entry.runtime.session.state.value
                mihon.desktop.reader.ReaderStartupTrace.mark(
                    "COMPOSE_MODEL_CREATE",
                    generation = before.snapshot.generation,
                )
                entry.model().also {
                    mihon.desktop.reader.ReaderStartupTrace.mark(
                        "COMPOSE_MODEL_CREATE_END",
                        generation = it.state.value.session.generation,
                    )
                }
            },
        ) { model, earlyZoom, earlyToggleUI, earlyInputs ->
            FullContent(entry, model, navigator, scope, earlyZoom, earlyToggleUI, earlyInputs)
        }
    }

    @OptIn(ExperimentalComposeUiApi::class)
    @Composable
    private fun FullContent(
        entry: mihon.desktop.reader.DesktopReaderScreenEntry,
        model: ReaderScreenModel,
        navigator: Navigator,
        scope: kotlinx.coroutines.CoroutineScope,
        earlyZoom: ZoomState,
        earlyToggleUI: Boolean,
        earlyInputs: List<ReaderEarlyInput>,
    ) {
        remember(model) {
            model.also {
                if (earlyToggleUI) model.toggleUI()
                if (earlyZoom != ZoomState()) model.setZoomState(earlyZoom)
            }
        }
        val runtime = entry.runtime
        DisposableEffect(runtime) {
            val binding = if (progressTracker == null) {
                mihon.desktop.test.http.ProductionReaderBinding(
                    model,
                    chapters,
                    transition = { direction, nav -> requestAdjacentChapterTransition(direction, model, nav) },
                    closeReader = { navigator.pop() },
                    currentChapters = { model.state.value.chapterRefs },
                )
            } else {
                null
            }
            binding?.let(mihon.desktop.test.http.ProductionReaderTestModeBridge::install)
            onDispose { binding?.let(mihon.desktop.test.http.ProductionReaderTestModeBridge::clear) }
        }
        val state by model.state.collectAsState()
        var pairingReloadRequested by remember(state.context.mangaId, state.dualPageIdentity) {
            mutableStateOf(false)
        }
        LaunchedEffect(state.pairingLoad) {
            if (state.pairingLoad == PairingLoad.READY) pairingReloadRequested = false
        }
        var resumeNoticeDismissed by remember(state.context.chapterId) { mutableStateOf(false) }
        if (state.resumePageUnavailable && !resumeNoticeDismissed) {
            mihon.presentation.sync.SyncReadingPositionRecovery(
                onChoose = {
                    resumeNoticeDismissed = true
                    if (!model.state.value.showUI) model.toggleUI()
                },
                onDismiss = { resumeNoticeDismissed = true },
            )
        }
        val notifications = LocalDesktopUiDependencies.current.notificationService
        LaunchedEffect(state.context.chapterId, state.resumePageUnavailable) {
            if (state.resumePageUnavailable) {
                notifications.post(
                    mihon.desktop.domain.DesktopNotification(
                        MR.strings.action_resume.localized(),
                        MR.strings.sync_resume_page_unavailable.localized(),
                    ),
                )
            }
        }
        LaunchedEffect(state.context.chapterId, state.pairingNoticeSerial) {
            val message = when (state.pairingNotice) {
                PairingNotice.INVALID -> MR.strings.desktop_reader_pairing_invalid.localized()
                PairingNotice.SAVE_FAILED -> MR.strings.desktop_reader_pairing_save_failed.localized()
                PairingNotice.SESSION_ONLY -> MR.strings.desktop_reader_pairing_session_only.localized()
                null -> null
            }
            if (message != null) {
                notifications.post(
                    mihon.desktop.domain.DesktopNotification(
                        MR.strings.desktop_ui_adjust_spread.localized(),
                        message,
                    ),
                )
            }
        }
        val focusRequester = remember { FocusRequester() }
        ReaderLifecycleEffect(model)
        androidx.compose.runtime.SideEffect {
            mihon.desktop.reader.ReaderStartupTrace.mark("COMPOSE_READER_APPLY", generation = state.session.generation)
        }

        // Compute: zoom reset, focus, edge-scan, virtual pages
        ReaderSideEffects(state, model, focusRequester, preserveInitialZoom = earlyZoom != ZoomState())

        // Chapter navigation lambdas
        val skipRead = state.skipReadChapters
        val skipFiltered = state.skipFilteredChapters
        val skipDuplicate = state.skipDuplicateChapters
        val readerNav = remember(state.chapterRefs, state.context.chapterIndex, skipRead, skipFiltered, skipDuplicate) {
            state.chapterRefs.takeIf { it.isNotEmpty() }?.let {
                ReaderNavigator(
                    chapters = it,
                    currentIndex = state.context.chapterIndex.coerceIn(it.indices),
                    skipReadChapters = skipRead,
                    skipFilteredChapters = skipFiltered,
                    skipDuplicateChapters = skipDuplicate,
                )
            }
        }
        LaunchedEffect(
            runtime.session,
            state.context.chapterId,
            readerNav?.nextToRead?.id,
            state.readingMode,
            state.dualPageMode,
        ) {
            updateNextChapterPrefetch(
                model = model,
                readerNavigator = readerNav,
                readingMode = state.readingMode,
                dualPage = state.dualPageMode,
            )
        }
        val onPrevChapter: () -> Unit = {
            requestAdjacentChapterTransition(
                ReaderTransitionDirection.PREVIOUS,
                model,
                readerNav,
            )
        }
        val onNextChapter: () -> Unit = {
            requestAdjacentChapterTransition(
                ReaderTransitionDirection.NEXT,
                model,
                readerNav,
            )
        }

        val earlyInputIdentity = remember(model) { state.session.generation to state.context.chapterId }
        val consumedEarlyInputs = remember(model) { mutableSetOf<Int>() }
        LaunchedEffect(
            model,
            state.session.generation,
            state.context.chapterId,
            state.session.activeChapter.loadState,
        ) {
            earlyInputs.forEachIndexed { index, input ->
                if (index in consumedEarlyInputs) return@forEachIndexed
                val current = model.state.value
                if (earlyInputIdentity != (current.session.generation to current.context.chapterId)) {
                    consumedEarlyInputs += index
                    return@forEachIndexed
                }
                var deferred = false
                val deferNavigation: (() -> Unit)? =
                    if (current.session.activeChapter.loadState !is ReaderChapterLoadState.Loaded) {
                        { deferred = true }
                    } else {
                        null
                    }
                when (input) {
                    is ReaderEarlyInput.Keyboard -> handleReaderKeyEvent(
                        input.event,
                        model.state.value,
                        model,
                        navigator,
                        readerNav,
                        onPrevChapter,
                        onNextChapter,
                        deferPageNavigation = deferNavigation,
                    )
                    is ReaderEarlyInput.PageTurn -> {
                        if (deferNavigation != null) {
                            deferNavigation()
                            return@forEachIndexed
                        }
                        val current = model.state.value
                        val position = readerKeyboardNavigationPosition(
                            current,
                            readerNav?.previousRead != null,
                            readerNav?.nextToRead != null,
                        )
                        val action = if (input.forward) {
                            ReaderKeyboardAction.forNext(
                                position.current,
                                position.total,
                            )
                        } else {
                            ReaderKeyboardAction.forPrevious(position.current)
                        }
                        applyReaderPageAction(
                            action,
                            current,
                            model,
                            onPrevChapter,
                            onNextChapter,
                            readerNav?.previousRead != null,
                            readerNav?.nextToRead != null,
                        )
                    }
                    is ReaderEarlyInput.Wheel -> handleReaderWheelEvent(
                        input.event,
                        model.state.value,
                        model,
                        onPrevChapter,
                        onNextChapter,
                        readerNav?.previousRead != null,
                        readerNav?.nextToRead != null,
                        deferPageNavigation = deferNavigation,
                    )
                }
                if (!deferred) consumedEarlyInputs += index
            }
        }

        // Settings dialog
        if (state.showSettings) {
            ReaderSettingsPanel(
                displayOptions = state.displayOptions.copy(fullscreen = state.isFullscreen),
                onDisplayOptionsChange = { model.setDisplayOptions(it, runtime.prefs) },
                currentMode = if (state.automaticLayout) ReadingMode.AUTO else state.readingMode,
                readerSettings = state.readerSettings,
                onReaderSettingsChange = {
                    model.setReaderSettings(it)
                    scope.launch { model.persistViewerFlags(mangaId, model.currentViewerFlags()) }
                },
                onCustomize = {
                    model.restoreCustomReadingMode()
                    scope.launch { model.persistViewerFlags(mangaId, model.currentViewerFlags()) }
                },
                feedback = state.settingsFeedback,
                pairingRecovery = {
                    val canReload = state.pairingLoad == PairingLoad.ERROR ||
                        state.pairingLoad == PairingLoad.DEFAULT_UNVERIFIED
                    val pending = pairingReloadRequested && state.pairingLoad == PairingLoad.LOADING
                    if (state.context.chapterId > 0 && state.context.mangaId > 0 &&
                        state.session.activeChapter.pages.isNotEmpty() && (canReload || pending)
                    ) {
                        TextButton(
                            onClick = {
                                pairingReloadRequested = true
                                model.retryPairingRestore()
                            },
                            enabled = canReload,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(MR.strings.action_reload_page_pairing.localized())
                        }
                    }
                },
                followsGlobal = state.followsGlobalReadingMode,
                onFollowGlobal = {
                    model.followGlobalReadingMode(runtime.prefs)
                    scope.launch { model.persistViewerFlags(mangaId, model.currentViewerFlags()) }
                },
                isDualPage = state.dualPageMode,
                autoSplitPages = state.autoSplitPages, isAutoSpreadMatching = state.autoSpreadMatching,
                backgroundTheme = state.backgroundTheme, navigationMode = state.navigationMode,
                cropBordersPager = state.cropBordersPager, cropBordersWebtoon = state.cropBordersWebtoon,
                webtoonSidePadding = state.webtoonSidePadding, webtoonAutoScroll = state.webtoonAutoScroll,
                webtoonAutoScrollSpeed = state.webtoonAutoScrollSpeed, colorFilter = state.colorFilter,
                scaleType = state.scaleType, skipReadChapters = state.skipReadChapters,
                skipFilteredChapters = state.skipFilteredChapters,
                skipDuplicateChapters = state.skipDuplicateChapters, zoomState = state.zoomState,
                onModeChange = {
                    model.setReadingMode(it, runtime.prefs)
                    scope.launch {
                        model.persistViewerFlags(
                            mangaId = mangaId,
                            flags = model.currentViewerFlags(),
                        )
                    }
                },
                onDualPageChange = {
                    model.setDualPageMode(it, runtime.prefs)
                    scope.launch {
                        model.persistViewerFlags(
                            mangaId = mangaId,
                            flags = model.currentViewerFlags(),
                        )
                    }
                },
                onAutoSplitPagesChange = { model.setAutoSplitPages(it, runtime.prefs) },
                onAutoSpreadMatchingChange = { model.setAutoSpreadMatching(it, runtime.prefs) },
                onBackgroundThemeChange = { model.setBackgroundTheme(it, runtime.prefs) },
                onNavigationModeChange = { model.setNavigationMode(it, runtime.prefs) },
                onCropBordersPagerChange = { model.setCropBordersPager(it, runtime.prefs) },
                onCropBordersWebtoonChange = { model.setCropBordersWebtoon(it, runtime.prefs) },
                onWebtoonSidePaddingChange = { model.setWebtoonSidePadding(it, runtime.prefs) },
                onWebtoonAutoScrollChange = { model.setWebtoonAutoScroll(it, runtime.prefs) },
                onWebtoonAutoScrollSpeedChange = { model.setWebtoonAutoScrollSpeed(it, runtime.prefs) },
                onColorFilterChange = { model.setColorFilter(it, runtime.prefs) },
                onSkipReadChaptersChange = { model.setSkipReadChapters(it, runtime.prefs) },
                onSkipFilteredChaptersChange = { model.setSkipFilteredChapters(it, runtime.prefs) },
                onSkipDuplicateChaptersChange = { model.setSkipDuplicateChapters(it, runtime.prefs) },
                onScaleTypeChange = { model.setScaleType(it, runtime.prefs) },
                onZoomChange = { model.setZoomState(it) },
                onDismiss = { model.closeSettings() },
            )
        }

        // Main reader viewport
        ReaderViewport(
            state = state,
            model = model,
            navigator = navigator,
            focusRequester = focusRequester,
            contextMenuScope = scope,
            mangaTitle = state.context.mangaTitle,
            chapterTitle = state.context.chapterTitle,
            presentationImageOwner = runtime.presentationImageOwner,
            readerNav = readerNav,
            onPrevChapter = onPrevChapter,
            onNextChapter = onNextChapter,
            onPrevChapterButton = {
                requestAdjacentChapterTransition(
                    ReaderTransitionDirection.PREVIOUS,
                    model,
                    readerNav,
                    initialPage = ReaderInitialPage.FIRST,
                )
            },
            onNextChapterButton = {
                requestAdjacentChapterTransition(
                    ReaderTransitionDirection.NEXT,
                    model,
                    readerNav,
                    initialPage = ReaderInitialPage.FIRST,
                )
            },
        )
    }

    internal fun requestAdjacentChapterTransition(
        direction: ReaderTransitionDirection,
        model: ReaderScreenModel,
        readerNavigator: ReaderNavigator?,
        initialPage: Int? = null,
    ): Boolean {
        val target = when (direction) {
            ReaderTransitionDirection.PREVIOUS -> readerNavigator?.previousRead
            ReaderTransitionDirection.NEXT -> readerNavigator?.nextToRead
        }
        if (target == null) {
            // The boundary is an item in the pager/webtoon reading stream. Keep this
            // callback side-effect free when the user attempts to move past it.
            model.clearChapterTransition()
            return false
        }
        model.clearChapterTransition()
        model.activateChapter(chapterContext(target, direction, model.state.value.chapterRefs, initialPage))
        return true
    }

    internal fun updateNextChapterPrefetch(
        model: ReaderScreenModel,
        readerNavigator: ReaderNavigator?,
        readingMode: ReadingMode,
        dualPage: Boolean,
    ) {
        val nextContext = readerNavigator?.nextToRead?.let { target ->
            chapterContext(target, ReaderTransitionDirection.NEXT, model.state.value.chapterRefs)
        }
        val firstViewportPageCount = when {
            readingMode == ReadingMode.WEBTOON -> WEBTOON_FIRST_VIEWPORT_PAGES
            dualPage -> DUAL_FIRST_VIEWPORT_PAGES
            else -> SINGLE_FIRST_VIEWPORT_PAGES
        }
        model.updateNextChapterPrefetch(nextContext, firstViewportPageCount)
    }

    private fun chapterContext(
        target: ReaderChapterRef,
        direction: ReaderTransitionDirection,
        refs: List<ReaderChapterRef> = chapters,
        initialPage: Int? = null,
    ) = DesktopReaderChapterContext(
        chapterId = target.id,
        sourceId = sourceId,
        chapterUrl = target.url,
        mangaTitle = mangaTitle,
        chapterTitle = target.name,
        chapterNumber = target.chapterNumber,
        chapterIndex = ReaderNavigator.indexForId(refs, target.id),
        initialPage = initialPage ?: initialPageForChapterNavigation(
            if (direction == ReaderTransitionDirection.PREVIOUS) {
                ReaderChapterNavigationDirection.Previous
            } else {
                ReaderChapterNavigationDirection.Next
            },
        ),
        wasRead = target.isRead,
        mangaId = mangaId,
        scanlator = target.scanlator,
        isDownloaded = target.isDownloaded,
    )

    internal fun initialContext() = DesktopReaderChapterContext(
        resumeSnapshot = resumeSnapshot,
        chapterId = chapterId,
        sourceId = sourceId,
        chapterUrl = chapterUrl,
        mangaTitle = mangaTitle,
        chapterTitle = chapterTitle,
        chapterNumber = chapters.getOrNull(currentChapterIndex)?.chapterNumber ?: chapterNumber,
        chapterIndex = currentChapterIndex,
        initialPage = initialPage,
        wasRead = chapters.getOrNull(currentChapterIndex)?.isRead ?: false,
        localChapterPath = localChapterPath,
        mangaId = mangaId,
        scanlator = chapters.getOrNull(currentChapterIndex)?.scanlator,
        isDownloaded = chapters.getOrNull(currentChapterIndex)?.isDownloaded ?: false,
    )

    private companion object {
        const val SINGLE_FIRST_VIEWPORT_PAGES = 1
        const val DUAL_FIRST_VIEWPORT_PAGES = 2
        const val WEBTOON_FIRST_VIEWPORT_PAGES = 3
    }
}

internal object ReaderInitialPage {
    const val FIRST: Int = 0
    const val LAST: Int = Int.MAX_VALUE
}

internal enum class ReaderChapterNavigationDirection {
    Previous,
    Next,
}

internal fun initialPageForChapterNavigation(direction: ReaderChapterNavigationDirection): Int =
    when (direction) {
        ReaderChapterNavigationDirection.Previous -> ReaderInitialPage.LAST
        ReaderChapterNavigationDirection.Next -> ReaderInitialPage.FIRST
    }

internal fun ReaderState.dualPresentationSnapshot(
    hasPreviousChapter: Boolean = true,
    hasNextChapter: Boolean = true,
): ReaderPresentationSnapshot {
    val direction = if (readingMode == ReadingMode.RTL) ReaderDirection.RTL else ReaderDirection.LTR
    val request = desktopReaderPresentationRequest(
        chapter = session.activeChapter,
        direction = direction,
        hasPreviousChapter = hasPreviousChapter,
        hasNextChapter = hasNextChapter,
        spreadPageIndices = spreadPages,
        splitWidePages = effectiveAutoSplitPages,
        invertSplitPages = displayOptions.splitInvert,
        alwaysShowChapterTransition = displayOptions.alwaysShowChapterTransition,
    ).copy(
        dualPageUnits = dualPageUnits.takeIf { dualPageIdentity != null },
        dualPageFrames = dualPageFrames.takeIf { dualPageIdentity != null },
        dualPageTargetFrameId = dualPageTargetFrameId,
        dualPageTargetPageId = dualPageLocation?.pageId,
    )
    return DesktopReaderPresentationRegistry.require(ReaderPresentationMode.DUAL_PAGED).present(request)
}

internal fun ReaderState.singlePresentationSnapshot(
    hasPreviousChapter: Boolean = true,
    hasNextChapter: Boolean = true,
): ReaderPresentationSnapshot {
    val direction = if (readingMode == ReadingMode.RTL) ReaderDirection.RTL else ReaderDirection.LTR
    val request = desktopReaderPresentationRequest(
        chapter = session.activeChapter,
        direction = direction,
        hasPreviousChapter = hasPreviousChapter,
        hasNextChapter = hasNextChapter,
        splitPageIndices = spreadPages,
        splitWidePages = effectiveAutoSplitPages,
        invertSplitPages = displayOptions.splitInvert,
        alwaysShowChapterTransition = displayOptions.alwaysShowChapterTransition,
    )
    return DesktopReaderPresentationRegistry.require(ReaderPresentationMode.SINGLE_PAGED).present(request)
}

internal typealias ReaderSpreadAdjustment = mihon.domain.reader.ReaderPairingAdjustment

internal fun adjustedForcedSinglePages(state: ReaderState): Set<Int> = adjustedSpread(state).forcedSinglePages

internal fun adjustedSpread(state: ReaderState): ReaderSpreadAdjustment {
    val unchanged = ReaderSpreadAdjustment(state.forcedSinglePages, state.currentPage)
    if (!state.dualPageMode || state.session.activeChapter.pages.isEmpty()) return unchanged
    val presentation = state.dualPresentationSnapshot()
    val unitIndex = presentation.dualDisplayUnitIndexForSourcePage(state.currentPage)
    if (unitIndex < 0) return unchanged

    val pageIndices = presentation.displayUnits[unitIndex].slots
        .mapNotNull { it.page?.id?.sourcePageIndex }
        .distinct()
    return mihon.domain.reader.adjustReaderPairing(state.currentPage, pageIndices, state.forcedSinglePages)
}

@Composable
private fun ReaderSideEffects(
    state: ReaderState,
    model: ReaderScreenModel,
    focusRequester: FocusRequester,
    preserveInitialZoom: Boolean = false,
) {
    var firstZoomEffect by remember(model) { mutableStateOf(true) }
    LaunchedEffect(state.currentPage) {
        if (!firstZoomEffect || !preserveInitialZoom) model.setZoomState(ZoomState())
        firstZoomEffect = false
    }
    LaunchedEffect(state.showSettings) { if (!state.showSettings) focusRequester.requestFocus() }
    LaunchedEffect(
        state.session.activeChapter.pages.size,
        state.spreadPages,
        state.effectiveAutoSplitPages,
        state.dualPageMode,
        state.readingMode,
    ) {
        model.setVirtualPages(
            if (state.effectiveAutoSplitPages && !state.dualPageMode && state.readingMode != ReadingMode.WEBTOON &&
                state.spreadPages.isNotEmpty()
            ) {
                buildVirtualPageList(
                    totalPages = state.session.activeChapter.pages.size,
                    spreadPages = state.spreadPages,
                    isRtl =
                    state.readingMode == ReadingMode.RTL,
                )
            } else {
                null
            },
        )
    }
    LaunchedEffect(Unit) {
        kotlinx.coroutines.delay(100)
        focusRequester.requestFocus()
    }
}

@OptIn(ExperimentalComposeUiApi::class, ExperimentalMaterial3Api::class)
@Composable
internal fun ReaderViewport(
    state: ReaderState,
    model: ReaderScreenModel,
    navigator: Navigator,
    focusRequester: FocusRequester,
    contextMenuScope: kotlinx.coroutines.CoroutineScope,
    mangaTitle: String,
    chapterTitle: String,
    presentationImageOwner: DesktopReaderPresentationImageOwner,
    readerNav: ReaderNavigator?,
    onPrevChapter: () -> Unit,
    onNextChapter: () -> Unit,
    onPrevChapterButton: () -> Unit = onPrevChapter,
    onNextChapterButton: () -> Unit = onNextChapter,
) {
    val appPreferences = LocalDesktopUiDependencies.current.appPreferences
    val tutorials = remember(appPreferences) { DesktopTutorialState(appPreferences.acknowledgedTutorials) }
    val pairingTutorial = DesktopTutorial.READER_ADJUST_SPREAD
    val tutorialEligible = tutorials.shouldShow(pairingTutorial, readerManualPairingAvailable(state))
    val fullscreenTutorial = DesktopTutorial.READER_FULLSCREEN
    val fullscreenTutorialEligible = tutorials.shouldShow(fullscreenTutorial, state.isFullscreen)
    LaunchedEffect(fullscreenTutorialEligible) {
        if (fullscreenTutorialEligible) {
            withContext(Dispatchers.Default) {
                kotlinx.coroutines.delay(3000)
            }
            tutorials.acknowledge(fullscreenTutorial)
        }
    }
    var viewportOrigin by remember { mutableStateOf(Offset.Zero) }
    var viewportHeightPx by remember { mutableStateOf(0f) }
    var pairingAnchor by remember { mutableStateOf<Rect?>(null) }
    var fullscreenTopBarRevealed by remember { mutableStateOf(false) }
    var fullscreenBottomBarRevealed by remember { mutableStateOf(false) }
    val density = LocalDensity.current
    val triggerThresholdPx = remember(density) { with(density) { 24.dp.toPx() } }
    val dismissThresholdPx = remember(density) { with(density) { 110.dp.toPx() } }

    val composeWindow = LocalReaderNativeWindow.current as? ComposeWindow
    val renderTrace = rememberReaderRenderTrace(composeWindow, state)
    val fullscreenController = remember(composeWindow, renderTrace) {
        DesktopReaderFullscreenController(getWindow = { composeWindow }, trace = renderTrace)
    }
    LaunchedEffect(state.isFullscreen, fullscreenController) {
        fullscreenController.syncPlacement(state.isFullscreen)
    }
    val currentIsFullscreen = rememberUpdatedState(state.isFullscreen)
    DisposableEffect(fullscreenController) {
        onDispose {
            fullscreenController.onDispose(wasFullscreen = currentIsFullscreen.value)
        }
    }

    LaunchedEffect(state.isFullscreen) {
        fullscreenTopBarRevealed = false
        fullscreenBottomBarRevealed = false
    }

    val showTopBar = if (state.isFullscreen) (state.showUI || fullscreenTopBarRevealed) else state.showUI
    val showBottomBar = if (state.isFullscreen) (state.showUI || fullscreenBottomBarRevealed) else state.showUI

    LaunchedEffect(tutorialEligible) {
        if (tutorialEligible && !model.state.value.showUI) model.toggleUI()
    }
    val adjustSpread: () -> Unit = {
        val previous = model.state.value.dualPairingState
        model.adjustSpread()
        if (model.state.value.dualPairingState != previous) tutorials.acknowledge(pairingTutorial)
        focusRequester.requestFocus()
    }
    val testReader = mihon.desktop.test.state.readerState
    val windowInfo = LocalWindowInfo.current
    DisposableEffect(model) {
        testReader.mount(model)
        onDispose { testReader.unmount(model) }
    }
    SideEffect {
        testReader.updateActions(
            model,
            onPrevChapter.takeIf { readerNav?.previousRead != null },
            onNextChapter.takeIf { readerNav?.nextToRead != null },
        )
        testReader.updateFocus(model, window = windowInfo.isWindowFocused)
    }
    val bgColor = when (state.backgroundTheme) {
        ReaderBackgroundTheme.BLACK -> Color.Black
        ReaderBackgroundTheme.GRAY -> Color(0xFF444444)
        ReaderBackgroundTheme.WHITE -> Color.White
        ReaderBackgroundTheme.AUTOMATIC -> Color.Black
    }
    Box(
        modifier = Modifier.fillMaxSize().background(bgColor)
            .onGloballyPositioned {
                viewportOrigin = it.positionInRoot()
                viewportHeightPx = it.size.height.toFloat()
                renderTrace?.windowEvent(
                    "reader-viewport-layout",
                    kotlinx.serialization.json.buildJsonObject {
                        put("rootX", kotlinx.serialization.json.JsonPrimitive(viewportOrigin.x))
                        put("rootY", kotlinx.serialization.json.JsonPrimitive(viewportOrigin.y))
                        put("width", kotlinx.serialization.json.JsonPrimitive(it.size.width))
                        put("height", kotlinx.serialization.json.JsonPrimitive(it.size.height))
                    },
                )
            },
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .onFocusChanged { testReader.updateFocus(model, owner = it.hasFocus) }
                .readerKeyboardFocus(focusRequester) { event ->
                    handleReaderKeyEvent(
                        event,
                        state,
                        model,
                        navigator,
                        readerNav,
                        onPrevChapter,
                        onNextChapter,
                        adjustSpread,
                        beforeFullscreenToggle = renderTrace?.let { trace -> trace::fullscreenRequest },
                    )
                }
                .onPointerEvent(PointerEventType.Move, PointerEventPass.Initial) { event ->
                    if (!state.isFullscreen || viewportHeightPx <= 0f) return@onPointerEvent
                    val pos = event.changes.firstOrNull()?.position ?: return@onPointerEvent
                    val y = pos.y
                    if (y <= triggerThresholdPx) {
                        if (!fullscreenTopBarRevealed) fullscreenTopBarRevealed = true
                    } else if (y > dismissThresholdPx) {
                        if (fullscreenTopBarRevealed) fullscreenTopBarRevealed = false
                    }

                    val distFromBottom = viewportHeightPx - y
                    if (distFromBottom <= triggerThresholdPx) {
                        if (!fullscreenBottomBarRevealed) fullscreenBottomBarRevealed = true
                    } else if (distFromBottom > dismissThresholdPx) {
                        if (fullscreenBottomBarRevealed) fullscreenBottomBarRevealed = false
                    }
                }
                .onPointerEvent(PointerEventType.Scroll, PointerEventPass.Initial) { event ->
                    if (event.changes.any { it.isConsumed }) return@onPointerEvent
                    val native = event.nativeEvent as? java.awt.event.MouseWheelEvent ?: return@onPointerEvent
                    val handled = handleReaderWheelEvent(
                        native,
                        state,
                        model,
                        onPrevChapter,
                        onNextChapter,
                        hasPreviousChapter = readerNav?.previousRead != null,
                        hasNextChapter = readerNav?.nextToRead != null,
                    )
                    if (handled) event.changes.forEach { it.consume() }
                },
        ) {
            when (readerViewportBody(state)) {
                ReaderViewportBody.LOADING -> LoadingState()
                ReaderViewportBody.ERROR -> ErrorState(
                    desktopSourceErrorMessage(
                        (state.session.activeChapter.loadState as ReaderChapterLoadState.Error).error,
                    ),
                    onRetry = model::requestRetry,
                    onBack = { navigator.pop() },
                )
                ReaderViewportBody.EMPTY -> EmptyState(onBack = { navigator.pop() })
                ReaderViewportBody.CONTENT -> {
                    ReaderViewportColorLayer(state.colorFilter) {
                        ReaderContent(
                            state,
                            model,
                            contextMenuScope,
                            mangaTitle,
                            chapterTitle,
                            presentationImageOwner,
                            readerNav,
                            onPrevChapter,
                            onNextChapter,
                            renderTrace,
                        )
                    }
                    ColorFilterOverlay(state.colorFilter)
                    if (showBottomBar) {
                        ReaderBottomBar(
                            currentPage = state.currentPage, totalPages = state.session.activeChapter.pages.size,
                            onPageChange = { model.goToPage(it) }, isRtl = state.readingMode == ReadingMode.RTL,
                            isDualPage = state.dualPageMode, hasPrevChapter = readerNav?.previousRead != null,
                            hasNextChapter = readerNav?.nextToRead != null, onPrevChapter = onPrevChapterButton,
                            onNextChapter = onNextChapterButton,
                            onAdjustSpread = adjustSpread,
                            adjustSaving = state.pairingSaving,
                            adjustEnabled = state.pairingLoad == PairingLoad.READY,
                            adjustSpreadModifier = Modifier.onGloballyPositioned { pairingAnchor = it.boundsInRoot() },
                            modifier = Modifier.align(Alignment.BottomCenter),
                        )
                    }
                }
            }
            if (showTopBar) {
                TopAppBar(
                    title = {
                        Text(
                            chapterTitle,
                            maxLines = 1,
                            style = MaterialTheme.typography.bodyMedium,
                            color = Color.White,
                        )
                    },
                    navigationIcon = {
                        IconButton(onClick = { navigator.pop() }) {
                            Icon(
                                Icons.AutoMirrored.Filled.ArrowBack,
                                MR.strings.desktop_ui_back.localized(),
                                tint = Color.White,
                            )
                        }
                    },
                    actions = {
                        IconButton(
                            onClick = { model.toggleFullscreen() },
                            modifier = if (state.isFullscreen) {
                                Modifier.background(
                                    color = MaterialTheme.colorScheme.primary.copy(alpha = 0.24f),
                                    shape = CircleShape,
                                )
                            } else {
                                Modifier
                            },
                        ) {
                            Icon(
                                imageVector = if (state.isFullscreen) {
                                    Icons.Default.FullscreenExit
                                } else {
                                    Icons.Default.Fullscreen
                                },
                                contentDescription = if (state.isFullscreen) {
                                    MR.strings.desktop_action_exit_fullscreen.localized()
                                } else {
                                    MR.strings.pref_fullscreen.localized()
                                },
                                tint = if (state.isFullscreen) MaterialTheme.colorScheme.primary else Color.White,
                            )
                        }
                        IconButton(onClick = { model.toggleSettings() }) {
                            Icon(
                                Icons.Default.Settings,
                                MR.strings.desktop_ui_reader_settings.localized(),
                                tint = Color.White,
                            )
                        }
                    },
                    modifier = Modifier.align(Alignment.TopCenter),
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Black.copy(alpha = 0.7f)),
                )
            }
            if (state.resumePageUnavailable && showTopBar) {
                Box(Modifier.align(Alignment.TopCenter).padding(top = 64.dp)) {
                    mihon.presentation.sync.SyncReadingPositionConfirmation {
                        model.confirmSyncResumePosition(model.state.value.currentPage)
                    }
                }
            }
        }
        val anchor = pairingAnchor
        if (tutorialEligible && showBottomBar && anchor != null) {
            DesktopTutorialBubble(
                tutorial = pairingTutorial,
                anchorBounds = anchor.translate(-viewportOrigin),
                onConfirm = {
                    tutorials.acknowledge(pairingTutorial)
                    focusRequester.requestFocus()
                },
            )
        }
        if (fullscreenTutorialEligible) {
            DesktopTutorialToastBubble(
                tutorial = fullscreenTutorial,
                onConfirm = {
                    tutorials.acknowledge(fullscreenTutorial)
                    focusRequester.requestFocus()
                },
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(top = 16.dp, end = 16.dp),
            )
        }
    }
}

internal fun readerManualPairingAvailable(state: ReaderState): Boolean =
    state.dualPageMode && state.readingMode != ReadingMode.WEBTOON &&
        state.session.activeChapter.pages.size > 1 && readerViewportBody(state) == ReaderViewportBody.CONTENT &&
        state.pairingLoad == PairingLoad.READY && !state.pairingSaving && !state.showSettings &&
        !state.resumePageUnavailable && state.chapterTransition == null

@OptIn(ExperimentalComposeUiApi::class)
internal fun Modifier.readerKeyboardFocus(
    focusRequester: FocusRequester,
    onKeyEvent: (androidx.compose.ui.input.key.KeyEvent) -> Boolean,
): Modifier =
    focusRequester(focusRequester)
        .focusable()
        .onPointerEvent(PointerEventType.Press) { focusRequester.requestFocus() }
        .onPointerEvent(PointerEventType.Scroll) { focusRequester.requestFocus() }
        .onKeyEvent(onKeyEvent)

internal enum class ReaderWheelIntent {
    NONE,
    PREVIOUS_PAGE,
    NEXT_PAGE,
    ZOOM_IN,
    ZOOM_OUT,
}

internal fun readerWheelIntent(
    rotation: Double,
    isControlDown: Boolean,
    readingMode: ReadingMode,
): ReaderWheelIntent = when {
    rotation == 0.0 -> ReaderWheelIntent.NONE
    isControlDown && rotation > 0.0 -> ReaderWheelIntent.ZOOM_OUT
    isControlDown -> ReaderWheelIntent.ZOOM_IN
    readingMode == ReadingMode.WEBTOON -> ReaderWheelIntent.NONE
    rotation > 0.0 -> ReaderWheelIntent.NEXT_PAGE
    else -> ReaderWheelIntent.PREVIOUS_PAGE
}

internal enum class ReaderViewportBody {
    CONTENT,
    LOADING,
    ERROR,
    EMPTY,
}

internal fun readerViewportBody(state: ReaderState): ReaderViewportBody {
    val chapter = state.session.activeChapter
    if (chapter.pages.isEmpty()) {
        return when (chapter.loadState) {
            is ReaderChapterLoadState.Error -> ReaderViewportBody.ERROR
            is ReaderChapterLoadState.LoadingPageList, ReaderChapterLoadState.Wait -> ReaderViewportBody.LOADING
            else -> ReaderViewportBody.EMPTY
        }
    }
    return ReaderViewportBody.CONTENT
}

@Composable
internal fun ReaderViewportColorLayer(
    colorFilter: ReaderColorFilter,
    content: @Composable () -> Unit,
) {
    Box(Modifier.fillMaxSize().readerColorTransform(colorFilter), content = { content() })
}

internal fun handleReaderWheelEvent(
    event: java.awt.event.MouseWheelEvent,
    state: ReaderState,
    model: ReaderScreenModel,
    onPrevChapter: () -> Unit,
    onNextChapter: () -> Unit,
    hasPreviousChapter: Boolean = true,
    hasNextChapter: Boolean = true,
    deferPageNavigation: (() -> Unit)? = null,
): Boolean {
    val intent = readerWheelIntent(event.preciseWheelRotation, event.isControlDown, state.readingMode)
    return when (intent) {
        ReaderWheelIntent.NONE -> false
        ReaderWheelIntent.ZOOM_IN -> {
            model.setZoomState(state.zoomState.zoomIn())
            true
        }
        ReaderWheelIntent.ZOOM_OUT -> {
            model.setZoomState(state.zoomState.zoomOut())
            true
        }
        ReaderWheelIntent.PREVIOUS_PAGE,
        ReaderWheelIntent.NEXT_PAGE,
        -> {
            if (deferPageNavigation != null) {
                deferPageNavigation()
                return true
            }
            if (model.navigateDualPage(intent == ReaderWheelIntent.NEXT_PAGE)) return true
            val navPosition = readerKeyboardNavigationPosition(
                state = state,
                hasPreviousChapter = hasPreviousChapter,
                hasNextChapter = hasNextChapter,
            )
            val action = when (intent) {
                ReaderWheelIntent.NEXT_PAGE -> ReaderKeyboardAction.forNext(navPosition.current, navPosition.total)
                ReaderWheelIntent.PREVIOUS_PAGE -> ReaderKeyboardAction.forPrevious(navPosition.current)
                else -> error("Unexpected non-page wheel intent: $intent")
            }
            applyReaderPageAction(
                action,
                state,
                model,
                onPrevChapter,
                onNextChapter,
                hasPreviousChapter,
                hasNextChapter,
            )
        }
    }
}

internal fun handleReaderKeyEvent(
    event: androidx.compose.ui.input.key.KeyEvent,
    state: ReaderState,
    model: ReaderScreenModel,
    navigator: Navigator,
    readerNav: ReaderNavigator?,
    onPrevChapter: () -> Unit,
    onNextChapter: () -> Unit,
    onAdjustSpread: () -> Unit = model::adjustSpread,
    beforeFullscreenToggle: ((Boolean) -> Unit)? = null,
    deferPageNavigation: (() -> Unit)? = null,
): Boolean {
    if (event.type != KeyEventType.KeyDown) return false
    if (event.key == Key.F11) {
        // Capture the last completed picture before state-driven UI recomposition can replace it.
        beforeFullscreenToggle?.invoke(!model.state.value.isFullscreen)
        model.toggleFullscreen()
        return true
    }
    if (event.key == Key.C) {
        if (event.isCtrlPressed || event.isAltPressed || event.isMetaPressed || event.isShiftPressed ||
            !readerManualPairingAvailable(state)
        ) {
            return false
        }
        onAdjustSpread()
        return true
    }
    val navPosition = readerKeyboardNavigationPosition(
        state = state,
        hasPreviousChapter = readerNav?.previousRead != null,
        hasNextChapter = readerNav?.nextToRead != null,
    )
    val totalPages = navPosition.total
    val navCurrent = navPosition.current
    if (event.isCtrlPressed) {
        return when (event.key) {
            Key.Equals -> {
                model.setZoomState(state.zoomState.zoomIn())
                true
            }
            Key.Minus -> {
                model.setZoomState(state.zoomState.zoomOut())
                true
            }
            Key.Zero -> {
                model.setZoomState(state.zoomState.reset())
                true
            }
            else -> false
        }
    }
    if (event.key == Key.Spacebar) {
        model.toggleUI()
        return true
    }
    val isRtl = state.readingMode == ReadingMode.RTL
    val adjacentForward = when (event.key) {
        Key.DirectionLeft, Key.A -> isRtl
        Key.DirectionRight, Key.D -> !isRtl
        Key.DirectionUp -> if (state.readingMode == ReadingMode.VERTICAL) false else null
        Key.DirectionDown -> if (state.readingMode == ReadingMode.VERTICAL) true else null
        Key.PageUp -> false
        Key.PageDown -> true
        else -> null
    }
    val action = when (event.key) {
        Key.DirectionLeft, Key.A -> ReaderKeyboardAction.forLeft(isRtl, navCurrent, totalPages)
        Key.DirectionRight, Key.D -> ReaderKeyboardAction.forRight(isRtl, navCurrent, totalPages)
        Key.MoveHome -> ReaderKeyboardAction.forHome()
        Key.MoveEnd -> ReaderKeyboardAction.forEnd(totalPages)
        Key.DirectionUp -> if (state.readingMode ==
            ReadingMode.VERTICAL
        ) {
            ReaderKeyboardAction.forPrevious(navCurrent)
        } else {
            null
        }
        Key.DirectionDown -> if (state.readingMode ==
            ReadingMode.VERTICAL
        ) {
            ReaderKeyboardAction.forNext(navCurrent, totalPages)
        } else {
            null
        }
        Key.PageUp -> ReaderKeyboardAction.forPageUp(navCurrent, totalPages)
        Key.PageDown -> ReaderKeyboardAction.forPageDown(navCurrent, totalPages)
        Key.Zero -> ReaderKeyboardAction.forDigit(0, totalPages)
        Key.One -> ReaderKeyboardAction.forDigit(1, totalPages)
        Key.Two -> ReaderKeyboardAction.forDigit(2, totalPages)
        Key.Three -> ReaderKeyboardAction.forDigit(3, totalPages)
        Key.Four -> ReaderKeyboardAction.forDigit(4, totalPages)
        Key.Five -> ReaderKeyboardAction.forDigit(5, totalPages)
        Key.Six -> ReaderKeyboardAction.forDigit(6, totalPages)
        Key.Seven -> ReaderKeyboardAction.forDigit(7, totalPages)
        Key.Eight -> ReaderKeyboardAction.forDigit(8, totalPages)
        Key.Nine -> ReaderKeyboardAction.forDigit(9, totalPages)
        Key.Escape -> {
            if (state.isFullscreen) {
                model.setFullscreen(false)
            } else {
                navigator.pop()
            }
            return true
        }
        else -> null
    } ?: return false
    if (deferPageNavigation != null) {
        deferPageNavigation()
        return true
    }
    if (adjacentForward != null && model.navigateDualPage(adjacentForward)) return true
    return applyReaderPageAction(
        action,
        state,
        model,
        onPrevChapter,
        onNextChapter,
        readerNav?.previousRead != null,
        readerNav?.nextToRead != null,
    )
}

internal fun applyReaderPageAction(
    action: ReaderPageAction,
    state: ReaderState,
    model: ReaderScreenModel,
    onPrevChapter: () -> Unit,
    onNextChapter: () -> Unit,
    hasPreviousChapter: Boolean,
    hasNextChapter: Boolean,
): Boolean = when (action) {
    is ReaderPageAction.GoToPage -> {
        val presentation = if (state.dualPageMode) {
            state.dualPresentationSnapshot(hasPreviousChapter, hasNextChapter)
        } else {
            state.singlePresentationSnapshot(hasPreviousChapter, hasNextChapter)
        }
        if (presentation.displayUnits.isEmpty()) return false
        val targetUnit = presentation.displayUnits[action.page.coerceIn(presentation.displayUnits.indices)]
        if (targetUnit.transitionDirection != null) {
            model.selectDisplayUnit(targetUnit.id)
        } else {
            val target = if (state.dualPageMode) {
                presentation.firstDualPageIndex(action.page.coerceIn(presentation.displayUnits.indices))
            } else {
                targetUnit.slots.firstNotNullOfOrNull { it.page?.id?.sourcePageIndex } ?: return false
            }
            model.goToPage(target)
        }
        true
    }
    is ReaderPageAction.NoPrevPage -> {
        onPrevChapter()
        true
    }
    is ReaderPageAction.NoNextPage -> {
        onNextChapter()
        true
    }
}

internal data class ReaderKeyboardNavigationPosition(
    val current: Int,
    val total: Int,
)

internal fun readerKeyboardNavigationPosition(
    state: ReaderState,
    hasPreviousChapter: Boolean = true,
    hasNextChapter: Boolean = true,
): ReaderKeyboardNavigationPosition {
    val pageCount = state.session.activeChapter.pages.size
    if (state.dualPageMode && pageCount > 1) {
        val presentation = state.dualPresentationSnapshot(hasPreviousChapter, hasNextChapter)
        val safePage = state.currentPage.coerceIn(0, pageCount - 1)
        val currentUnitIndex = state.currentDisplayUnitId
            ?.let { displayUnitId -> presentation.displayUnits.indexOfFirst { it.id == displayUnitId } }
            ?.takeIf { it >= 0 }
            ?: presentation.dualDisplayUnitIndexForSourcePage(safePage)
        return ReaderKeyboardNavigationPosition(
            current = currentUnitIndex.coerceAtLeast(0),
            total = presentation.displayUnits.size,
        )
    }

    val safeCurrent = state.currentPage.coerceIn(0, (pageCount - 1).coerceAtLeast(0))
    if (pageCount == 0) return ReaderKeyboardNavigationPosition(current = 0, total = 0)
    val presentation = state.singlePresentationSnapshot(hasPreviousChapter, hasNextChapter)
    val navCurrent = state.currentDisplayUnitId
        ?.let { displayUnitId -> presentation.displayUnits.indexOfFirst { it.id == displayUnitId } }
        ?.takeIf { it >= 0 }
        ?: presentation.firstDisplayUnitIndex(state.session.activeChapter.pages[safeCurrent].id)
    return ReaderKeyboardNavigationPosition(current = navCurrent, total = presentation.displayUnits.size)
}

@Composable
internal fun ReaderContent(
    state: ReaderState,
    model: ReaderScreenModel,
    contextMenuScope: kotlinx.coroutines.CoroutineScope,
    mangaTitle: String,
    chapterTitle: String,
    presentationImageOwner: DesktopReaderPresentationImageOwner,
    readerNav: ReaderNavigator?,
    onPrevChapter: () -> Unit,
    onNextChapter: () -> Unit,
    renderTrace: mihon.desktop.diagnostics.ReaderRenderTrace? = null,
) {
    val blankPaperLogo = rememberReaderBlankPaperLogo()
    val inheritedImageContent = LocalReaderPageImageContent.current
    val imageContent =
        inheritedImageContent
            ?: remember(presentationImageOwner, state.session.generation) { ReaderPageImageContentRegistry() }
    Box(Modifier.fillMaxSize().adaptiveReaderViewport(model, contextMenuScope)) {
        CompositionLocalProvider(
            LocalReaderBlankPaperLogo provides blankPaperLogo,
            LocalReaderViewportOptions provides
                ReaderViewportOptions(
                    state.displayOptions,
                    state.readerSettings.singlePageExtrasEnabled(state.dualPageMode),
                    state.readingMode == ReadingMode.WEBTOON,
                    state.readingMode == ReadingMode.RTL,
                    configured = true,
                    verticalPaged = state.readingMode == ReadingMode.VERTICAL,
                    previousChapter = readerNav?.previousRead,
                    nextChapter = readerNav?.nextToRead,
                ),
            LocalReaderRenderTrace provides renderTrace,
            LocalReaderPageImageContent provides imageContent,
            LocalReaderChapterTransitionContext provides state.context,
            LocalReaderChapterTransitionContentColor provides readerChapterTransitionContentColor(
                state.backgroundTheme,
            ),
        ) {
            when (state.readingMode) {
                ReadingMode.WEBTOON -> WebtoonPresentationViewer(
                    chapter = state.session.activeChapter, currentPage = state.currentPage,
                    currentDisplayUnitId = state.currentDisplayUnitId,
                    initialAnchor = state.webtoonScrollAnchor,
                    pageGaps = state.readerSettings.gap,
                    onTapCenter = model::toggleUI,
                    autoSplitPages = state.effectiveAutoSplitPages, splitPageIndices = state.spreadPages,
                    cropBorders = state.cropBordersWebtoon, sidePadding = state.webtoonSidePadding,
                    autoScroll = state.webtoonAutoScroll, autoScrollSpeed = state.webtoonAutoScrollSpeed,
                    contextMenuScope = contextMenuScope, mangaTitle = mangaTitle, chapterTitle = chapterTitle,
                    presentationImageOwner = presentationImageOwner,
                    onViewportChanged = model::settleWebtoon,
                    onRetryPage = model::retryPage,
                    onSpreadDetected = { realIdx ->
                        if (realIdx !in
                            state.spreadPages
                        ) {
                            model.setSpreadPages(state.spreadPages + realIdx)
                        }
                    },
                    hasPreviousChapter = readerNav?.previousRead != null,
                    hasNextChapter = readerNav?.nextToRead != null,
                    onNextChapter = if (readerNav?.nextToRead != null) onNextChapter else null,
                )
                ReadingMode.DEFAULT, ReadingMode.AUTO, ReadingMode.LTR, ReadingMode.RTL, ReadingMode.VERTICAL -> {
                    val rtl = state.readingMode == ReadingMode.RTL
                    val animationPreference = LocalDesktopUiDependencies.current.appPreferences.pageTurnAnimation
                    val pageTurnAnimation by animationPreference.changes().collectAsState(
                        initial = animationPreference.get(),
                    )
                    val firstPresentedGeneration by presentationImageOwner.firstPresentedGeneration.collectAsState()
                    val presentationEpoch = listOf(
                        state.session.generation,
                        state.readingMode,
                        state.dualPageMode,
                        state.dualGeometryRevision,
                        state.cropBordersPager,
                        state.scaleType,
                    )
                    val pagerBinding = remember(model, presentationEpoch) {
                        ReaderPagerPresentationBinding(presentationEpoch, model)
                    }
                    ZoomablePagerViewer(
                        dualPageUnits = state.dualPageUnits,
                        dualPageFrames = state.dualPageFrames,
                        dualPageTargetFrameId = state.dualPageTargetFrameId,
                        pagerPresentationBinding = pagerBinding,
                        pageTurnAnimation = pageTurnAnimation && state.displayOptions.pageTransitions,
                        allowAdjacentViewport = firstPresentedGeneration == state.session.generation,
                        startupSingleViewport = LocalReaderFirstCompositionReady.current?.ready == true &&
                            firstPresentedGeneration != state.session.generation,
                        chapter = state.session.activeChapter, currentPage = state.currentPage,
                        currentDisplayUnitId = state.currentDisplayUnitId, isRtl = rtl,
                        isDualPage = state.dualPageMode,
                        isVertical = state.readingMode == ReadingMode.VERTICAL,
                        autoSplitPages = state.effectiveAutoSplitPages,
                        cropBorders = state.cropBordersPager, contextMenuScope = contextMenuScope,
                        mangaTitle = mangaTitle, chapterTitle = chapterTitle, zoomState = state.zoomState,
                        splitPageIndices = state.spreadPages,
                        presentationImageOwner = presentationImageOwner,
                        scaleType = state.scaleType,
                        navigationMode = state.navigationMode,
                        onPageChange = model::goToPage,
                        onZoomChange = { model.setZoomState(it) },
                        onRetryPage = model::retryPage,
                        onSpreadDetected = { realIdx ->
                            if (realIdx !in
                                state.spreadPages
                            ) {
                                model.setSpreadPages(state.spreadPages + realIdx)
                            }
                        },
                        onTapCenter = { model.toggleUI() },
                        onPrevChapter = onPrevChapter,
                        onNextChapter = onNextChapter,
                        hasPreviousChapter = readerNav?.previousRead != null,
                        hasNextChapter = readerNav?.nextToRead != null,
                    )
                }
            }
        }
        ReaderGeneralEffects(state)
    }
}

internal fun readerChapterTransitionContentColor(
    backgroundTheme: ReaderBackgroundTheme,
): Color = when (backgroundTheme) {
    ReaderBackgroundTheme.WHITE -> Color.Black
    ReaderBackgroundTheme.BLACK,
    ReaderBackgroundTheme.GRAY,
    ReaderBackgroundTheme.AUTOMATIC,
    -> Color.White
}
