package mihon.desktop.reader

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runTest
import mihon.domain.reader.PageDecodePurpose
import mihon.domain.reader.PageRotation
import mihon.domain.reader.ReaderDirection
import mihon.domain.reader.ReaderImageOrientation
import mihon.domain.reader.ReaderOriginalPageSamples
import mihon.domain.reader.ReaderPageDecodeKey
import mihon.domain.reader.ReaderPageSideHint
import mihon.domain.reader.ReaderPageSideHints
import mihon.domain.reader.ReaderSpreadEdgeSamples
import mihon.domain.reader.SharedSpreadMatching
import mihon.domain.reader.content.ReaderPageContentOpenRequest
import mihon.domain.reader.observability.ReaderIoReporter
import mihon.domain.reader.observability.ReaderMonotonicClock
import mihon.domain.reader.session.EncodedPageRef
import mihon.domain.reader.session.ReaderChapterId
import mihon.domain.reader.session.ReaderPageId
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.util.zip.CRC32
import java.util.zip.DeflaterOutputStream
import javax.imageio.ImageIO

@OptIn(ExperimentalCoroutinesApi::class)
class DesktopReaderSpreadSamplerTest {
    @Test
    fun `original regions retain common structure across a tone change`() = runTest {
        val image = BufferedImage(400, 600, BufferedImage.TYPE_INT_ARGB)
        repeat(600) { y ->
            val shade = 20 + (y / 25 * 73 % 155)
            repeat(400) { x ->
                val value = if (x < 200) shade else shade + 35
                image.setRGB(x, y, (255 shl 24) or (value * 0x010101))
            }
        }
        val encoded = ByteArrayOutputStream().also { assertTrue(ImageIO.write(image, "png", it)) }.toByteArray()
        sample(encoded, 400, 600, ReaderImageOrientation.NORMAL) { edges ->
            assertTrue(SharedSpreadMatching.score(edges, edges, ReaderDirection.RTL) != null)
        }
    }

    @Test
    fun `square original regions read no encoded pixels in all four user rotations`() = runTest {
        val encoded = largePng(40, 40)
        var opens = 0
        var regionCalls = 0
        val background = java.util.concurrent.ConcurrentLinkedQueue<Throwable>()
        val ownedRoot = kotlinx.coroutines.SupervisorJob(coroutineContext[kotlinx.coroutines.Job])
        val ownedScope = kotlinx.coroutines.CoroutineScope(
            coroutineContext + ownedRoot +
                kotlinx.coroutines.CoroutineExceptionHandler { _, error -> background.add(error) },
        )
        val reporter = ReaderIoReporter(clock = ReaderMonotonicClock(System::nanoTime))
        val owner = DesktopReaderPageContentOwner(ownedScope, {
            opens++
            encoded
        }, reporter)
        val decoder = SkiaDesktopReaderPageImageDecoder()
        val pipeline = DesktopReaderPageImagePipeline(
            ownedScope,
            owner,
            reporter,
            decoder = DesktopReaderPageImageDecoder { bytes, key ->
                assertEquals(PageDecodePurpose.REGION_TILE, key.purpose)
                regionCalls++
                decoder.decode(bytes, key)
            },
        )
        val key = ReaderPageContentOpenRequest(
            ReaderPageId(ReaderChapterId(87), 1),
            3,
            EncodedPageRef("square://original-regions"),
        )
        val results = mutableListOf<ReaderOriginalPageSamples>()
        var failure: Throwable? = null
        fun record(error: Throwable) {
            val first = failure
            if (first == null) {
                failure = error
            } else if (error !== first) {
                first.addSuppressed(error)
            }
        }
        try {
            pipeline.openRegionSession(key).use { session ->
                for (rotation in PageRotation.entries) {
                    results += requireNotNull(
                        DesktopReaderSpreadSampler.sampleOriginal(
                            pipeline,
                            session,
                            40,
                            40,
                            ReaderImageOrientation.NORMAL,
                            rotation,
                        ),
                    )
                }
            }
            assertEquals(PageRotation.entries.size, results.size)
            println(
                "R10_SQUARE_DESKTOP_REGION rotations=${results.size} opens=$opens " +
                    "regionApiCalls=$regionCalls returnedEdgeValues=" +
                    results.sumOf { (it.edges?.left?.size ?: 0) + (it.edges?.right?.size ?: 0) },
            )
        } catch (error: Throwable) {
            record(error)
        } finally {
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                try {
                    runResourceActions(listOf(pipeline::close, owner::close))
                } catch (error: Throwable) {
                    record(error)
                } finally {
                    try {
                        ownedRoot.cancelAndJoin()
                    } catch (error: Throwable) {
                        record(error)
                    }
                }
            }
        }
        background.forEach(::record)
        failure?.let { throw it }
        assertTrue(ownedRoot.isCompleted)
        assertTrue(background.isEmpty())
        assertEquals(0, pipeline.snapshot().inFlightCount)
        assertEquals(0L, pipeline.memoryAuthority.snapshot().residentBytes)
        assertTrue(owner.snapshot().activeLeaseCounts.isEmpty())
        println(
            "R10_SQUARE_HEALTH case=desktop-region rootCompleted=${ownedRoot.isCompleted} " +
                "background=${background.size} inFlight=${pipeline.snapshot().inFlightCount} " +
                "resident=${pipeline.memoryAuthority.snapshot().residentBytes} " +
                "leases=${owner.snapshot().activeLeaseCounts.size}",
        )
        // Intentional old-plan RED occurs only after all real cleanup and health assertions pass.
        assertEquals(0, regionCalls, "An empty square plan must not create native regions")
        assertEquals(0, opens)
        assertEquals(0, results.sumOf { (it.edges?.left?.size ?: 0) + (it.edges?.right?.size ?: 0) })
        assertTrue(results.all { it.sideHint == ReaderPageSideHint.UNKNOWN && it.edges == null })
    }

    @Test
    fun `full square Skia decode preserves one bitmap and empty four rotation original evidence`() = runTest {
        val encoded = largePng(40, 40)
        var opens = 0
        var fullCalls = 0
        val background = java.util.concurrent.ConcurrentLinkedQueue<Throwable>()
        val ownedRoot = kotlinx.coroutines.SupervisorJob(coroutineContext[kotlinx.coroutines.Job])
        val ownedScope = kotlinx.coroutines.CoroutineScope(
            coroutineContext + ownedRoot +
                kotlinx.coroutines.CoroutineExceptionHandler { _, error -> background.add(error) },
        )
        val reporter = ReaderIoReporter(clock = ReaderMonotonicClock(System::nanoTime))
        val owner = DesktopReaderPageContentOwner(ownedScope, {
            opens++
            encoded
        }, reporter)
        val decoder = SkiaDesktopReaderPageImageDecoder()
        val pipeline = DesktopReaderPageImagePipeline(
            ownedScope,
            owner,
            reporter,
            decoder = DesktopReaderPageImageDecoder { bytes, key ->
                assertEquals(PageDecodePurpose.FULL_PAGE, key.purpose)
                fullCalls++
                decoder.decode(bytes, key)
            },
        )
        var evidence: Map<PageRotation, ReaderOriginalPageSamples> = emptyMap()
        var failure: Throwable? = null
        fun record(error: Throwable) {
            val first = failure
            if (first == null) {
                failure = error
            } else if (error !== first) {
                first.addSuppressed(error)
            }
        }
        try {
            val key = ReaderPageDecodeKey(
                ReaderPageContentOpenRequest(
                    ReaderPageId(ReaderChapterId(87), 1),
                    3,
                    EncodedPageRef("square://full-original"),
                ),
                PageDecodePurpose.FULL_PAGE,
                64,
                64,
            )
            requireNotNull(pipeline.acquire(key)).use { lease ->
                assertEquals(40, lease.asset.sourceWidth)
                assertEquals(40, lease.asset.sourceHeight)
                assertEquals(40, lease.asset.bitmap.width)
                assertEquals(40, lease.asset.bitmap.height)
                evidence = lease.asset.originalSamples
                assertEquals(PageRotation.entries.toSet(), evidence.keys)
                println(
                    "R10_SQUARE_DESKTOP_FULL opens=$opens fullApiCalls=$fullCalls " +
                        "rotationEvidence=${evidence.size} returnedEdgeValues=" +
                        evidence.values.sumOf { (it.edges?.left?.size ?: 0) + (it.edges?.right?.size ?: 0) },
                )
            }
        } catch (error: Throwable) {
            record(error)
        } finally {
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                try {
                    runResourceActions(listOf(pipeline::close, owner::close))
                } catch (error: Throwable) {
                    record(error)
                } finally {
                    try {
                        ownedRoot.cancelAndJoin()
                    } catch (error: Throwable) {
                        record(error)
                    }
                }
            }
        }
        background.forEach(::record)
        failure?.let { throw it }
        assertTrue(ownedRoot.isCompleted)
        assertTrue(background.isEmpty())
        assertEquals(0, pipeline.snapshot().inFlightCount)
        assertEquals(0L, pipeline.memoryAuthority.snapshot().residentBytes)
        assertTrue(owner.snapshot().activeLeaseCounts.isEmpty())
        println(
            "R10_SQUARE_HEALTH case=desktop-full rootCompleted=${ownedRoot.isCompleted} " +
                "background=${background.size} inFlight=${pipeline.snapshot().inFlightCount} " +
                "resident=${pipeline.memoryAuthority.snapshot().residentBytes} " +
                "leases=${owner.snapshot().activeLeaseCounts.size}",
        )
        assertEquals(1, opens)
        assertEquals(1, fullCalls, "This candidate removes evidence sampling, not the FULL decode")
        assertEquals(0, evidence.values.sumOf { (it.edges?.left?.size ?: 0) + (it.edges?.right?.size ?: 0) })
        assertTrue(evidence.values.all { it.sideHint == ReaderPageSideHint.UNKNOWN && it.edges == null })
    }

    @Test
    fun `actual ICC JPEG region leases expose fixed sRGB rather than untagged linear channels`() = runTest {
        val profiled = requireNotNull(javaClass.classLoader?.getResourceAsStream("reader/linear-rgb-profile.jpg"))
            .use { it.readBytes() }
        val control = requireNotNull(javaClass.classLoader?.getResourceAsStream("reader/linear-rgb-control.jpg"))
            .use { it.readBytes() }
        val indices = listOf(0, 10, 25, 49)
        // Frozen by the synthetic fixture's independent CS_LINEAR_RGB.toRGB golden; see provenance.
        val srgb = listOf(-6780485, -5535301, -3896900, -1799748)
        val untagged = listOf(-11517825, -9944961, -7585664, -3850111)
        fun originalSide(encoded: ByteArray): ReaderPageSideHint {
            val image = ImageIO.read(encoded.inputStream())
            return ReaderPageSideHints.classify(image.width, image.height, image::getRGB)
        }
        sample(profiled, 400, 600, ReaderImageOrientation.NORMAL, originalSide(profiled)) { edges ->
            assertEquals(srgb, indices.map { edges.right[it] })
        }
        sample(control, 400, 600, ReaderImageOrientation.NORMAL, originalSide(control)) { edges ->
            assertEquals(untagged, indices.map { edges.right[it] })
        }
    }

    @Test
    fun `large original edges and side samples remain available through bounded production regions`() = runTest {
        val encoded = largePng(8192, 12000)
        sample(encoded, 8192, 12000, ReaderImageOrientation.NORMAL, legacy = true) { edges ->
            assertEquals(List(50) { 0xff204080.toInt() }, edges.left)
            assertEquals(List(50) { 0xff204080.toInt() }, edges.right)
        }
        sample(encoded, 8192, 12000, ReaderImageOrientation.NORMAL) { edges ->
            assertEquals(List(50) { 0xff204080.toInt() }, edges.left)
            assertEquals(List(50) { 0xff204080.toInt() }, edges.right)
        }
    }

    @Test
    fun `original region samples preserve the independent mixed alpha golden`() = runTest {
        val encoded = requireNotNull(javaClass.classLoader.getResourceAsStream("reader/mixed-alpha-original.png")).use {
            it.readBytes()
        }
        val image = ImageIO.read(encoded.inputStream())
        sample(encoded, image.width, image.height, ReaderImageOrientation.NORMAL) { edges ->
            assertEquals(List(50) { 0x804080c0.toInt() }, edges.left)
            assertEquals(List(50) { 0xefffffff.toInt() }, edges.right)
        }
    }

    @Test
    fun `thin original margin produces page side evidence through the production region leases`() = runTest {
        val image = BufferedImage(400, 600, BufferedImage.TYPE_INT_ARGB)
        for (y in 0 until image.height) {
            for (x in 0 until image.width) {
                image.setRGB(x, y, if (x <= 14) -1 else 0xff202020.toInt())
            }
        }
        val encoded = ByteArrayOutputStream().also { assertTrue(ImageIO.write(image, "png", it)) }.toByteArray()
        sample(encoded, 400, 600, ReaderImageOrientation.NORMAL, ReaderPageSideHint.RIGHT) { edges ->
            assertEquals(List(50) { -1 }, edges.left)
            assertEquals(List(50) { 0xff202020.toInt() }, edges.right)
        }
        sample(encoded, 400, 600, ReaderImageOrientation.MIRROR_HORIZONTAL, ReaderPageSideHint.LEFT) { edges ->
            assertEquals(List(50) { 0xff202020.toInt() }, edges.left)
            assertEquals(List(50) { -1 }, edges.right)
        }
    }

    @Test
    fun `original PNG region samples preserve straight alpha and normalized mirrored sides`() = runTest {
        val image = BufferedImage(40, 60, BufferedImage.TYPE_INT_ARGB)
        for (y in 0 until 60) {
            image.setRGB(2, y, 0x80ff0000.toInt())
            image.setRGB(37, y, 0)
        }
        val encoded = ByteArrayOutputStream().also { assertTrue(ImageIO.write(image, "png", it)) }.toByteArray()
        sample(encoded, 40, 60, ReaderImageOrientation.NORMAL) { edges ->
            assertEquals(List(50) { 0x80ff0000.toInt() }, edges.left)
            assertEquals(List(50) { 0xffff7f7f.toInt() }, edges.left.map(SharedSpreadMatching::normalizeSample))
            assertEquals(List(50) { 0xffffffff.toInt() }, edges.right.map(SharedSpreadMatching::normalizeSample))
        }
        sample(encoded, 40, 60, ReaderImageOrientation.MIRROR_HORIZONTAL) { edges ->
            assertEquals(List(50) { 0xffffffff.toInt() }, edges.left.map(SharedSpreadMatching::normalizeSample))
            assertEquals(List(50) { 0xffff7f7f.toInt() }, edges.right.map(SharedSpreadMatching::normalizeSample))
        }
    }

    @Test
    fun `actual EXIF JPEG sampling uses raw region coordinates and normalizes only once`() = runTest {
        val raw = requireNotNull(javaClass.classLoader?.getResourceAsStream("reader/exif-corners-raw.jpg"))
            .use { it.readBytes() }
        val cornerColors = mapOf(
            ReaderImageOrientation.CLOCKWISE to listOf(0xff0000ff, 0xffffff00, 0xffff0000, 0xff00ff00),
            ReaderImageOrientation.TRANSPOSE to listOf(0xffff0000, 0xff00ff00, 0xff0000ff, 0xffffff00),
            ReaderImageOrientation.COUNTER_CLOCKWISE to listOf(0xff00ff00, 0xffff0000, 0xffffff00, 0xff0000ff),
            ReaderImageOrientation.TRANSVERSE to listOf(0xffffff00, 0xff0000ff, 0xff00ff00, 0xffff0000),
        )
        for ((orientation, expected) in cornerColors) {
            val exif = "45786966000049492a0008000000010012010300010000000600000000000000"
                .chunked(2).map { it.toInt(16).toByte() }.toByteArray().also { it[24] = orientation.exifValue.toByte() }
            val encoded = raw.copyOfRange(0, 2) + byteArrayOf(-1, -31, 0, (exif.size + 2).toByte()) + exif +
                raw.copyOfRange(2, raw.size)
            assertEquals(orientation, mihon.domain.reader.readImageOrientation(encoded))
            assertEquals(40 to 60, SkiaImageDecoder.peekSize(encoded))
            sample(encoded, 60, 40, orientation) { edges ->
                val actual = listOf(edges.left.first(), edges.left.last(), edges.right.first(), edges.right.last())
                actual.zip(expected).forEach { (pixel, color) ->
                    for (shift in listOf(0, 8, 16)) {
                        assertTrue(
                            kotlin.math.abs((pixel ushr shift and 255) - (color ushr shift and 255).toInt()) < 30,
                        )
                    }
                }
            }
        }
    }

    @Test
    fun `large original PNG is sampled with region leases and no retained decoded page`() = runTest {
        val encoded = largePng(4096, 4097)
        assertEquals(4096 to 4097, SkiaImageDecoder.peekSize(encoded))
        sample(encoded, 4096, 4097, ReaderImageOrientation.NORMAL) { edges ->
            assertEquals(List(50) { 0xff204080.toInt() }, edges.left)
            assertEquals(List(50) { 0xff204080.toInt() }, edges.right)
        }
    }

    private suspend fun sample(
        encoded: ByteArray,
        rawWidth: Int,
        rawHeight: Int,
        orientation: ReaderImageOrientation,
        expectedSide: ReaderPageSideHint = ReaderPageSideHint.UNKNOWN,
        legacy: Boolean = false,
        expectLimited: Boolean = false,
        verify: (ReaderSpreadEdgeSamples) -> Unit,
    ) = kotlinx.coroutines.coroutineScope {
        var opens = 0
        val reporter = ReaderIoReporter(clock = ReaderMonotonicClock(System::nanoTime))
        val contentOwner = DesktopReaderPageContentOwner(this, {
            opens++
            encoded
        }, reporter)
        val regionDecoder = SkiaDesktopReaderPageImageDecoder()
        var regions = 0
        val pipeline = DesktopReaderPageImagePipeline(
            this,
            contentOwner,
            reporter,
            decoder = DesktopReaderPageImageDecoder { bytes, key ->
                assertEquals(PageDecodePurpose.REGION_TILE, key.purpose)
                val requestedBytes = key.maxWidth.toLong() * key.maxHeight * 4
                assertTrue(
                    requestedBytes <= 4L * 1024 * 1024,
                    "Every requested native region is bounded before allocation",
                )
                regionDecoder.decode(bytes, key).also { lease ->
                    if (lease != null) {
                        regions++
                        assertTrue(
                            lease.asset.estimatedBytes <= 4L * 1024 * 1024,
                            "The actual decoded raster is bounded",
                        )
                    }
                }
            },
        )
        val request = ReaderPageContentOpenRequest(
            ReaderPageId(ReaderChapterId(87), 1),
            3,
            EncodedPageRef("cached://raw"),
        )
        try {
            pipeline.openRegionSession(request).use { session ->
                val result = if (legacy) {
                    DesktopReaderSpreadSampler.sample(pipeline, session, rawWidth, rawHeight, orientation)
                        ?.let { ReaderOriginalPageSamples(ReaderPageSideHint.UNKNOWN, it) }
                } else {
                    DesktopReaderSpreadSampler.sampleOriginal(
                        pipeline,
                        session,
                        rawWidth,
                        rawHeight,
                        orientation,
                    )
                }
                if (expectLimited) {
                    assertNull(result)
                    assertEquals(0, opens, "The limit must be determined before opening encoded content")
                    return@use
                }
                requireNotNull(result)
                assertEquals(expectedSide, result.sideHint)
                val edges = requireNotNull(result.edges)
                assertEquals(50, edges.left.size)
                assertEquals(50, edges.right.size)
                verify(edges)
                assertTrue(regions >= 2)
                assertEquals(1, opens, "Both original edges share the same encoded lease")
                assertEquals(0L, pipeline.memoryAuthority.snapshot().residentBytes)
                assertEquals(0, pipeline.snapshot().inFlightCount)
            }
            assertTrue(contentOwner.snapshot().activeLeaseCounts.isEmpty())
        } finally {
            pipeline.close()
            contentOwner.close()
        }
    }

    /** Legal streaming fixture; building a large original fixture never allocates its full raster. */
    private fun largePng(width: Int, height: Int): ByteArray {
        val compressed = ByteArrayOutputStream()
        DeflaterOutputStream(compressed).use { deflater ->
            val row = ByteArray(width * 4 + 1)
            repeat(width) { x ->
                row[1 + x * 4] = 0x20
                row[2 + x * 4] = 0x40
                row[3 + x * 4] = 0x80.toByte()
                row[4 + x * 4] = 0xff.toByte()
            }
            repeat(height) { deflater.write(row) }
        }
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { output ->
            output.write(byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10))
            fun chunk(type: String, content: ByteArray) {
                val name = type.toByteArray(Charsets.US_ASCII)
                output.writeInt(content.size)
                output.write(name)
                output.write(content)
                val crc = CRC32().also {
                    it.update(name)
                    it.update(content)
                }
                output.writeInt(crc.value.toInt())
            }
            val header = ByteArrayOutputStream().also {
                DataOutputStream(it).use { data ->
                    data.writeInt(width)
                    data.writeInt(height)
                    data.write(byteArrayOf(8, 6, 0, 0, 0))
                }
            }.toByteArray()
            chunk("IHDR", header)
            chunk("IDAT", compressed.toByteArray())
            chunk("IEND", byteArrayOf())
        }
        return bytes.toByteArray()
    }
}
