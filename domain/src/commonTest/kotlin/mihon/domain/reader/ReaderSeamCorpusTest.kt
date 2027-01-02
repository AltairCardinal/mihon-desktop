package mihon.domain.reader

import mihon.domain.reader.session.ReaderChapterId
import mihon.domain.reader.session.ReaderPageId
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.Base64

class ReaderSeamCorpusTest {
    private data class Observation(val fact: ReaderPageFact, val edges: ReaderSpreadEdgeSamples)

    private fun rows(file: String) = requireNotNull(javaClass.getResourceAsStream("/reader/seams/v1/$file.tsv"))
        .bufferedReader(Charsets.UTF_8).use { reader ->
            reader.lineSequence().drop(1).map { it.split('\t') }.toList()
        }

    private val observations by lazy {
        rows("pages").associate { row ->
            val width = row[1].toInt()
            val height = row[2].toInt()
            val plan = requireNotNull(ReaderOriginalPageSampling.plan(width, height))
            val rgb = Base64.getDecoder().decode(row[3])
            val pixels = List(rgb.size / 3) { i ->
                fun channel(offset: Int) = rgb[3 * i + offset].toInt() and 255
                (255 shl 24) or (channel(0) shl 16) or (channel(1) shl 8) or channel(2)
            }
            val evidence = plan.samples(pixels.take(plan.left.size), pixels.drop(plan.left.size))
            val fact = ReaderPageFact.dimensions(width, height).copy(sideHint = evidence.sideHint)
            row[0] to Observation(fact, requireNotNull(evidence.edges))
        }
    }

    @Test
    fun `recover title strokes and scanned action while preserving the white margin veto`() {
        val chapter = ReaderChapterId(17)
        val pages = List(5) { ReaderPageId(chapter, it) }
        val identity = ReaderDualPageIdentity(7, 1, pages.map { ReaderDualPageContentIdentity(it, "s$it") })
        val owner = ReaderSpreadSamplesOwner(identity, sampleCapacity = 2)
        val first = observations.getValue("al-176-full-clean")
        val second = observations.getValue("al-177-full-clean")
        val last = observations.getValue("al-178-full-clean")
        val facts = pages.associateWith { ReaderPageFact.dimensions(1500, 1282) }.toMutableMap()
        listOf(first, second, last).forEachIndexed { index, page ->
            val id = pages[index + 2]
            facts[id] = page.fact
            assertTrue(owner.acceptOriginal(owner.request(id), page.fact, page.edges))
        }
        val rtl = ReaderDirection.RTL
        val edge = owner.edgeAnalysis(pages[2], pages[3], rtl) as ReaderEdgeAnalysisEvidence.Computed
        assertNotNull(edge.score, "176/177 must retain a score after eviction")
        assertEquals(setOf(pages[2] to pages[3]), owner.selected(rtl, facts))
        assertNull(owner.distance(pages[2], pages[3], ReaderDirection.LTR, facts))
        assertEquals(ReaderPageSideHint.LEFT, first.fact.sideHint)
        assertEquals(ReaderPageSideHint.RIGHT, second.fact.sideHint)
        val units = SharedDualPageRules.canonicalPlan(pages, facts, rtl, automatic = true) { a, b ->
            owner.distance(a, b, rtl, facts)
        }
        assertEquals(listOf(pages[2]), units[2].pageIds)
        assertEquals(ReaderDualPageSingleReason.MATCH_BOUNDARY, units[2].singleReason)
        assertEquals(ReaderPortraitSingleSlot.LEFT, units[2].slots.single().position)
        assertEquals(listOf(pages[3], pages[4]), units[3].pageIds)
        owner.close()
    }

    @Test
    fun `frozen originals detect independent scans and never promote labelled negatives`() {
        val rows = rows("cases")
        assertEquals(269, rows.map { it.first() }.toSet().size)
        val failed = mutableListOf<String>()
        val required = setOf("al-176", "bl-029", "bl-081", "ss-004", "on-010")
        for (row in rows) {
            val a = observations.getValue(row[6])
            val b = observations.getValue(row[7])
            val direction = ReaderDirection.valueOf(row[5])
            val score = SharedSpreadMatching.score(a.edges, b.edges, direction)
            val direct = SharedSpreadMatching.score(
                ReaderSpreadEdgeSamples(a.edges.left, a.edges.right),
                ReaderSpreadEdgeSamples(b.edges.left, b.edges.right),
                direction,
            )
            if (direct != null) assertEquals(direct, score, row[0])
            assertTrue(score == null || score in 0.0..<30.0)
            val mustDetect = (row[6].take(6) in required && row[3] in setOf("join", "cut", "fade", "jpeg")) ||
                (row[6].startsWith("ss-004-") && row[3] in setOf("shift", "skew", "trim"))
            if ((row[4] == "0" && score != null) || (mustDetect && score == null)) failed += row[0]
            val reverse = if (direction == ReaderDirection.RTL) ReaderDirection.LTR else ReaderDirection.RTL
            assertEquals(score, SharedSpreadMatching.score(b.edges, a.edges, reverse), row[0])
        }
        assertTrue(failed.isEmpty(), failed.toString())
    }

    @Test
    fun `a direct RGB match keeps priority over a competing structural fallback`() {
        val plan = requireNotNull(ReaderOriginalPageSampling.plan(400, 600))
        val chapter = ReaderChapterId(18)
        val pages = List(4) { ReaderPageId(chapter, it) }
        val identity = ReaderDualPageIdentity(8, 1, pages.map { ReaderDualPageContentIdentity(it, "s$it") })
        val owner = ReaderSpreadSamplesOwner(identity)
        val facts = pages.associateWith { ReaderPageFact.dimensions(400, 600) }.toMutableMap()
        facts[pages.first()] = ReaderPageFact.dimensions(1000, 600)
        listOf(0, 9, 41).forEachIndexed { i, offset ->
            val input = List(plan.left.size) { index ->
                val n = if (index < 144) index % 48 else index - 144
                val shade = 30 + ((n + 7) * (n + 23) * 31 % 145) + offset
                (255 shl 24) or (shade * 0x010101)
            }
            val sample = plan.samples(input, input)
            val id = pages[i + 1]
            assertTrue(owner.acceptOriginal(owner.request(id), facts.getValue(id), sample.edges))
        }
        val rtl = ReaderDirection.RTL
        assertEquals(27.0, owner.distance(pages[1], pages[2], rtl, facts))
        assertNotNull(owner.distance(pages[2], pages[3], rtl, facts))
        assertEquals(setOf(pages[1] to pages[2]), owner.selected(rtl, facts))
        val units = SharedDualPageRules.canonicalPlan(pages, facts, rtl, automatic = true) { a, b ->
            owner.distance(a, b, rtl, facts)
        }
        assertEquals(pages.subList(1, 3), units[1].pageIds)
        owner.close()
    }

    @Test
    fun `a common offset can rescue irregular contours but cannot rescue repeated rules or opposite hues`() {
        val plan = requireNotNull(ReaderOriginalPageSampling.plan(400, 600))
        fun sample(color: (Int) -> Int): ReaderSpreadEdgeSamples {
            val input = List(plan.left.size) { i -> color(if (i < 144) i % 48 else i - 144) }
            return requireNotNull(plan.samples(input, input).edges)
        }
        fun gray(n: Int) = (255 shl 24) or (n * 0x010101)
        fun tone(i: Int) = 30 + ((i + 7) * (i + 23) * 31 % 145)
        fun score(a: ReaderSpreadEdgeSamples, b: ReaderSpreadEdgeSamples) =
            SharedSpreadMatching.score(a, b, ReaderDirection.RTL)
        val a = sample { gray(tone(it)) }
        val b = sample { gray(tone(it - 1) + 32) }
        assertNotNull(score(a, b))
        assertNull(score(a, ReaderSpreadEdgeSamples(b.left, b.right)))
        assertNull(score(sample { gray(20 + it % 3 * 70) }, sample { gray(55 + it % 3 * 70) }))
        assertNull(score(sample { gray(3 + it % 17) }, sample { gray(35 + it % 17) }))
        assertNull(score(sample { gray(tone(it)) + 0x480000 }, sample { gray(tone(it)) + 0x000048 }))
        fun alternating(i: Int, sign: Int): Int {
            val t = tone(i) + 25
            val s = if (i % 2 == 0) sign else -sign
            return (255 shl 24) or ((t + s * 45) shl 16) or ((t - s * 14) shl 8) or (t - s * 45)
        }
        val repeated = score(sample { gray(20 + it % 7 * 25) }, sample { gray(55 + it % 7 * 25) })
        val opposite = score(sample { alternating(it, 1) }, sample { alternating(it, -1) })
        assertEquals(listOf(null, null), listOf(repeated, opposite))
    }
}
