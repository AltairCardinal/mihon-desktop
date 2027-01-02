package mihon.domain.reader

import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Immutable evidence from the existing 3 × 48 side and 50 spine pixels. A missing profile only
 * disables the fallback, including for legacy edge-only callers. No image or pixel list is retained.
 */
internal class ReaderSeamProfile private constructor(
    private val values: ByteArray,
    private val bright: Boolean,
    private val dark: Boolean,
) {
    // A necessary condition on just the vetoing page. Weak margins can still stop a
    // partial scan without requiring any original analysis of the adjacent page.
    fun hasMarginDetail(): Boolean = transitions(null, 0, ROWS) && transitions(null, ROWS, SPINE)

    // Independent of distance ranking. A shifted correlation or a matching frame line
    // alone cannot reverse a page side. Both grids must show aligned, distributed strokes.
    fun continuesAcrossMargin(other: ReaderSeamProfile): Boolean =
        transitions(other, 0, ROWS) && transitions(other, ROWS, SPINE)

    private fun transitions(other: ReaderSeamProfile?, start: Int, size: Int): Boolean {
        var aligned = 0
        var opposed = 0
        var quarters = 0
        for (offset in 0 until size - 1) {
            val i = start + offset
            val first = values[i + 1] - values[i]
            if (abs(first) < MARGIN_CHANGE) continue
            if (other != null) {
                val second = other.values[i + 1] - other.values[i]
                if (abs(second) < MARGIN_CHANGE) continue
                if ((first < 0) != (second < 0)) {
                    opposed++
                    continue
                }
            }
            aligned++
            quarters = quarters or (1 shl (offset * 4 / (size - 1)))
        }
        return aligned >= 8 && quarters.countOneBits() >= 3 && aligned >= 3 * opposed
    }

    fun agreement(other: ReaderSeamProfile, first: List<Int>, second: List<Int>): Double? {
        if ((bright && other.bright) || (dark && other.dark)) return null
        // The two grids have slightly different pitches. Require both to agree on a single
        // vertical displacement (about 2% of page height), never a free match per panel.
        var best = 0.0
        for (shift in -1..1) {
            val band = correlation(other, 0, ROWS, shift, false)
            if (band < MIN_CORRELATION) continue
            val spine = correlation(other, ROWS, SPINE, shift, false)
            if (spine < MIN_CORRELATION) continue
            val bandChanges = correlation(other, 0, ROWS, shift, true)
            val spineChanges = correlation(other, ROWS, SPINE, shift, true)
            if (bandChanges < 0.0 || spineChanges < 0.0 || bandChanges + spineChanges < .30) continue
            val agreement = .35 * (band + spine) + .15 * (bandChanges + spineChanges) - .06 * abs(shift)
            if (agreement >= .50 && agreement > best && compatibleTint(first, second, shift)) best = agreement
        }
        return if (best > 0.0) best.coerceAtMost(1.0) else null
    }

    // Removing the common brightness change per row allows paper fade. Taking absolute
    // residuals before summing prevents alternating opposite hues from cancelling.
    private fun compatibleTint(first: List<Int>, second: List<Int>, shift: Int): Boolean {
        var total = 0
        val limit = MAX_TINT * (SPINE - abs(shift))
        for (i in maxOf(0, -shift) until SPINE - maxOf(0, shift)) {
            val a = opaque(first[i])
            val b = opaque(second[i + shift])
            val dr = (a ushr 16 and 255) - (b ushr 16 and 255)
            val dg = (a ushr 8 and 255) - (b ushr 8 and 255)
            val db = (a and 255) - (b and 255)
            total += maxOf(abs(dr - dg), abs(db - dg))
            if (total > limit) return false
        }
        return true
    }

    private fun correlation(other: ReaderSeamProfile, start: Int, size: Int, shift: Int, changes: Boolean): Double {
        var x = start + maxOf(0, -shift)
        var y = start + maxOf(0, shift)
        val n = size - abs(shift) - if (changes) 1 else 0
        var sx = 0
        var sy = 0
        var xx = 0
        var yy = 0
        var xy = 0
        repeat(n) {
            var a = values[x].toInt()
            var b = other.values[y].toInt()
            if (changes) {
                a = values[x + 1] - a
                b = other.values[y + 1] - b
            }
            sx += a
            sy += b
            xx += a * a
            yy += b * b
            xy += a * b
            x++
            y++
        }
        // Each sum fits Int (n <= 50). Widen before multiplying the two variances.
        val vx = n * xx - sx * sx
        val vy = n * yy - sy * sy
        if (minOf(vx, vy) < n * n * MIN_DEVIATION * MIN_DEVIATION) return 0.0
        return (n * xy - sx * sy) / sqrt(vx.toDouble() * vy)
    }

    override fun equals(other: Any?) = other is ReaderSeamProfile &&
        values.contentEquals(other.values) && bright == other.bright && dark == other.dark

    override fun hashCode() = values.contentHashCode()

    companion object {
        private const val ROWS = ReaderPageSideHints.SAMPLE_POINTS_PER_SIDE / 3
        private const val SPINE = SharedSpreadMatching.SAMPLE_POINTS
        private const val MAX_TINT = 40
        private const val MIN_DEVIATION = 14
        private const val MIN_CORRELATION = .40
        private const val MARGIN_CHANGE = 32

        fun from(pixels: List<Int>): ReaderSeamProfile? {
            if (pixels.size != 3 * ROWS + SPINE) return null
            val values = ByteArray(ROWS + SPINE)
            var active = 0
            for (quarter in 0..3) {
                var changes = 0
                val start = quarter * (ROWS / 4)
                for (i in start until start + ROWS / 4) {
                    val luma = 2 * luminance(pixels[i]) + luminance(pixels[i + ROWS]) +
                        luminance(pixels[i + 2 * ROWS])
                    // Centering by 128 preserves differences and covariance in signed bytes.
                    values[i] = (luma / 4 - 128).toByte()
                    if (i > start && abs(values[i] - values[i - 1]) >= 18) changes++
                }
                if (changes >= 2) active++
            }
            if (active < 3 || repetitive(values)) return null

            var bright = 0
            var dark = 0
            for (i in 0 until SPINE) {
                val color = opaque(pixels[i + 3 * ROWS])
                val r = color ushr 16 and 255
                val g = color ushr 8 and 255
                val b = color and 255
                if (minOf(r, g, b) > 220) bright++
                if (maxOf(r, g, b) < 50) dark++
                values[i + ROWS] = (luminance(color) - 128).toByte()
            }
            return ReaderSeamProfile(values, bright >= SPINE * .8, dark >= SPINE * .8)
        }

        private fun repetitive(values: ByteArray): Boolean {
            // Only reject periods for which we can observe at least three repeats.
            for (period in 2..ROWS / 3) {
                var exceptions = 0
                for (i in period until ROWS) {
                    if (abs(values[i] - values[i - period]) > 4 && ++exceptions > 4) break
                }
                if (exceptions <= 4) return true
            }
            return false
        }

        private fun opaque(argb: Int) = if (argb ushr 24 == 255) argb else SharedSpreadMatching.normalizeSample(argb)

        private fun luminance(argb: Int): Int {
            val c = opaque(argb)
            return (77 * (c ushr 16 and 255) + 150 * (c ushr 8 and 255) + 29 * (c and 255) + 128) ushr 8
        }
    }
}
