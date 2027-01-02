package mihon.domain.reader

import mihon.domain.reader.session.ReaderPageId

sealed interface ReaderPageAnalysisEvidence {
    data object NotAnalyzed : ReaderPageAnalysisEvidence
    data class Computed(
        val content: ReaderDualPageContentIdentity,
        val fact: ReaderPageFact,
        val algorithmVersion: Int = ReaderOriginalPageSampling.ALGORITHM_VERSION,
        val hasMarginDetail: Boolean = false,
    ) : ReaderPageAnalysisEvidence
    data class RetryableFailure(
        val content: ReaderDualPageContentIdentity,
        val reason: ReaderAnalysisFailure,
    ) : ReaderPageAnalysisEvidence
}

enum class ReaderAnalysisFailure { READ, CANCELLED, RESOURCE, UNSUPPORTED, PAIRING_RESTORE }

sealed interface ReaderEdgeAnalysisEvidence {
    data object NotAnalyzed : ReaderEdgeAnalysisEvidence
    data class Computed(
        val first: ReaderDualPageContentIdentity,
        val second: ReaderDualPageContentIdentity,
        val score: Double?,
        val algorithmVersion: Int = ReaderOriginalPageSampling.ALGORITHM_VERSION,
        val marginContinuity: Boolean = false,
    ) : ReaderEdgeAnalysisEvidence
    data class RetryableFailure(
        val first: ReaderDualPageContentIdentity,
        val second: ReaderDualPageContentIdentity,
        val failures: Map<ReaderPageId, ReaderAnalysisFailure>,
    ) : ReaderEdgeAnalysisEvidence
}

data class ReaderPairingSettings(
    val direction: ReaderDirection,
    val automatic: Boolean,
    val forcedSinglePages: Set<ReaderPageId> = emptySet(),
    val manualPairStarts: Set<Int> = emptySet(),
    val openingMode: ReaderChapterOpeningMode = ReaderChapterOpeningMode.AUTO,
    val manualRevision: Long = 0,
)

enum class ReaderPairingFactKind { DIMENSIONS, ORIGINAL_ANALYSIS, EDGE_SAMPLES, PAIRING_RULES }
data class ReaderPairingFactNeed(
    val pageId: ReaderPageId,
    val kind: ReaderPairingFactKind,
    val secondPageId: ReaderPageId? = null,
)

sealed interface ReaderPairingCertification {
    data class Certified(val segment: ReaderCertifiedPairingSegment) : ReaderPairingCertification
    data class NeedFacts(
        val facts: Set<ReaderPairingFactNeed>,
        val continuationFirstIndex: Int,
        val scanSteps: Int,
    ) : ReaderPairingCertification
    data class RetryableBlocked(
        val failures: Map<ReaderPageId, ReaderAnalysisFailure>,
        val facts: Set<ReaderPairingFactNeed>,
        val continuationFirstIndex: Int,
        val scanSteps: Int,
    ) : ReaderPairingCertification
}

/** The physical-content references touched by one finite certification pass. */
data class ReaderPairingCertificationTrace(
    val certification: ReaderPairingCertification,
    val dependentPageIds: Set<ReaderPageId>,
)

/** Immutable proof dependencies, not an exposure history or a persisted byte identity. */
class ReaderCertifiedPairingSegment internal constructor(
    val unit: ReaderDualPageUnit,
    val firstIndex: Int,
    val scanSteps: Int,
    private val generation: Long,
    private val pageListRevision: Long,
    private val pages: List<ReaderPageId>,
    private val settings: ReaderPairingSettings,
    private val content: Map<ReaderPageId, ReaderDualPageContentIdentity>,
    private val dimensions: Map<ReaderPageId, ReaderPageFact>,
    private val analyses: Map<ReaderPageId, ReaderPageAnalysisEvidence.Computed>,
    private val edges: Map<Pair<ReaderPageId, ReaderPageId>, ReaderEdgeAnalysisEvidence.Computed>,
) {
    val dependentPageIds: Set<ReaderPageId> get() = content.keys

    fun isCurrent(
        identity: ReaderDualPageIdentity,
        settings: ReaderPairingSettings,
        owner: ReaderSpreadSamplesOwner,
        headers: Map<ReaderPageId, ReaderPageFact>,
    ): Boolean {
        if (owner.isClosed) return false
        if (identity.generation != generation || identity.pageListRevision != pageListRevision ||
            identity.pageIds != pages || settings != this.settings
        ) {
            return false
        }
        val current = identity.content.associateBy { it.pageId }
        if (content.any { (page, value) -> current[page] != value }) return false
        if (dimensions.any { (page, value) ->
                effectiveFact(owner, headers, page)?.copy(sideHint = ReaderPageSideHint.UNKNOWN) != value
            }
        ) {
            return false
        }
        if (analyses.any { (page, value) -> owner.pageAnalysis(page) != value }) return false
        return edges.all { (pair, value) -> owner.edgeAnalysis(pair.first, pair.second, settings.direction) == value }
    }
}

internal fun effectiveFact(
    owner: ReaderSpreadSamplesOwner,
    headers: Map<ReaderPageId, ReaderPageFact>,
    page: ReaderPageId,
    reads: ReaderPairingReadSet? = null,
): ReaderPageFact? {
    val evidence = owner.pageAnalysis(page)
    reads?.record(ReaderPairingReadKey.Analysis(page), ReaderPairingReadValue.Analysis(evidence))
    val computed = (evidence as? ReaderPageAnalysisEvidence.Computed)?.fact
    if (computed != null) return computed
    // The header is consulted only when the analysis is not computed, and that
    // conditional read is part of the observed input.
    val header = headers[page]
    reads?.record(ReaderPairingReadKey.Header(page), ReaderPairingReadValue.Header(header))
    return header
}

/** Width/height already include EXIF normalization; only the user's rotation is classified here. */
internal fun ReaderPageFact.hasOriginalGeometry(): Boolean = width > 0 && height > 0 && state == when (
    classifyPage(width, height, rotation)
) {
    PageLayout.PORTRAIT -> ReaderPageFactState.PORTRAIT
    PageLayout.SPREAD -> ReaderPageFactState.SPREAD
    PageLayout.UNKNOWN -> ReaderPageFactState.UNKNOWN
}

/** Conservative finite-entry proof. It never lets the requested location select a different pair. */
object ReaderPairingCertifier {
    fun certify(
        identity: ReaderDualPageIdentity,
        headers: Map<ReaderPageId, ReaderPageFact>,
        owner: ReaderSpreadSamplesOwner,
        settings: ReaderPairingSettings,
        target: ReaderPageId,
    ): ReaderPairingCertification = certifyWithDependencies(identity, headers, owner, settings, target)
        .certification

    fun certifyWithDependencies(
        identity: ReaderDualPageIdentity,
        headers: Map<ReaderPageId, ReaderPageFact>,
        owner: ReaderSpreadSamplesOwner,
        settings: ReaderPairingSettings,
        target: ReaderPageId,
    ): ReaderPairingCertificationTrace = certifyCapturing(identity, headers, owner, settings, target, null)

    /**
     * The same certification, additionally recording every value it reads.
     *
     * The recorder has no effect on the result; it exists so a reuse decision
     * can compare the complete observed input instead of guessing from page
     * sets, global revisions or hashes.
     */
    internal fun certifyCapturing(
        identity: ReaderDualPageIdentity,
        headers: Map<ReaderPageId, ReaderPageFact>,
        owner: ReaderSpreadSamplesOwner,
        settings: ReaderPairingSettings,
        target: ReaderPageId,
        reads: ReaderPairingReadSet?,
    ): ReaderPairingCertificationTrace {
        require(settings.direction != ReaderDirection.VERTICAL)
        check(!owner.isClosed)
        require(owner.identity == identity)
        reads?.record(ReaderPairingReadKey.Identity, ReaderPairingReadValue.Identity(identity))
        reads?.record(ReaderPairingReadKey.Settings, ReaderPairingReadValue.Settings(settings.snapshotCopy()))
        val pages = identity.pageIds
        val targetIndex = pages.indexOf(target)
        require(targetIndex >= 0)
        val contents = identity.content.associateBy { it.pageId }
        val needs = linkedSetOf<ReaderPairingFactNeed>()
        val failures = linkedMapOf<ReaderPageId, ReaderAnalysisFailure>()
        val dimensions = linkedMapOf<ReaderPageId, ReaderPageFact>()
        val analyses = linkedMapOf<ReaderPageId, ReaderPageAnalysisEvidence.Computed>()
        val edges = linkedMapOf<Pair<ReaderPageId, ReaderPageId>, ReaderEdgeAnalysisEvidence.Computed>()
        fun dependencyPageIds(): Set<ReaderPageId> = buildSet {
            addAll(dimensions.keys)
            addAll(analyses.keys)
            edges.keys.forEach { (first, second) ->
                add(first)
                add(second)
            }
            needs.forEach { need ->
                add(need.pageId)
                need.secondPageId?.let(::add)
            }
        }
        fun dimension(index: Int): ReaderPageFact? {
            val page = pages.getOrNull(index) ?: return null
            val fact = effectiveFact(owner, headers, page, reads)
            reads?.record(
                ReaderPairingReadKey.Dimension(page),
                ReaderPairingReadValue.Dimension(fact?.copy(sideHint = ReaderPageSideHint.UNKNOWN)),
            )
            if (fact == null || !fact.hasOriginalGeometry() ||
                fact.rotation != contents.getValue(page).rotation ||
                fact.sourceOrientation != contents.getValue(page).sourceOrientation
            ) {
                val unavailable = owner.pageAnalysis(page) as? ReaderPageAnalysisEvidence.RetryableFailure
                if (unavailable != null) {
                    reads?.record(
                        ReaderPairingReadKey.Analysis(page),
                        ReaderPairingReadValue.Analysis(unavailable),
                    )
                    failures[page] = unavailable.reason
                } else if (fact?.state == ReaderPageFactState.FAILED) {
                    failures[page] = ReaderAnalysisFailure.READ
                }
                needs += ReaderPairingFactNeed(page, ReaderPairingFactKind.DIMENSIONS)
                return null
            }
            dimensions[page] = fact.copy(sideHint = ReaderPageSideHint.UNKNOWN)
            return fact
        }
        fun side(index: Int): ReaderPageSideHint {
            val page = pages[index]
            val evidence = owner.pageAnalysis(page)
            reads?.record(ReaderPairingReadKey.Analysis(page), ReaderPairingReadValue.Analysis(evidence))
            return when (evidence) {
                is ReaderPageAnalysisEvidence.Computed -> {
                    analyses[page] = evidence
                    evidence.fact.sideHint
                }
                is ReaderPageAnalysisEvidence.RetryableFailure -> {
                    failures[page] = evidence.reason
                    needs += ReaderPairingFactNeed(page, ReaderPairingFactKind.ORIGINAL_ANALYSIS)
                    ReaderPageSideHint.UNKNOWN
                }
                ReaderPageAnalysisEvidence.NotAnalyzed -> {
                    needs += ReaderPairingFactNeed(page, ReaderPairingFactKind.ORIGINAL_ANALYSIS)
                    ReaderPageSideHint.UNKNOWN
                }
            }
        }
        fun resolvedSide(index: Int): ReaderPageSideHint? {
            val page = pages[index]
            val evidence = owner.pageAnalysis(page)
            reads?.record(ReaderPairingReadKey.Analysis(page), ReaderPairingReadValue.Analysis(evidence))
            val computed = evidence as? ReaderPageAnalysisEvidence.Computed ?: return null
            analyses[page] = computed
            return computed.fact.sideHint
        }
        fun edge(a: ReaderPageId, b: ReaderPageId): ReaderEdgeAnalysisEvidence.Computed? {
            val evidence = owner.edgeAnalysis(a, b, settings.direction)
            reads?.record(
                ReaderPairingReadKey.Edge(a, b, settings.direction),
                ReaderPairingReadValue.Edge(evidence),
            )
            return when (evidence) {
                is ReaderEdgeAnalysisEvidence.Computed -> {
                    edges[a to b] = evidence
                    evidence
                }
                is ReaderEdgeAnalysisEvidence.RetryableFailure -> {
                    failures.putAll(evidence.failures)
                    needs += ReaderPairingFactNeed(a, ReaderPairingFactKind.EDGE_SAMPLES, b)
                    null
                }
                ReaderEdgeAnalysisEvidence.NotAnalyzed -> {
                    needs += ReaderPairingFactNeed(a, ReaderPairingFactKind.EDGE_SAMPLES, b)
                    null
                }
            }
        }
        fun marginContinuity(index: Int, veto: Int): Boolean {
            // resolvedSide already recorded the vetoing analysis. Reject a weak margin
            // before asking for its neighbour, even if the edge happens to be cached.
            val vetoing = analyses.getValue(pages[veto])
            if (!vetoing.hasMarginDetail) return false
            val other = if (index == veto) index + 1 else index
            if (pages[other] !in analyses) side(other)
            val partner = analyses[pages[other]] ?: return false
            // Two opposite vetoes point at the same seam. Either weak profile
            // disproves continuity even when the two originals were never co-resident.
            if (partner.fact.sideHint != ReaderPageSideHint.UNKNOWN &&
                partner.fact.sideHint != vetoing.fact.sideHint && !partner.hasMarginDetail
            ) {
                return false
            }
            return edge(pages[index], pages[index + 1])?.marginContinuity == true
        }
        val scan = ReaderCanonicalPairingScan(
            pages,
            ::dimension,
            ::side,
            settings.direction,
            settings.forcedSinglePages,
            settings.manualPairStarts,
            settings.openingMode,
            settings.automatic,
            ::resolvedSide,
            ::marginContinuity,
        ) { a, b -> edge(a, b)?.score }
        data class State(val index: Int, val opening: Boolean, val reserved: Boolean)
        val memo = mutableMapOf<State, ReaderDualPageUnit?>()
        var steps = 0
        fun targetUnit(initial: ReaderPairingScanCursor): ReaderDualPageUnit? {
            var cursor = initial
            val path = mutableListOf<State>()
            var result: ReaderDualPageUnit? = null
            while (cursor.index <= targetIndex) {
                val key = State(cursor.index, cursor.opening, cursor.reservedStart == cursor.index)
                if (memo.containsKey(key)) {
                    result = memo[key]
                    break
                }
                path += key
                val next = scan.step(
                    cursor.copy(reservedStart = if (key.reserved) cursor.index else -1),
                    includeSingleUnit = cursor.index == targetIndex,
                    includePairUnit = cursor.index + 1 >= targetIndex,
                )
                steps++
                if (next.unit != null && target in next.unit.pageIds) {
                    result = next.unit
                    break
                }
                cursor = next.next
            }
            path.forEach { memo[it] = result }
            return result
        }
        val targetFact = dimension(targetIndex)
        if (targetFact == null) {
            val certification = if (failures.isEmpty()) {
                ReaderPairingCertification.NeedFacts(needs.toSet(), targetIndex, steps)
            } else {
                ReaderPairingCertification.RetryableBlocked(failures.toMap(), needs.toSet(), targetIndex, steps)
            }
            return ReaderPairingCertificationTrace(certification, dependencyPageIds())
        }
        // A wide target cannot be paired, and a forced target is a hard boundary:
        // `allowed()` rejects every pair that touches it, so the real scan can
        // only make it a single page unit whose reason is one of the real reason
        // priorities. Both cases can be decided at the target itself, so the
        // scan starts there and the certificate depends on the target's own facts
        // instead of the left neighbour, whose analysis cannot change the unit.
        val isolatedSpread = targetFact.state == ReaderPageFactState.SPREAD || target in settings.forcedSinglePages
        var first = if (isolatedSpread) targetIndex else maxOf(0, targetIndex - 2)
        fun certified(unit: ReaderDualPageUnit): ReaderPairingCertificationTrace {
            val used = dimensions.keys + analyses.keys + edges.keys.flatMap { listOf(it.first, it.second) }
            val segment = ReaderCertifiedPairingSegment(
                unit,
                first,
                steps,
                identity.generation,
                identity.pageListRevision,
                pages.toList(),
                settings.copy(
                    forcedSinglePages = settings.forcedSinglePages.toSet(),
                    manualPairStarts = settings.manualPairStarts.toSet(),
                ),
                used.associateWith(contents::getValue),
                dimensions.toMap(),
                analyses.toMap(),
                edges.toMap(),
            )
            return ReaderPairingCertificationTrace(
                ReaderPairingCertification.Certified(segment),
                segment.dependentPageIds,
            )
        }
        while (true) {
            val entries = if (first == 0) {
                listOf(ReaderPairingScanCursor(0, true))
            } else if (isolatedSpread) {
                listOf(ReaderPairingScanCursor(first, true), ReaderPairingScanCursor(first, false))
            } else {
                buildList {
                    // A real scan reaches page 1 only through a single page 0, which
                    // keeps the opening flag, so the "opening = false" state at page 1
                    // is unreachable and does not belong in the proof.
                    for (opening in if (first == 1) listOf(true) else listOf(true, false)) {
                        add(ReaderPairingScanCursor(first, opening))
                        // A reserved entry means "the left neighbour already emitted a
                        // single page and reserved this index". Only the step at
                        // "first - 1" can create that reservation, and only when it may
                        // pair away a page. A forced single page is a hard boundary,
                        // so the reservation cannot exist and the entry is unreachable.
                        // Keeping it would let an entry that no real scan needs request
                        // an edge and hold the target pending for a fact that cannot
                        // change it.
                        if (first > 1 && pages[first - 1] !in settings.forcedSinglePages &&
                            pages[first] !in settings.forcedSinglePages
                        ) {
                            add(ReaderPairingScanCursor(first, opening, first))
                        }
                    }
                    // The "(first + 1)" entry means "first was already paired away by
                    // its left neighbour". A forced single page is a hard boundary:
                    // `allowed()` rejects any pair that touches it, so the real scan
                    // can never consume `first` that way and the entry is unreachable.
                    // Keeping it would let an entry that no real scan needs request an
                    // edge and hold the target pending for a fact that cannot change it.
                    if (pages[first - 1] !in settings.forcedSinglePages &&
                        pages[first] !in settings.forcedSinglePages
                    ) {
                        add(ReaderPairingScanCursor(first + 1, false))
                    }
                }
            }
            val candidates = entries.map(::targetUnit)
            if (failures.isNotEmpty()) {
                return ReaderPairingCertificationTrace(
                    ReaderPairingCertification.RetryableBlocked(failures.toMap(), needs.toSet(), first, steps),
                    dependencyPageIds(),
                )
            }
            if (needs.isNotEmpty()) {
                return ReaderPairingCertificationTrace(
                    ReaderPairingCertification.NeedFacts(needs.toSet(), first, steps),
                    dependencyPageIds(),
                )
            }
            val unit = candidates.firstOrNull()
            if (unit != null && candidates.all { it == unit }) {
                return certified(unit)
            }
            // A boundary proof is needed only after complete finite entries actually disagree.
            // Its reads are real dependencies; no tentative manual-cache reads are rolled back.
            if (first > 0 && !scan.allowed(first - 1)) {
                if (failures.isNotEmpty()) {
                    return ReaderPairingCertificationTrace(
                        ReaderPairingCertification.RetryableBlocked(
                            failures.toMap(),
                            needs.toSet(),
                            first,
                            steps,
                        ),
                        dependencyPageIds(),
                    )
                }
                if (needs.isNotEmpty()) {
                    return ReaderPairingCertificationTrace(
                        ReaderPairingCertification.NeedFacts(needs.toSet(), first, steps),
                        dependencyPageIds(),
                    )
                }
                val normal = listOf(true, false).map { targetUnit(ReaderPairingScanCursor(first, it)) }
                val agreed = normal.firstOrNull()
                if (agreed != null && normal.all { it == agreed }) return certified(agreed)
            }
            check(first > 0) { "The actual chapter entry must have one deterministic target unit" }
            first--
        }
    }
}
