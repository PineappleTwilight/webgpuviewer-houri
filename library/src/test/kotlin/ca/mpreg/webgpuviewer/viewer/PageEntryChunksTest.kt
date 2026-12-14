package ca.mpreg.webgpuviewer.viewer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class PageEntryChunksTest {

    private val chunked = listOf(
        PageEntryAnimation.TILES,
        PageEntryAnimation.JIGSAW,
        PageEntryAnimation.ASSEMBLER,
        PageEntryAnimation.MASONRY,
    )

    private fun chunks(
        style: PageEntryAnimation,
        seed: Long = 7L,
        width: Float = 1080f,
        height: Float = 1600f,
    ) = pageEntryChunks(style, seed, width, height)

    @Test
    fun onlyTheNewStylesAreChunked() {
        chunked.forEach { assertTrue("$it", pageEntryIsChunked(it)) }
        PageEntryAnimation.entries.filter { it !in chunked }.forEach {
            assertFalse("$it", pageEntryIsChunked(it))
            assertTrue("$it has no chunks", chunks(it).isEmpty())
        }
    }

    @Test
    fun everyChunkedStyleProducesPieces() {
        chunked.forEach { assertTrue("$it", chunks(it).size >= 2) }
    }

    @Test
    fun onlyAnEnteringPageUsesTheChunkedDrawPath() {
        chunked.forEach { style ->
            assertTrue("$style starts chunked", pageEntryDrawsChunks(style, 0f))
            assertTrue("$style still entering", pageEntryDrawsChunks(style, 0.999f))
            assertFalse("$style settles to the ordinary draw", pageEntryDrawsChunks(style, 1f))
            assertFalse("$style stays settled", pageEntryDrawsChunks(style, 2f))
            assertFalse("$style rejects NaN", pageEntryDrawsChunks(style, Float.NaN))
        }
        PageEntryAnimation.entries.filter { it !in chunked }.forEach { style ->
            assertFalse("$style never chunks", pageEntryDrawsChunks(style, 0f))
        }
    }

    @Test
    fun piecesExactlyTileThePage() {
        for (style in chunked) {
            for (seed in listOf(1L, 7L, 42L, -3L)) {
                for (size in listOf(1080f to 1600f, 1080f to 9000f, 1600f to 900f)) {
                    val pieces = chunks(style, seed, size.first, size.second)
                    val rects = pieces.flatMap { it.rects }
                    // Full area, and every sample point covered: together that is exactly a
                    // tiling with no gap and no overlap.
                    val area = rects.sumOf { (it.width * it.height).toDouble() }.toFloat()
                    assertEquals("$style seed=$seed area", 1f, area, 0.001f)
                    for (gx in 0 until 40) {
                        for (gy in 0 until 40) {
                            val px = (gx + 0.5f) / 40f
                            val py = (gy + 0.5f) / 40f
                            val covering = rects.count {
                                px >= it.left && px <= it.right && py >= it.top && py <= it.bottom
                            }
                            assertTrue(
                                "$style seed=$seed $(size) point ($px,$py) covered $covering times",
                                covering >= 1,
                            )
                        }
                    }
                }
            }
        }
    }

    @Test
    fun layoutIsDeterministicPerSeed() {
        chunked.forEach { style ->
            assertEquals(style.toString(), chunks(style, 7L), chunks(style, 7L))
        }
        // The random styles differ between pages; a fixed layout would defeat the point.
        assertTrue(
            chunks(PageEntryAnimation.JIGSAW, 7L) != chunks(PageEntryAnimation.JIGSAW, 8L),
        )
    }

    @Test
    fun chunksStaggerInOrderAndSettleByOne() {
        chunked.forEach { style ->
            val pieces = chunks(style)
            assertEquals(style.toString(), 0f, pieces.first().start, 0f)
            var previous = -1f
            pieces.forEach {
                assertTrue("$style starts in order", it.start >= previous - 0.0001f)
                previous = it.start
                assertTrue("$style starts inside", it.start in 0f..1f)
                assertTrue("$style ends by one", it.start + it.span <= 1f + 0.0001f)
            }
            assertTrue("$style last piece starts late", pieces.last().start > 0.5f)
        }
    }

    @Test
    fun everyChunkSettlesAtIdentity() {
        chunked.forEach { style ->
            chunks(style).forEach { chunk ->
                val frame = chunkEntryFrame(chunk, 1f)
                assertEquals(1f, frame.alpha, 0.0001f)
                assertEquals(0f, frame.offsetX, 0.0001f)
                assertEquals(0f, frame.offsetY, 0.0001f)
                assertEquals(1f, frame.scale, 1f)
            }
        }
    }

    @Test
    fun chunksStartInvisibleAndSlideFromTheirOrigin() {
        chunked.forEach { style ->
            chunks(style).forEach { chunk ->
                val start = chunkEntryFrame(chunk, 0f)
                assertEquals("$style starts invisible", 0f, start.alpha, 0.0001f)
                when (chunk.origin) {
                    PageEntryOrigin.FROM_BOTTOM -> {
                        assertTrue("$style slides up", start.offsetY > 0f)
                        assertEquals(0f, start.offsetX, 0f)
                    }
                    PageEntryOrigin.FROM_TOP -> {
                        assertTrue("$style slides down", start.offsetY < 0f)
                        assertEquals(0f, start.offsetX, 0f)
                    }
                    PageEntryOrigin.FROM_RIGHT -> {
                        assertTrue("$style slides from the right", start.offsetX > 0f)
                        assertEquals(0f, start.offsetY, 0f)
                    }
                }
            }
        }
    }

    @Test
    fun enteringFromAboveMirrorsOnlyTheVerticalDirection() {
        for (style in chunked) {
            val forward = chunks(style)
            val backward = pageEntryChunks(style, 7L, 1080f, 1600f, fromTop = true)
            assertEquals(
                "$style keeps the same pieces",
                forward.map { it.rects }.toSet(),
                backward.map { it.rects }.toSet(),
            )
            assertTrue(
                "$style staggers bottom to top when entering from above",
                backward.first().bounds.top >= backward.last().bounds.top,
            )
            assertFalse(
                "$style mirrors vertical origins",
                backward.any { it.origin == PageEntryOrigin.FROM_BOTTOM },
            )
            assertEquals(
                "$style does not mirror horizontal origins",
                forward.count { it.origin == PageEntryOrigin.FROM_RIGHT },
                backward.count { it.origin == PageEntryOrigin.FROM_RIGHT },
            )
        }
        assertTrue(pageEntryFrame(PageEntryAnimation.CONNECTED_TILE, 0f, fromTop = true).offsetY < 0f)
        assertEquals(
            pageEntryFrame(PageEntryAnimation.SLIDE_SIDE, 0f).offsetX,
            pageEntryFrame(PageEntryAnimation.SLIDE_SIDE, 0f, fromTop = true).offsetX,
            0f,
        )
    }

    @Test
    fun aChunkWaitsForItsTurn() {
        val pieces = chunks(PageEntryAnimation.TILES)
        val late = pieces.last()
        // The last piece has not started while the first one is halfway through its own span.
        val earlyProgress = pieces.first().start + pieces.first().span * 0.5f
        assertEquals(0f, chunkEntryFrame(late, earlyProgress).alpha, 0f)
    }

    @Test
    fun chunkedStylesRunLongerThanTheWholePageOnes() {
        chunked.forEach {
            assertTrue("$it", pageEntryDurationMs(it) > pageEntryDurationMs(PageEntryAnimation.CONNECTED_TILE))
        }
        assertEquals(
            PAGE_ENTRY_DURATION_MS,
            pageEntryDurationMs(PageEntryAnimation.CONNECTED_TILE),
        )
        assertEquals(
            PAGE_ENTRY_CHUNK_DURATION_MS,
            pageEntryDurationMs(PageEntryAnimation.TILES),
        )
        assertEquals(
            PAGE_ENTRY_ASSEMBLER_DURATION_MS,
            pageEntryDurationMs(PageEntryAnimation.ASSEMBLER),
        )
    }

    @Test
    fun durationScalesWithTheSetting() {
        assertEquals(PAGE_ENTRY_DURATION_MS, pageEntryDurationMs(PageEntryAnimation.CONNECTED_TILE, 1f))
        assertEquals(
            PAGE_ENTRY_DURATION_MS * 2,
            pageEntryDurationMs(PageEntryAnimation.CONNECTED_TILE, 2f),
        )
        assertEquals(
            PAGE_ENTRY_CHUNK_DURATION_MS / 2,
            pageEntryDurationMs(PageEntryAnimation.TILES, 0.5f),
        )
        assertEquals(
            PAGE_ENTRY_ASSEMBLER_DURATION_MS,
            pageEntryDurationMs(PageEntryAnimation.ASSEMBLER, 0.5f) * 2,
        )
        // A zero scale is instant but never a division by zero, and a bad value keeps the timing.
        assertEquals(1, pageEntryDurationMs(PageEntryAnimation.CONNECTED_TILE, 0f))
        assertEquals(
            PAGE_ENTRY_DURATION_MS,
            pageEntryDurationMs(PageEntryAnimation.CONNECTED_TILE, Float.NaN),
        )
    }

    @Test
    fun framesStayBoundedAndMonotonic() {
        chunked.forEach { style ->
            chunks(style).forEach { chunk ->
                var previous = chunkEntryFrame(chunk, 0f)
                for (step in 1..20) {
                    val frame = chunkEntryFrame(chunk, step / 20f)
                    assertTrue("$style alpha range", frame.alpha in 0f..1f)
                    assertTrue("$style alpha grows", frame.alpha >= previous.alpha - 0.0001f)
                    assertTrue(
                        "$style offsets shrink",
                        abs(frame.offsetX) <= abs(previous.offsetX) + 0.0001f &&
                            abs(frame.offsetY) <= abs(previous.offsetY) + 0.0001f,
                    )
                    previous = frame
                }
            }
        }
    }

    @Test
    fun unsizedPagesHaveNoChunks() {
        chunked.forEach { style ->
            assertTrue(chunks(style, width = 0f).isEmpty())
            assertTrue(chunks(style, height = -1f).isEmpty())
            assertTrue(chunks(style, width = Float.NaN).isEmpty())
        }
    }

    @Test
    fun progressWithADurationIsTimeBased() {
        assertEquals(0.5f, pageEntryProgress(PAGE_ENTRY_CHUNK_DURATION_MS / 2L, PAGE_ENTRY_CHUNK_DURATION_MS), 0.01f)
        assertEquals(1f, pageEntryProgress(PAGE_ENTRY_CHUNK_DURATION_MS.toLong(), PAGE_ENTRY_CHUNK_DURATION_MS), 0f)
        assertEquals(1f, pageEntryProgress(999_999L, 0), 0f)
    }

    private fun placement(
        left: Float = 100f,
        top: Float = 200f,
        width: Float = 1080f,
        height: Float = 1600f,
        pageWidth: Float = 1080f,
        pageHeight: Float = 1600f,
        visibleLeft: Float = 0f,
        visibleTop: Float = 0f,
        visibleWidth: Float = pageWidth,
        visibleHeight: Float = pageHeight,
        offsetHeight: Float = height,
    ) = PageEntryPlacement(
        left = left,
        top = top,
        width = width,
        height = height,
        pageWidth = pageWidth,
        pageHeight = pageHeight,
        visibleLeft = visibleLeft,
        visibleTop = visibleTop,
        visibleWidth = visibleWidth,
        visibleHeight = visibleHeight,
        offsetHeight = offsetHeight,
    )

    private val wholePage = PageEntryRect(0f, 0f, 1f, 1f)

    @Test
    fun thePagesOwnPixelsMapAcrossTheSettledRect() {
        // The regression: page pixels used to be mapped as if they were page fractions, which
        // put every piece thousands of pixels off its slot and drew nothing at all.
        val place = placement()
        val frame = PageEntryFrame(alpha = 1f)
        assertEquals(100f, pageEntryPieceX(place, wholePage, frame, 0f), 0.001f)
        assertEquals(1180f, pageEntryPieceX(place, wholePage, frame, 1080f), 0.001f)
        assertEquals(640f, pageEntryPieceX(place, wholePage, frame, 540f), 0.001f)
        assertEquals(200f, pageEntryPieceY(place, wholePage, frame, 0f), 0.001f)
        assertEquals(1800f, pageEntryPieceY(place, wholePage, frame, 1600f), 0.001f)
        assertEquals(1000f, pageEntryPieceY(place, wholePage, frame, 800f), 0.001f)
    }

    @Test
    fun everyPieceLandsInsideTheSettledRect() {
        val place = placement()
        val frame = PageEntryFrame(alpha = 1f)
        for (style in chunked) {
            for (chunk in chunks(style)) {
                val left = pageEntryPieceX(place, chunk.bounds, frame, chunk.bounds.left * 1080f)
                val right = pageEntryPieceX(place, chunk.bounds, frame, chunk.bounds.right * 1080f)
                val top = pageEntryPieceY(place, chunk.bounds, frame, chunk.bounds.top * 1600f)
                val bottom = pageEntryPieceY(place, chunk.bounds, frame, chunk.bounds.bottom * 1600f)
                assertTrue("$style piece left", left >= 99.9f)
                assertTrue("$style piece right", right <= 1180.1f)
                assertTrue("$style piece top", top >= 199.9f)
                assertTrue("$style piece bottom", bottom <= 1800.1f)
            }
        }
    }

    @Test
    fun theCropFillsTheSettledRect() {
        // The settled rect is the visible part of the page: a trimmed page is shorter on screen
        // than the page's own pixels.
        val place = placement(
            left = 0f,
            top = 0f,
            height = 1000f,
            visibleLeft = 100f,
            visibleTop = 200f,
            visibleWidth = 980f,
            visibleHeight = 1000f,
        )
        val frame = PageEntryFrame(alpha = 1f)
        assertEquals(0f, pageEntryPieceX(place, wholePage, frame, 100f), 0.001f)
        assertEquals(1080f, pageEntryPieceX(place, wholePage, frame, 1080f), 0.001f)
        assertEquals(0f, pageEntryPieceY(place, wholePage, frame, 200f), 0.001f)
        assertEquals(1000f, pageEntryPieceY(place, wholePage, frame, 1200f), 0.001f)
    }

    @Test
    fun aPieceScalesAroundItsOwnCentre() {
        val place = placement(left = 0f, top = 0f)
        val bounds = PageEntryRect(0.25f, 0.25f, 0.75f, 0.75f)
        val frame = PageEntryFrame(alpha = 1f, scale = 0.5f)
        assertEquals(540f, pageEntryPieceX(place, bounds, frame, 540f), 0.001f)
        assertEquals(800f, pageEntryPieceY(place, bounds, frame, 800f), 0.001f)
        assertEquals(405f, pageEntryPieceX(place, bounds, frame, 270f), 0.001f)
        assertEquals(600f, pageEntryPieceY(place, bounds, frame, 400f), 0.001f)
    }

    @Test
    fun aPieceSlidesByAFractionOfThePage() {
        val place = placement(left = 0f, top = 0f)
        val frame = PageEntryFrame(alpha = 1f, offsetX = 0.08f, offsetY = 0.06f)
        assertEquals(0.08f * 1080f, pageEntryPieceX(place, wholePage, frame, 0f), 0.001f)
        assertEquals(0.06f * 1600f, pageEntryPieceY(place, wholePage, frame, 0f), 0.001f)
    }

    @Test
    fun theVerticalSlideIsNormalizedByTheOffsetHeight() {
        // The continuous state passes the viewport as the offset height: a page ten times
        // taller must not slide ten times the distance in the same duration.
        val frame = PageEntryFrame(alpha = 1f, offsetY = 0.06f)
        val short = placement(left = 0f, top = 0f, height = 500f, pageHeight = 500f, offsetHeight = 1000f)
        val tall = placement(left = 0f, top = 0f, height = 5000f, pageHeight = 5000f, offsetHeight = 1000f)
        assertEquals(60f, pageEntryPieceY(short, wholePage, frame, 0f), 0.001f)
        assertEquals(60f, pageEntryPieceY(tall, wholePage, frame, 0f), 0.001f)
        // With the default (the page's own height) the tall page slides ten times as far.
        val tallUnnormalized = placement(left = 0f, top = 0f, height = 5000f, pageHeight = 5000f)
        assertEquals(300f, pageEntryPieceY(tallUnnormalized, wholePage, frame, 0f), 0.001f)
    }
}
