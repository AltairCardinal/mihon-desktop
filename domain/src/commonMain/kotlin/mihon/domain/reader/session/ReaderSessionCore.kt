package mihon.domain.reader.session

import mihon.domain.reader.ReaderDualPageFactReadPermit
import mihon.domain.reader.materialize.ReaderChapterMaterializeResult
import mihon.domain.reader.materialize.ReaderPageMaterializeEvent
import mihon.domain.reader.progress.ReaderProgressEffect
import mihon.domain.reader.progress.ReaderProgressPolicy
import mihon.domain.reader.progress.ReaderProgressSignal
import mihon.domain.reader.scheduler.ReaderEnqueueResult
import mihon.domain.reader.scheduler.ReaderRequestCancellation
import mihon.domain.reader.scheduler.ReaderRequestKey
import mihon.domain.reader.scheduler.ReaderRequestKind
import mihon.domain.reader.scheduler.ReaderRequestScheduler
import mihon.domain.reader.scheduler.ReaderSchedulePlan
import mihon.domain.reader.scheduler.ReaderScheduledRequest
import mihon.domain.reader.scheduler.ReaderSchedulerPolicy
import mihon.domain.reader.scheduler.ReaderSchedulerSnapshot

data class ReaderSessionCoreUpdate(
    val snapshot: ReaderSessionSnapshot,
    val effects: List<ReaderSessionEffect> = emptyList(),
    val schedulePlan: ReaderSchedulePlan? = null,
    val progressEffect: ReaderProgressEffect? = null,
)

/**
 * Canonical reader-session coordinator shared by platform runtimes.
 *
 * The core owns the authoritative session state, request ordering/generations, Retry semantics,
 * and settled progress decisions. Platforms execute the returned page-list and page-I/O work,
 * then publish its results back through the generation-checked methods below.
 */
class ReaderSessionCore(
    initialChapterId: ReaderChapterId,
    private val sessionId: String,
    private val requestScheduler: ReaderRequestScheduler = ReaderRequestScheduler(
        ReaderSchedulerPolicy.originalMihon(),
    ),
) {
    var snapshot: ReaderSessionSnapshot = ReaderSessionSnapshot.initial(initialChapterId)
        private set

    private var settlementSequence = 0L
    private var scheduledViewport: ScheduledViewport? = null

    private data class ScheduledViewport(
        val generation: Long,
        val visiblePageIds: Set<ReaderPageId>,
        val anchorPageId: ReaderPageId,
        val orderedPageIds: List<ReaderPageId>,
    )

    init {
        require(sessionId.isNotBlank()) { "sessionId must not be blank" }
    }

    fun openChapter(chapterId: ReaderChapterId): ReaderSessionCoreUpdate {
        scheduledViewport = null
        val schedulePlan = requestScheduler.moveTo(chapterId, currentPage = 0, pageCount = 0)
        val reduction = ReaderSessionReducer.reduce(snapshot, ReaderSessionIntent.OpenChapter(chapterId))
        snapshot = reduction.snapshot
        return ReaderSessionCoreUpdate(snapshot, reduction.effects, schedulePlan)
    }

    fun acceptChapterMaterialization(
        chapterId: ReaderChapterId,
        generation: Long,
        result: ReaderChapterMaterializeResult,
    ): ReaderSessionCoreUpdate {
        val intent = when (result) {
            is ReaderChapterMaterializeResult.Loaded -> ReaderSessionIntent.PageListLoaded(
                chapterId = chapterId,
                generation = generation,
                pages = result.pages,
            )
            is ReaderChapterMaterializeResult.Failed -> ReaderSessionIntent.PageListFailed(
                chapterId = chapterId,
                generation = generation,
                error = result.error,
            )
        }
        val reduction = ReaderSessionReducer.reduce(snapshot, intent)
        snapshot = reduction.snapshot
        return ReaderSessionCoreUpdate(snapshot, reduction.effects)
    }

    fun settleViewport(
        visiblePageIds: Set<ReaderPageId>,
        anchorPageId: ReaderPageId,
        wasRead: Boolean,
        recordProgress: Boolean = true,
    ): ReaderSessionCoreUpdate {
        val chapter = snapshot.activeChapter
        require(chapter.loadState is ReaderChapterLoadState.Loaded) {
            "Only a loaded chapter can settle a viewport"
        }
        require(visiblePageIds.isNotEmpty()) { "A settled viewport must contain a visible page" }
        require(anchorPageId in visiblePageIds) { "The anchor page must be visible" }
        require(visiblePageIds.all { pageId -> chapter.pages.any { it.id == pageId } }) {
            "Every visible page must belong to the active chapter page list"
        }

        val viewport = ScheduledViewport(
            snapshot.generation,
            visiblePageIds.toSet(),
            anchorPageId,
            chapter.pages.map(ReaderPageSession::id),
        )
        val schedulePlan = if (scheduledViewport == viewport) {
            null
        } else {
            requestScheduler.moveTo(
                chapterId = chapter.id,
                visiblePageIndices = visiblePageIds.map(ReaderPageId::sourcePageIndex),
                anchorPage = anchorPageId.sourcePageIndex,
                pageIndicesInOrder = chapter.pages.map { page -> page.id.sourcePageIndex },
            ).also { scheduledViewport = viewport }
        }
        val progressEffect = if (recordProgress) {
            settlementSequence++
            ReaderProgressPolicy.reduce(
                ReaderProgressSignal.ViewportSettled(
                    activeChapterId = chapter.id,
                    chapterId = chapter.id,
                    visiblePageIds = visiblePageIds,
                    totalPages = chapter.pages.size,
                    wasRead = wasRead,
                    sessionId = sessionId,
                    settlementSequence = settlementSequence,
                    pageIdsInOrder = chapter.pages.map { page -> page.id },
                ),
            )
        } else {
            null
        }
        return ReaderSessionCoreUpdate(snapshot, schedulePlan = schedulePlan, progressEffect = progressEffect)
    }

    fun retryPage(pageId: ReaderPageId): ReaderSessionCoreUpdate {
        val chapter = snapshot.activeChapter
        require(chapter.pages.any { it.id == pageId }) { "Retry page must belong to the active chapter" }
        snapshot = ReaderSessionReducer.reduce(
            snapshot,
            ReaderSessionIntent.RetryPage(
                pageId = pageId,
                generation = snapshot.generation,
            ),
        ).snapshot
        val schedulePlan = requestScheduler.retryInBusyWindow(pageId) ?: requestScheduler.retry(
            pageId,
            pageIndicesInOrder = chapter.pages.map { page -> page.id.sourcePageIndex },
        )
        return ReaderSessionCoreUpdate(snapshot, schedulePlan = schedulePlan)
    }

    /** Adds cache-only work for a retained adjacent chapter without changing the active snapshot. */
    fun enqueueAdjacentPage(pageId: ReaderPageId): ReaderEnqueueResult {
        require(pageId.chapterId != snapshot.activeChapter.id) {
            "Adjacent page work must not target the active chapter"
        }
        return requestScheduler.enqueue(pageId, ReaderRequestKind.ADJACENT_BACKGROUND)
    }

    /**
     * Enqueues one page for the dual page pairing and carries its capability token.
     *
     * The token belongs to this request: an ordinary request for the same page is a
     * different request without a token, so the pairing's own work stays separable
     * from the original reading work.
     */
    fun enqueueFactPage(
        pageId: ReaderPageId,
        factPermit: ReaderDualPageFactReadPermit? = null,
    ): ReaderEnqueueResult {
        require(snapshot.activeChapter.pages.any { it.id == pageId })
        return requestScheduler.enqueue(
            pageId,
            ReaderRequestKind.CURRENT_BACKGROUND,
            factPermit = factPermit,
        )
    }

    fun cancelFactPageRequest(key: ReaderRequestKey) {
        requestScheduler.cancelPending(key)
        requestScheduler.complete(key)
    }

    fun cancelChapterPageRequests(chapterId: ReaderChapterId): ReaderRequestCancellation =
        requestScheduler.cancelChapter(chapterId)

    fun acceptsPageRequest(jobKey: ReaderRequestKey): Boolean = requestScheduler.accepts(jobKey)

    /** Whether the request is still queued or running, not only whether it is running. */
    fun acceptsScheduledPageRequest(jobKey: ReaderRequestKey): Boolean =
        requestScheduler.acceptsScheduled(jobKey)

    /** Whether another request for the same page took the page over. */
    fun hasCurrentPageReplacement(pageId: ReaderPageId, excluding: ReaderRequestKey): Boolean =
        requestScheduler.hasCurrentReplacement(pageId, excluding)

    fun acceptPageMaterialization(
        request: ReaderScheduledRequest,
        event: ReaderPageMaterializeEvent,
    ): Boolean {
        if (!requestScheduler.accepts(request.jobKey)) return false
        if (snapshot.activeChapter.pages.none { it.id == request.pageId }) return false
        val intent = when (event) {
            ReaderPageMaterializeEvent.ResolvingImage -> ReaderSessionIntent.PageStateChanged(
                request.pageId,
                snapshot.generation,
                ReaderPageLoadState.ResolvingImage,
            )
            is ReaderPageMaterializeEvent.Downloading -> ReaderSessionIntent.PageContentChanged(
                pageId = request.pageId,
                generation = snapshot.generation,
                imageUrl = event.imageUrl,
                encodedPageRef = null,
                loadState = ReaderPageLoadState.Downloading(),
                encodedPageProvenance = null,
            )
            is ReaderPageMaterializeEvent.Ready -> ReaderSessionIntent.PageContentChanged(
                pageId = request.pageId,
                generation = snapshot.generation,
                imageUrl = event.imageUrl,
                encodedPageRef = event.encodedPageRef,
                loadState = ReaderPageLoadState.Ready,
                encodedPageProvenance = event.encodedPageProvenance,
            )
            is ReaderPageMaterializeEvent.Failed -> ReaderSessionIntent.PageStateChanged(
                request.pageId,
                snapshot.generation,
                ReaderPageLoadState.Error(event.error),
            )
        }
        snapshot = ReaderSessionReducer.reduce(snapshot, intent).snapshot
        return true
    }

    fun recoverPageAfterPartialDecodeFailure(
        pageId: ReaderPageId,
        generation: Long,
        attemptGeneration: Long,
        encodedPageRef: EncodedPageRef,
        encodedPageProvenance: ReaderEncodedPageProvenance.Partial,
    ): ReaderEnqueueResult? {
        if (generation != snapshot.generation) return null
        val page = snapshot.activeChapter.pages.firstOrNull { it.id == pageId } ?: return null
        if (
            page.attemptGeneration != attemptGeneration ||
            page.encodedPageRef != encodedPageRef ||
            page.encodedPageProvenance != encodedPageProvenance ||
            page.loadState !is ReaderPageLoadState.Ready
        ) {
            return null
        }
        snapshot = ReaderSessionReducer.reduce(
            snapshot,
            ReaderSessionIntent.PageContentChanged(
                pageId = pageId,
                generation = generation,
                imageUrl = page.imageUrl,
                encodedPageRef = null,
                loadState = ReaderPageLoadState.Queued,
                encodedPageProvenance = null,
            ),
        ).snapshot
        return requestScheduler.enqueue(
            pageId = pageId,
            kind = ReaderRequestKind.INTERACTIVE_VISIBLE,
            forceRefresh = true,
        )
    }

    fun pollNextPageRequest(): ReaderScheduledRequest? = requestScheduler.pollNext()

    fun completePageRequest(jobKey: ReaderRequestKey): Boolean = requestScheduler.complete(jobKey)

    fun schedulerSnapshot(): ReaderSchedulerSnapshot = requestScheduler.snapshot()

    fun close(): ReaderSessionCoreUpdate {
        scheduledViewport = null
        val schedulePlan = requestScheduler.moveTo(
            chapterId = snapshot.activeChapter.id,
            currentPage = 0,
            pageCount = 0,
        )
        return ReaderSessionCoreUpdate(snapshot, schedulePlan = schedulePlan)
    }
}
