package mihon.domain.reader.session

import mihon.domain.error.AppError
import mihon.domain.reader.materialize.ReaderChapterMaterializeResult
import mihon.domain.reader.materialize.ReaderPageMaterializeEvent
import mihon.domain.reader.scheduler.ReaderRequestKind
import mihon.domain.reader.scheduler.ReaderRequestScheduler
import mihon.domain.reader.scheduler.ReaderSchedulerPolicy
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ReaderSessionCoreTest {

    @Test
    fun `first rendered settlement preserves work already scheduled for the same native viewport`() {
        val chapterId = ReaderChapterId(92)
        val core = loadedCore(chapterId, pageCount = 17)
        val visible = ReaderPageId(chapterId, 16)
        core.settleViewport(setOf(visible), visible, wasRead = false, recordProgress = false)
        val visibleRequest = requireNotNull(core.pollNextPageRequest())
        val optional = core.enqueueFactPage(ReaderPageId(chapterId, 9))
        val optionalRequest = requireNotNull(optional.request)
        val rendered = core.settleViewport(setOf(visible), visible, wasRead = false)

        assertTrue(requireNotNull(rendered.progressEffect).isRead)
        assertNull(rendered.schedulePlan, "Unchanged native viewport must retain its original I/O window")
        assertTrue(
            core.acceptPageMaterialization(
                visibleRequest,
                ReaderPageMaterializeEvent.Downloading("https://example.test/16.png"),
            ),
        )
        assertTrue(core.completePageRequest(visibleRequest.jobKey))
        assertEquals(
            optionalRequest,
            core.pollNextPageRequest(),
            "The original queued optional request must survive the rendered settlement",
        )
        assertTrue(
            core.acceptPageMaterialization(
                optionalRequest,
                ReaderPageMaterializeEvent.Downloading("https://example.test/9.png"),
            ),
        )
    }

    @Test
    fun `retry restores the listed image address when the source provides no page address`() {
        val chapterId = ReaderChapterId(7)
        val pageId = ReaderPageId(chapterId, 0)
        val directImage = "https://example.test/chapter/5.webp"
        val core = core(chapterId)
        val generation = core.openChapter(chapterId).snapshot.generation
        core.acceptChapterMaterialization(
            chapterId,
            generation,
            ReaderChapterMaterializeResult.Loaded(
                listOf(ReaderPageDescriptor(sourcePageIndex = 0, imageUrl = directImage)),
            ),
        )
        core.settleViewport(setOf(pageId), pageId, wasRead = false)
        val request = requireNotNull(core.pollNextPageRequest())
        assertTrue(
            core.acceptPageMaterialization(
                request,
                ReaderPageMaterializeEvent.Downloading("partial:temporary-page"),
            ),
        )
        assertTrue(
            core.acceptPageMaterialization(
                request,
                ReaderPageMaterializeEvent.Failed(AppError.Network()),
            ),
        )
        assertTrue(core.completePageRequest(request.jobKey))

        core.retryPage(pageId)

        val page = core.snapshot.activeChapter.pages.single()
        assertEquals(directImage, page.imageUrl)
        assertEquals(ReaderPageLoadState.Queued, page.loadState)
        assertEquals(1L, page.attemptGeneration)
        assertTrue(requireNotNull(core.pollNextPageRequest()).forceRefresh)
    }

    @Test
    fun `layout-only viewport schedules visible image without recording progress`() {
        val chapterId = ReaderChapterId(91)
        val core = loadedCore(chapterId, pageCount = 3)
        val visible = ReaderPageId(chapterId, 1)

        val update = core.settleViewport(setOf(visible), visible, wasRead = false, recordProgress = false)

        assertNull(update.progressEffect)
        assertEquals(visible, requireNotNull(core.pollNextPageRequest()).pageId)
    }

    @Test
    fun `open publishes zero-page loading then stable page identities and per-page states`() {
        val chapterId = ReaderChapterId(7)
        val core = core(chapterId)

        val opening = core.openChapter(chapterId)

        assertInstanceOf(
            ReaderChapterLoadState.LoadingPageList::class.java,
            opening.snapshot.activeChapter.loadState,
        )
        assertTrue(opening.snapshot.activeChapter.pages.isEmpty())
        val load = opening.effects.filterIsInstance<ReaderSessionEffect.LoadPageList>().single()

        val loaded = core.acceptChapterMaterialization(
            chapterId = chapterId,
            generation = load.generation,
            result = ReaderChapterMaterializeResult.Loaded(
                listOf(
                    ReaderPageDescriptor(sourcePageIndex = 0, url = "/page/0"),
                    ReaderPageDescriptor(sourcePageIndex = 1, url = "/page/1"),
                ),
            ),
        ).snapshot

        val pageIds = loaded.activeChapter.pages.map(ReaderPageSession::id)
        assertEquals(listOf(ReaderPageId(chapterId, 0), ReaderPageId(chapterId, 1)), pageIds)
        assertEquals(
            listOf(ReaderPageLoadState.Queued, ReaderPageLoadState.Queued),
            loaded.activeChapter.pages.map(ReaderPageSession::loadState),
        )
        assertEquals(listOf(0L, 0L), loaded.activeChapter.pages.map(ReaderPageSession::attemptGeneration))

        core.settleViewport(
            visiblePageIds = setOf(pageIds.first()),
            anchorPageId = pageIds.first(),
            wasRead = false,
        )
        val request = requireNotNull(core.pollNextPageRequest())
        assertTrue(core.acceptPageMaterialization(request, ReaderPageMaterializeEvent.ResolvingImage))
        assertTrue(
            core.acceptPageMaterialization(
                request,
                ReaderPageMaterializeEvent.Ready(
                    imageUrl = "https://example.test/0.jpg",
                    encodedPageRef = EncodedPageRef("encoded:0"),
                ),
            ),
        )

        val ready = core.snapshot.activeChapter.pages.first()
        assertEquals(pageIds.first(), ready.id)
        assertEquals(ReaderPageLoadState.Ready, ready.loadState)
        assertEquals(EncodedPageRef("encoded:0"), ready.encodedPageRef)
        assertEquals(ReaderPageLoadState.Queued, core.snapshot.activeChapter.pages.last().loadState)
    }

    @Test
    fun `rapid viewport change promotes visible page and rejects the cancelled late result`() {
        val chapterId = ReaderChapterId(9)
        val core = loadedCore(chapterId, pageCount = 8)
        val firstPage = ReaderPageId(chapterId, 0)
        val farPage = ReaderPageId(chapterId, 6)

        core.settleViewport(setOf(firstPage), firstPage, wasRead = false)
        val staleVisible = requireNotNull(core.pollNextPageRequest())

        val moved = core.settleViewport(setOf(farPage), farPage, wasRead = false)

        assertTrue(staleVisible.jobKey in requireNotNull(moved.schedulePlan).cancelRequests)
        val promoted = requireNotNull(core.pollNextPageRequest())
        assertEquals(farPage, promoted.pageId)
        assertEquals(ReaderRequestKind.INTERACTIVE_VISIBLE, promoted.kind)
        assertTrue(
            !core.acceptPageMaterialization(
                staleVisible,
                ReaderPageMaterializeEvent.Ready("https://example.test/stale", EncodedPageRef("encoded:stale")),
            ),
        )
        assertEquals(ReaderPageLoadState.Queued, core.snapshot.activeChapter.pages.first().loadState)
        assertEquals(farPage, core.snapshot.activeChapter.pages[6].id)
    }

    @Test
    fun `settled viewport schedules only the upstream visible and nearby window`() {
        val chapterId = ReaderChapterId(10)
        val core = ReaderSessionCore(
            initialChapterId = chapterId,
            sessionId = "reader-upstream-window-test",
        )
        val opening = core.openChapter(chapterId)
        val generation = opening.effects.filterIsInstance<ReaderSessionEffect.LoadPageList>().single().generation
        core.acceptChapterMaterialization(
            chapterId,
            generation,
            ReaderChapterMaterializeResult.Loaded(
                List(180) { index -> ReaderPageDescriptor(index, url = "/page/$index") },
            ),
        )
        val firstPage = ReaderPageId(chapterId, 0)

        core.settleViewport(setOf(firstPage), firstPage, wasRead = false)

        val scheduled = buildList {
            while (true) {
                val request = core.pollNextPageRequest() ?: break
                add(request)
                core.completePageRequest(request.jobKey)
            }
        }
        assertEquals(listOf(0, 1, 2, 3, 4), scheduled.map { it.pageId.sourcePageIndex })
        assertTrue(scheduled.all { it.kind != ReaderRequestKind.CURRENT_BACKGROUND })
    }

    @Test
    fun `retry of a failed visible page can start when two speculative slots are waiting on its partner`() {
        val chapter = ReaderChapterId(38)
        val core = loadedCore(chapter, pageCount = 4, concurrency = 3)
        val left = ReaderPageId(chapter, 0)
        val right = ReaderPageId(chapter, 1)
        core.settleViewport(setOf(left, right), right, wasRead = false)
        val failed = requireNotNull(core.pollNextPageRequest())
        val partner = requireNotNull(core.pollNextPageRequest())
        val nearby = requireNotNull(core.pollNextPageRequest())
        core.acceptPageMaterialization(failed, ReaderPageMaterializeEvent.Failed(AppError.Network()))
        core.completePageRequest(failed.jobKey)
        val farther = requireNotNull(core.pollNextPageRequest())
        val plan = requireNotNull(core.retryPage(left).schedulePlan)
        val retry = requireNotNull(core.pollNextPageRequest()) { "Retry is blocked behind its own prefetch" }
        assertEquals(left, retry.pageId)
        assertTrue(retry.forceRefresh)
        assertEquals(setOf(farther.jobKey), plan.cancelRequests)
        assertTrue(core.acceptsPageRequest(partner.jobKey))
        assertTrue(core.acceptsPageRequest(nearby.jobKey))
        core.completePageRequest(retry.jobKey)
        assertEquals(farther.pageId, core.pollNextPageRequest()?.pageId)
    }

    @Test
    fun `slow retry replaces only its own execution and rejects late data without retiring the other page`() {
        val chapter = ReaderChapterId(37)
        val core = loadedCore(chapter, pageCount = 3, concurrency = 3)
        val left = ReaderPageId(chapter, 0)
        val right = ReaderPageId(chapter, 1)
        core.settleViewport(setOf(left, right), right, wasRead = false)
        val old = requireNotNull(core.pollNextPageRequest())
        val other = requireNotNull(core.pollNextPageRequest())
        val nearby = requireNotNull(core.pollNextPageRequest())
        val plan = requireNotNull(core.retryPage(left).schedulePlan)
        assertEquals(setOf(old.jobKey), plan.cancelRequests)
        assertTrue(core.acceptsPageRequest(other.jobKey))
        assertTrue(core.acceptsPageRequest(nearby.jobKey))
        assertFalse(core.acceptPageMaterialization(old, ReaderPageMaterializeEvent.Downloading("late")))
        val replacement = requireNotNull(core.pollNextPageRequest())
        assertEquals(left, replacement.pageId)
        assertTrue(replacement.forceRefresh)
        assertEquals(ReaderRequestKind.EXPLICIT_RETRY, replacement.kind)
        assertTrue(core.acceptPageMaterialization(other, ReaderPageMaterializeEvent.Downloading("current")))
        assertNull(core.settleViewport(setOf(left, right), right, wasRead = false).schedulePlan)
    }

    @Test
    fun `double retry advances only target attempt clears stale content and keeps force-refresh P0 work`() {
        val chapterId = ReaderChapterId(11)
        val pageId = ReaderPageId(chapterId, 0)
        val core = loadedCore(chapterId, pageCount = 2)
        core.settleViewport(setOf(pageId), pageId, wasRead = false)
        val initialRequest = requireNotNull(core.pollNextPageRequest())
        core.acceptPageMaterialization(
            initialRequest,
            ReaderPageMaterializeEvent.Ready(
                imageUrl = "https://example.test/stale.jpg",
                encodedPageRef = EncodedPageRef("encoded:stale"),
            ),
        )
        core.completePageRequest(initialRequest.jobKey)
        val stableGeneration = core.snapshot.generation
        val untouchedPage = core.snapshot.activeChapter.pages[1]

        val firstRetry = core.retryPage(pageId)
        val firstRequest = requireNotNull(core.pollNextPageRequest())
        val firstRetriedPage = core.snapshot.activeChapter.pages.first()

        assertEquals(pageId, firstRetriedPage.id)
        assertEquals(stableGeneration, core.snapshot.generation)
        assertEquals(1L, firstRetriedPage.attemptGeneration)
        assertEquals(null, firstRetriedPage.imageUrl)
        assertEquals(null, firstRetriedPage.encodedPageRef)
        assertEquals(ReaderPageLoadState.Queued, firstRetriedPage.loadState)
        assertEquals(untouchedPage, core.snapshot.activeChapter.pages[1])
        assertEquals(ReaderRequestKind.EXPLICIT_RETRY, firstRequest.kind)
        assertTrue(firstRequest.forceRefresh)
        assertEquals(firstRequest, requireNotNull(firstRetry.schedulePlan).requests.first())

        val secondRetry = core.retryPage(pageId)
        val secondRequest = requireNotNull(core.pollNextPageRequest())
        val secondRetriedPage = core.snapshot.activeChapter.pages.first()

        assertEquals(2L, secondRetriedPage.attemptGeneration)
        assertEquals(ReaderPageLoadState.Queued, secondRetriedPage.loadState)
        assertEquals(untouchedPage, core.snapshot.activeChapter.pages[1])
        assertTrue(firstRequest.jobKey in requireNotNull(secondRetry.schedulePlan).cancelRequests)
        assertEquals(ReaderRequestKind.EXPLICIT_RETRY, secondRequest.kind)
        assertTrue(secondRequest.forceRefresh)
        assertEquals(secondRequest, secondRetry.schedulePlan.requests.first())
    }

    @Test
    fun `adjacent background work uses P4 and an active viewport preempts it with P0`() {
        val currentChapterId = ReaderChapterId(13)
        val adjacentPageId = ReaderPageId(ReaderChapterId(14), 0)
        val currentPageId = ReaderPageId(currentChapterId, 0)
        val core = loadedCore(currentChapterId, pageCount = 2)

        val enqueued = core.enqueueAdjacentPage(adjacentPageId)
        val background = requireNotNull(core.pollNextPageRequest())

        assertEquals(ReaderRequestKind.ADJACENT_BACKGROUND, requireNotNull(enqueued.request).kind)
        assertEquals(adjacentPageId, background.pageId)
        assertTrue(core.acceptsPageRequest(background.jobKey))

        val moved = core.settleViewport(setOf(currentPageId), currentPageId, wasRead = false)
        val visible = requireNotNull(core.pollNextPageRequest())

        assertTrue(background.jobKey in requireNotNull(moved.schedulePlan).cancelRequests)
        assertFalse(core.acceptsPageRequest(background.jobKey))
        assertEquals(currentPageId, visible.pageId)
        assertEquals(ReaderRequestKind.INTERACTIVE_VISIBLE, visible.kind)
    }

    @Test
    fun `cancelling an adjacent chapter removes its active and pending requests only`() {
        val currentChapterId = ReaderChapterId(15)
        val adjacentChapterId = ReaderChapterId(16)
        val core = loadedCore(currentChapterId, pageCount = 1)
        core.enqueueAdjacentPage(ReaderPageId(adjacentChapterId, 0))
        core.enqueueAdjacentPage(ReaderPageId(adjacentChapterId, 1))
        val active = requireNotNull(core.pollNextPageRequest())

        val cancelled = core.cancelChapterPageRequests(adjacentChapterId)

        assertEquals(setOf(active.jobKey), cancelled.cancelRequests)
        assertEquals(1, cancelled.discardRequests.size)
        assertTrue(cancelled.discardRequests.all { it.chapterId == adjacentChapterId })
        assertFalse(core.acceptsPageRequest(active.jobKey))
        assertEquals(null, core.pollNextPageRequest())
    }

    private fun loadedCore(chapterId: ReaderChapterId, pageCount: Int, concurrency: Int = 1): ReaderSessionCore {
        val core = core(chapterId, concurrency)
        val opening = core.openChapter(chapterId)
        val generation = opening.effects.filterIsInstance<ReaderSessionEffect.LoadPageList>().single().generation
        core.acceptChapterMaterialization(
            chapterId,
            generation,
            ReaderChapterMaterializeResult.Loaded(
                List(pageCount) { index -> ReaderPageDescriptor(index, url = "/page/$index") },
            ),
        )
        return core
    }

    private fun core(chapterId: ReaderChapterId, concurrency: Int = 1) = ReaderSessionCore(
        initialChapterId = chapterId,
        sessionId = "reader-session-test",
        requestScheduler = ReaderRequestScheduler(
            ReaderSchedulerPolicy(nearbyForward = 2, nearbyBackward = 0, maxConcurrentRequests = concurrency),
        ),
    )
}
