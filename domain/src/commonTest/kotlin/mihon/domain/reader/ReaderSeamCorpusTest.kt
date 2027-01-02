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
    fun `title strokes keep their original sides and correct the certified frame even after sample eviction`() {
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
        val settings = ReaderPairingSettings(rtl, true)
        fun unit(index: Int, options: ReaderPairingSettings = settings): ReaderDualPageUnit {
            val proof = ReaderPairingCertifier.certify(identity, facts, owner, options, pages[index])
            return (proof as ReaderPairingCertification.Certified).segment.unit
        }
        assertEquals(pages.slice(2..3), unit(2).pageIds)
        assertEquals(unit(2), unit(3))
        assertEquals(ReaderDualPageSingleReason.CHAPTER_TAIL, unit(4).singleReason)
        assertEquals(listOf(pages[2]), unit(2, settings.copy(forcedSinglePages = setOf(pages[2]))).pageIds)
        assertEquals(pages.slice(3..4), unit(3, settings.copy(manualPairStarts = setOf(3))).pageIds)
        owner.close()
    }

    private val wide = ReaderPageFact.dimensions(1600, 1200)

    private fun sessionFor(
        names: List<String>,
        direction: ReaderDirection,
        start: Int,
        order: List<Int> = names.indices.toList(),
    ): SharedDualPageSession {
        val chapter = ReaderChapterId(27)
        val ids = names.indices.map { ReaderPageId(chapter, it) }
        val identity = ReaderDualPageIdentity(1, 1, ids.map { ReaderDualPageContentIdentity(it, "s$it") })
        val session = SharedDualPageSession(identity, direction, ids[start])
        session.configure(direction, true)
        for (index in order) {
            val page = names[index].takeUnless { it == "W" }?.let(observations::getValue)
            val fact = page?.fact ?: wide
            val samples = ReaderOriginalPageSamples(fact.sideHint, page?.edges)
            val request = requireNotNull(session.requestOriginalAnalysis(ids[index]))
            assertTrue(session.acceptOriginalAnalysis(request, fact, samples))
        }
        return session
    }

    @Test
    fun `physical slots and canonical layout agree on both entries and navigation directions`() {
        for (rtl in listOf(true, false)) {
            val direction = if (rtl) ReaderDirection.RTL else ReaderDirection.LTR
            val pair = listOf("al-176-full-clean", "al-177-full-clean")
            val names = listOf("W") + (if (rtl) pair else pair.reversed()) + "al-178-full-clean"
            for (start in 1..2) {
                val session = sessionFor(names, direction, start, listOf(start, 3, 0, 3 - start))
                try {
                    val ids = session.identity.pageIds
                    val expected = ids.slice(1..2)
                    assertEquals(expected, session.canonicalTargetUnit!!.pageIds)
                    val ticket = requireNotNull(session.captureCertifiedViewport(ids[start]))
                    val frame = requireNotNull(session.frame(ticket))
                    assertEquals(expected, frame.unit.pageIds)
                    assertNull(frame.blankPaperSlot)
                    val right = frame.unit.slots.single { it.position == ReaderPortraitSingleSlot.RIGHT }
                    assertEquals("al-176-full-clean", names[right.pageId.sourcePageIndex])
                    expected.forEach { assertTrue(session.preparePage(ticket, it)) }
                    assertTrue(session.reportDrawn(ticket, expected.toSet()))
                    assertTrue(session.navigate(true))
                    assertTrue(session.releaseViewport(ticket))
                    assertEquals(listOf(ids[3]), session.targetUnit!!.pageIds)
                    val tail = requireNotNull(session.captureViewport())
                    assertTrue(session.reportDrawn(tail, setOf(ids[3])))
                    assertTrue(session.navigate(false))
                    assertTrue(session.releaseViewport(tail))
                    assertEquals(expected, session.targetUnit!!.pageIds)
                } finally {
                    session.close()
                }
            }
        }
    }

    @Test
    fun `cold volume tail can retry a missing original without crossing the preceding spread`() {
        val names = List(174) { "unobserved" } +
            listOf("W", "al-176-full-clean", "al-177-full-clean", "al-178-full-clean")
        val session = sessionFor(names, ReaderDirection.RTL, 175, listOf(175, 177))
        val ids = session.identity.pageIds
        try {
            val partner = observations.getValue(names[176])
            val headers = mapOf(
                173 to ReaderPageFact.dimensions(1180, 1600),
                174 to ReaderPageFact.dimensions(1500, 1282),
                176 to partner.fact.copy(sideHint = ReaderPageSideHint.UNKNOWN),
            )
            for ((index, fact) in headers) assertTrue(session.acceptFact(session.requestFact(ids[index]), fact))
            val missing = session.certifyPairing() as ReaderPairingCertification.NeedFacts
            assertTrue(missing.facts.any { it.pageId == ids[176] || it.secondPageId == ids[176] })
            val request = requireNotNull(session.requestOriginalAnalysis(ids[176]))
            assertTrue(session.failOriginalAnalysis(request, ReaderAnalysisFailure.CANCELLED))
            assertTrue(session.certifyPairing() is ReaderPairingCertification.RetryableBlocked)
            assertTrue(session.retryFacts())
            val samples = ReaderOriginalPageSamples(partner.fact.sideHint, partner.edges)
            assertTrue(!session.acceptOriginalAnalysis(request, partner.fact, samples))
            val retry = requireNotNull(session.requestOriginalAnalysis(ids[176]))
            assertTrue(session.acceptOriginalAnalysis(retry, partner.fact, samples))
            for (index in 175..177) {
                val result = session.certifyPairing(ids[index]) as ReaderPairingCertification.Certified
                val expected = if (index == 177) listOf(ids[177]) else ids.slice(175..176)
                assertEquals(expected, result.segment.unit.pageIds)
                assertTrue(result.segment.dependentPageIds.all { it.sourcePageIndex >= 173 })
            }
            assertEquals(ReaderPageAnalysisEvidence.NotAnalyzed, session.originalAnalysis(ids[173]))
        } finally {
            session.close()
        }
    }

    @Test
    fun `a weak second veto needs no edge re-read after the first original was evicted`() {
        val pages = List(6) { ReaderPageId(ReaderChapterId(52), it) }
        val identity = ReaderDualPageIdentity(1, 1, pages.map { ReaderDualPageContentIdentity(it, "s$it") })
        val owner = ReaderSpreadSamplesOwner(identity, sampleCapacity = 2)
        val detail = observations.getValue("al-176-full-clean")
        val plan = requireNotNull(ReaderOriginalPageSampling.plan(512, 768))
        val weak = plan.samples(List(plan.left.size) { -1 }, List(plan.right.size) { 0xff808080.toInt() })
        assertEquals(ReaderPageSideHint.RIGHT, weak.sideHint)
        val flat = ReaderPageFact.dimensions(512, 768).copy(sideHint = weak.sideHint)
        val headers = pages.associateWith { wide }.toMutableMap()
        val settings = ReaderPairingSettings(ReaderDirection.RTL, true)
        try {
            for (index in listOf(1, 4, 5, 2)) {
                val fact = if (index == 1) detail.fact else flat
                val edges = if (index == 1) detail.edges else weak.edges
                headers[pages[index]] = fact.copy(sideHint = ReaderPageSideHint.UNKNOWN)
                assertTrue(owner.acceptOriginal(owner.request(pages[index]), fact, edges))
            }
            assertEquals(
                ReaderEdgeAnalysisEvidence.NotAnalyzed,
                owner.edgeAnalysis(pages[1], pages[2], settings.direction),
            )
            repeat(2) {
                val result = ReaderPairingCertifier.certify(identity, headers, owner, settings, pages[1])
                assertTrue(result is ReaderPairingCertification.Certified, result.toString())
                assertEquals(listOf(pages[1]), (result as ReaderPairingCertification.Certified).segment.unit.pageIds)
                assertTrue(owner.failOriginal(owner.request(pages[2]), ReaderAnalysisFailure.RESOURCE))
            }
        } finally {
            owner.close()
        }
    }

    @Test
    fun `two complementary white margins beat a conflicting seam without reading the next original`() {
        val names = listOf("W", "on-002-full-clean", "al-176-full-clean", "al-177-full-clean", "on-003-full-clean")
        val session = sessionFor(names, ReaderDirection.RTL, 1, listOf(0, 1, 2))
        try {
            val ids = session.identity.pageIds
            for (i in 3..4) {
                val header = observations.getValue(names[i]).fact.copy(sideHint = ReaderPageSideHint.UNKNOWN)
                assertTrue(session.acceptFact(session.requestFact(ids[i]), header))
            }
            val proof = session.certifyPairing(ids[1])
            assertTrue(proof is ReaderPairingCertification.Certified, proof.toString())
            assertEquals(ids.slice(1..2), (proof as ReaderPairingCertification.Certified).segment.unit.pageIds)
            assertEquals(ReaderPageAnalysisEvidence.NotAnalyzed, session.originalAnalysis(ids[3]))
        } finally {
            session.close()
        }
        val withoutFirst = names.filterNot { it.startsWith("on-002") }
        val withUncertainFirst = listOf("W", "al-178-full-clean") + names.drop(2)
        for (window in listOf(names, withoutFirst, withUncertainFirst)) {
            val complete = sessionFor(window, ReaderDirection.RTL, 1)
            try {
                val ids = complete.identity.pageIds
                assertEquals(ids.takeLast(2), complete.canonicalUnits.last().pageIds)
                if (window.size == 5) assertEquals(ids.slice(1..2), complete.canonicalUnits[1].pageIds)
                for (id in ids) {
                    val proof = complete.certifyPairing(id) as ReaderPairingCertification.Certified
                    assertEquals(complete.canonicalUnits.single { id in it.pageIds }, proof.segment.unit)
                }
            } finally {
                complete.close()
            }
        }
    }

    @Test
    fun `identical single column score cannot reverse sides when neighbouring strokes disagree`() {
        val names = listOf("W", "a", "b")
        val session = sessionFor(names, ReaderDirection.RTL, 1, listOf(0))
        val ids = session.identity.pageIds
        val plan = requireNotNull(ReaderOriginalPageSampling.plan(512, 768))
        val white = List(plan.left.size) { -1 }
        val ink = List(plan.left.size) { index ->
            val v = 20 + ((index + 7) * (index + 23) * 31 % 180)
            (255 shl 24) or (v * 0x010101)
        }
        val opposite = ink.mapIndexed { i, color -> if (i < 144) color xor 0xffffff else color }
        val first = plan.samples(ink, white)
        val second = plan.samples(white, opposite)
        assertEquals(ReaderPageSideHint.LEFT, first.sideHint)
        assertEquals(ReaderPageSideHint.RIGHT, second.sideHint)
        assertEquals(0.0, SharedSpreadMatching.score(first.edges!!, second.edges!!, ReaderDirection.RTL))
        try {
            for ((i, sample) in listOf(first, second).withIndex()) {
                val request = requireNotNull(session.requestOriginalAnalysis(ids[i + 1]))
                assertTrue(session.acceptOriginalAnalysis(request, ReaderPageFact.dimensions(512, 768), sample))
            }
            val proof = session.certifyPairing(ids[1]) as ReaderPairingCertification.Certified
            assertEquals(listOf(ids[1]), proof.segment.unit.pageIds)
            assertEquals(proof.segment.unit, session.canonicalUnits[1])
        } finally {
            session.close()
        }
    }

    @Test
    fun `labelled layouts preserve ordinary margins and recover natural and controlled spreads`() {
        val failures = mutableListOf<String>()
        val layouts = rows("layouts")
        assertEquals(20, layouts.map { it[0] }.toSet().size)
        for (row in layouts) {
            val names = row[3].split(',')
            val session = sessionFor(names, ReaderDirection.RTL, 1)
            try {
                val units = session.canonicalUnits
                val ids = session.identity.pageIds
                assertEquals(ids, units.flatMap { it.pageIds })
                val joined = units.filter { it.slots.size == 2 }.map { it.anchor.sourcePageIndex + 1 }.toSet()
                for (column in 4..5) {
                    for (edge in row[column].split(',').filter { it != "-" }.map(String::toInt)) {
                        assertTrue(edge in 1 until ids.size)
                        if ((edge in joined) != (column == 4)) failures += "${row[0]} edge $edge"
                    }
                }
                for (id in ids.reversed()) {
                    val proof = session.certifyPairing(id) as ReaderPairingCertification.Certified
                    assertEquals(units.single { id in it.pageIds }, proof.segment.unit, row[0])
                }
            } finally {
                session.close()
            }
        }
        assertTrue(failures.isEmpty(), failures.toString())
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
