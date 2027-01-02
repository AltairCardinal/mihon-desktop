package mihon.domain.reader

import mihon.domain.reader.session.ReaderPageId
import kotlin.math.abs

/** Original encoded coordinates for the normalized, theme-independent left and right edges. */
data class ReaderSpreadSamplingPlan(
    val left: List<Pair<Int, Int>>,
    val right: List<Pair<Int, Int>>,
)

/** Samples are straight-alpha sRGB ARGB values before fixed white-background composition. */
@ConsistentCopyVisibility
data class ReaderSpreadEdgeSamples internal constructor(
    val left: List<Int>,
    val right: List<Int>,
    internal val leftProfile: ReaderSeamProfile?,
    internal val rightProfile: ReaderSeamProfile?,
) {
    constructor(left: List<Int>, right: List<Int>) : this(left, right, null, null)

    init {
        require(left.size == SharedSpreadMatching.SAMPLE_POINTS && right.size == SharedSpreadMatching.SAMPLE_POINTS)
    }
}

data class ReaderSpreadCandidate(val first: ReaderPageId, val second: ReaderPageId, val distance: Double)

/** Shared sampling, continuity scoring and complete-candidate selection policy. */
object SharedSpreadMatching {
    const val SAMPLE_POINTS = 50

    fun plan(
        rawWidth: Int,
        rawHeight: Int,
        orientation: ReaderImageOrientation = ReaderImageOrientation.NORMAL,
    ): ReaderSpreadSamplingPlan? {
        if (rawWidth <= 0 || rawHeight <= 0) return null
        val size = orientation.orientedSize(rawWidth, rawHeight)
        if (size.width >= size.height) return null
        fun edge(x: Int) = List(SAMPLE_POINTS) { index ->
            val y = (index.toLong() * size.height / SAMPLE_POINTS).toInt()
            orientation.sourcePixel(x, y, rawWidth, rawHeight)
        }
        return ReaderSpreadSamplingPlan(
            edge(minOf(2, size.width - 1)),
            edge(maxOf(0, size.width - 3)),
        )
    }

    fun normalizeSample(argb: Int): Int {
        val alpha = argb ushr 24
        fun channel(shift: Int) = (((argb ushr shift) and 255) * alpha + 255 * (255 - alpha) + 127) / 255
        return (255 shl 24) or (channel(16) shl 16) or (channel(8) shl 8) or channel(0)
    }

    fun score(earlier: ReaderSpreadEdgeSamples, later: ReaderSpreadEdgeSamples, direction: ReaderDirection): Double? {
        require(direction != ReaderDirection.VERTICAL)
        val first = if (direction == ReaderDirection.RTL) earlier.left else earlier.right
        val second = if (direction == ReaderDirection.RTL) later.right else later.left
        val a = IntArray(SAMPLE_POINTS)
        val b = IntArray(SAMPLE_POINTS)
        var total = 0
        for (index in 0 until SAMPLE_POINTS) {
            val x = normalizeSample(first[index])
            val y = normalizeSample(second[index])
            a[index] = x
            b[index] = y
            total += abs(red(x) - red(y)) + abs(green(x) - green(y)) + abs(blue(x) - blue(y))
            // Unread terms cannot save the direct score. Only a full original plan has
            // independent regional evidence, and it must never displace a valid RGB distance.
            if (total >= COLOR_THRESHOLD * SAMPLE_POINTS) {
                val firstProfile = if (direction == ReaderDirection.RTL) earlier.leftProfile else earlier.rightProfile
                val secondProfile = if (direction == ReaderDirection.RTL) later.rightProfile else later.leftProfile
                if (firstProfile == null || secondProfile == null) return null
                val agreement = firstProfile.agreement(secondProfile, first, second) ?: return null
                // The largest accepted integer RGB sum is threshold * N - 1. Keep structural
                // matches in the unused half-step above it, ordered by decreasing agreement.
                return COLOR_THRESHOLD - agreement / (2 * SAMPLE_POINTS)
            }
        }
        val distance = total.toDouble() / SAMPLE_POINTS
        if (bright(a) && bright(b)) return null
        if (dark(a) && dark(b)) return null
        if (variance(a) < MIN_EDGE_VARIANCE && variance(b) < MIN_EDGE_VARIANCE) return null
        return distance
    }

    fun select(
        orderedPages: List<ReaderPageId>,
        candidates: Collection<ReaderSpreadCandidate>,
        forcedSinglePages: Set<ReaderPageId> = emptySet(),
        enabled: Boolean = true,
    ): Set<Pair<ReaderPageId, ReaderPageId>> {
        if (!enabled) return emptySet()
        require(orderedPages.distinct().size == orderedPages.size)
        require(orderedPages.map { it.chapterId }.distinct().size <= 1)
        val indices = orderedPages.withIndex().associate { it.value to it.index }
        val valid = candidates.filter { candidate ->
            val first = indices[candidate.first]
            val second = indices[candidate.second]
            first != null && second != null && first > 0 && second == first + 1 &&
                candidate.first !in forcedSinglePages && candidate.second !in forcedSinglePages &&
                candidate.distance.isFinite() && candidate.distance >= 0 && candidate.distance < COLOR_THRESHOLD
        }.groupBy { indices.getValue(it.first) }.mapValues { (_, values) -> values.minOf { it.distance } }
        return buildSet {
            var start = 1
            while (start + 1 < orderedPages.size) {
                if (orderedPages[start] in forcedSinglePages) {
                    start++
                    continue
                }
                val near = valid[start]
                val later = valid[start + 1]
                if (later != null && (near == null || later < near)) {
                    // Commit the orphan and its reservation together. A farther edge cannot undo it.
                    add(orderedPages[start + 1] to orderedPages[start + 2])
                    start += 3
                } else {
                    if (near != null) add(orderedPages[start] to orderedPages[start + 1])
                    start += if (orderedPages[start + 1] in forcedSinglePages) 1 else 2
                }
            }
        }
    }

    private const val COLOR_THRESHOLD = 30.0
    private const val MIN_EDGE_VARIANCE = 100.0
    private fun red(color: Int) = (color ushr 16) and 255
    private fun green(color: Int) = (color ushr 8) and 255
    private fun blue(color: Int) = color and 255
    private fun bright(edge: IntArray) =
        edge.count { minOf(red(it), green(it), blue(it)) > 220 } >= SAMPLE_POINTS * 0.8
    private fun dark(edge: IntArray) = edge.count { maxOf(red(it), green(it), blue(it)) < 50 } >= SAMPLE_POINTS * 0.8
    private fun variance(edge: IntArray): Double {
        val luminances = DoubleArray(SAMPLE_POINTS) { index ->
            val color = edge[index]
            0.299 * red(color) + 0.587 * green(color) + 0.114 * blue(color)
        }
        val mean = luminances.average()
        return luminances.sumOf { it * it } / SAMPLE_POINTS - mean * mean
    }
}
