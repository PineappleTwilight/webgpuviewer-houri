// KMK -->
package ca.mpreg.webgpuviewer.viewer

import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Chunked page entry animations: a page entering the continuous strip as many small pieces
 * instead of one sheet.
 *
 * The whole layout is pure and deterministic per seed: the draw calls this once per frame and
 * the pieces must not reshuffle between frames. Every style lays its rects out so they exactly
 * tile the page - no gap, no overlap - which is what lets each piece draw only its own source
 * region without double-blending.
 */

/** A rectangle in page fractions: 0..1 across the page width and down its height. */
data class PageEntryRect(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
) {
    val width: Float get() = right - left
    val height: Float get() = bottom - top
    val centerX: Float get() = (left + right) * 0.5f
    val centerY: Float get() = (top + bottom) * 0.5f
    val isEmpty: Boolean get() = width <= 0f || height <= 0f
}

/** Where a chunk slides in from. */
enum class PageEntryOrigin {
    /** Starts below its slot and slides up, like [PageEntryAnimation.CONNECTED_TILE]. */
    FROM_BOTTOM,

    /** Starts above its slot and slides down - the mirror used when scrolling back up. */
    FROM_TOP,

    /**
     * Starts to the right of its slot and slides left into it. The horizontal direction does
     * not mirror when scrolling back up; only the vertical one does.
     */
    FROM_RIGHT,
}

/**
 * One moving piece: its shape as disjoint rects that move together, where it enters from, and
 * when it runs on the animation's 0..1 progress axis ([start], [span]).
 */
data class PageEntryChunk(
    val rects: List<PageEntryRect>,
    val origin: PageEntryOrigin,
    val start: Float = 0f,
    val span: Float = 1f,
) {
    /** The bounding box of [rects], the piece's own centre and slide distance. */
    val bounds: PageEntryRect = PageEntryRect(
        left = rects.minOf { it.left },
        top = rects.minOf { it.top },
        right = rects.maxOf { it.right },
        bottom = rects.maxOf { it.bottom },
    )
}

/** Chunked styles run longer than one-page styles, because their pieces stagger. */
const val PAGE_ENTRY_CHUNK_DURATION_MS = 420

/** Assembler animates every tile, so it gets a little longer to read the same wave. */
const val PAGE_ENTRY_ASSEMBLER_DURATION_MS = 480

/** At most this many pieces per page: a taller page grows its pieces, not its draw calls. */
private const val MAX_CHUNKS = 48

/** How far a chunk starts from its slot, as a fraction of the page the offsets are in. */
private const val CHUNK_SLIDE_Y = 0.06f
private const val CHUNK_SLIDE_X = 0.08f

/** The last chunk starts at this fraction of the animation, leaving every piece settled by 1. */
private const val CHUNK_STAGGER = 0.7f

/** How long one chunk takes on the progress axis. */
private const val CHUNK_SPAN = 0.3f

/** Whether [animation] moves the page as chunks rather than as one sheet. */
fun pageEntryIsChunked(animation: PageEntryAnimation): Boolean = when (animation) {
    PageEntryAnimation.TILES,
    PageEntryAnimation.JIGSAW,
    PageEntryAnimation.ASSEMBLER,
    PageEntryAnimation.MASONRY,
    -> true
    else -> false
}

/**
 * Whether the current frame must use the chunked draw path. Only an entering page pays for it:
 * once settled, the page returns to the ordinary whole-page fast/tile draw instead of spending
 * dozens of source-rect draws for the rest of its life.
 */
fun pageEntryDrawsChunks(animation: PageEntryAnimation, progress: Float): Boolean =
    pageEntryIsChunked(animation) && progress.isFinite() && progress < 1f

/**
 * How long [animation] runs at [scale] of its own timing; chunked styles take longer because
 * their pieces stagger. 1 is exactly the style's timing, and a non-finite scale falls back to it.
 */
fun pageEntryDurationMs(animation: PageEntryAnimation, scale: Float = 1f): Int {
    val base = when (animation) {
        PageEntryAnimation.ASSEMBLER -> PAGE_ENTRY_ASSEMBLER_DURATION_MS
        PageEntryAnimation.TILES,
        PageEntryAnimation.JIGSAW,
        PageEntryAnimation.MASONRY,
        -> PAGE_ENTRY_CHUNK_DURATION_MS
        else -> PAGE_ENTRY_DURATION_MS
    }
    val effective = if (scale.isFinite()) scale.coerceAtLeast(0f) else 1f
    return (base * effective).roundToInt().coerceAtLeast(1)
}

/**
 * The frame [chunk] draws at [progress] (0..1): an eased slide in from its origin plus a quick
 * alpha ramp, in the same page-fraction unit as [pageEntryFrame]. At 1 every chunk is identity.
 */
fun chunkEntryFrame(chunk: PageEntryChunk, progress: Float): PageEntryFrame {
    if (!progress.isFinite()) return PageEntryFrame(1f)
    val p = progress.coerceIn(0f, 1f)
    val local = if (chunk.span <= 0f) {
        1f
    } else {
        ((p - chunk.start) / chunk.span).coerceIn(0f, 1f)
    }
    // Same ease-out cubic as the whole-page styles: fast arrival, gentle settle.
    val eased = 1f - (1f - local) * (1f - local) * (1f - local)
    val remaining = 1f - eased
    return PageEntryFrame(
        // Opaque almost at once; the slide is what the eye follows.
        alpha = (local * 3f).coerceIn(0f, 1f),
        offsetX = if (chunk.origin == PageEntryOrigin.FROM_RIGHT) remaining * CHUNK_SLIDE_X else 0f,
        offsetY = when (chunk.origin) {
            PageEntryOrigin.FROM_BOTTOM -> remaining * CHUNK_SLIDE_Y
            PageEntryOrigin.FROM_TOP -> -remaining * CHUNK_SLIDE_Y
            else -> 0f
        },
    )
}

/**
 * Where an entering page is drawn: the rect it settles into on screen, the page's own size and
 * the part of the page that is visible. The visible part fills the settled rect, so the page's
 * own pixels map through it - the crop when the page is trimmed, the whole page otherwise.
 *
 * The page's pixels are its own: a 1080-wide page stays 1080 pixels wide here whatever it is
 * scaled to on screen. Mixing the two up puts every piece thousands of pixels off its slot,
 * which is what made the chunked styles look like they never rendered at all.
 */
data class PageEntryPlacement(
    val left: Float,
    val top: Float,
    val width: Float,
    val height: Float,
    val pageWidth: Float,
    val pageHeight: Float,
    val visibleLeft: Float = 0f,
    val visibleTop: Float = 0f,
    val visibleWidth: Float = pageWidth,
    val visibleHeight: Float = pageHeight,
    /**
     * The height [PageEntryFrame.offsetY] is a fraction of. Defaults to the settled height, so
     * a piece slides by a fraction of the page it belongs to; the continuous state passes the
     * viewport instead, so a long page's pieces move the same on-screen distance as a short
     * page's instead of racing across the page in the same time.
     */
    val offsetHeight: Float = height,
)

/**
 * The screen x of a page coordinate. [frame]'s scale turns the piece around its own centre and
 * its offset slides it in; the horizontal offset is a fraction of the settled width, which is
 * the same content column for every page.
 */
fun pageEntryPieceX(
    placement: PageEntryPlacement,
    bounds: PageEntryRect,
    frame: PageEntryFrame,
    pageX: Float,
): Float {
    val visibleWidth = placement.visibleWidth
    if (!(visibleWidth > 0f) || !(placement.width > 0f)) return placement.left
    val perPixel = placement.width / visibleWidth
    val mapped = placement.left + (pageX - placement.visibleLeft) * perPixel
    val pivot = placement.left +
        (bounds.centerX * placement.pageWidth - placement.visibleLeft) * perPixel
    return pivot + (mapped - pivot) * frame.scale + frame.offsetX * placement.width
}

/**
 * The screen y of a page coordinate - the vertical counterpart of [pageEntryPieceX]. The
 * vertical offset is a fraction of [PageEntryPlacement.offsetHeight], which the continuous
 * state sets to the viewport so every page slides the same on-screen distance.
 */
fun pageEntryPieceY(
    placement: PageEntryPlacement,
    bounds: PageEntryRect,
    frame: PageEntryFrame,
    pageY: Float,
): Float {
    val visibleHeight = placement.visibleHeight
    if (!(visibleHeight > 0f) || !(placement.height > 0f)) return placement.top
    val perPixel = placement.height / visibleHeight
    val mapped = placement.top + (pageY - placement.visibleTop) * perPixel
    val pivot = placement.top +
        (bounds.centerY * placement.pageHeight - placement.visibleTop) * perPixel
    return pivot + (mapped - pivot) * frame.scale + frame.offsetY * placement.offsetHeight
}

/**
 * Pieces of [animation] for one page, laid out deterministically from [seed] so the same page
 * keeps the same pieces for every frame of its entry. [pageWidth]/[pageHeight] only pick how
 * many rows the page is cut into. [fromTop] mirrors the layout for a page that entered from
 * above, as one does when scrolling back up. Returns nothing for a non-chunked style or an
 * unsized page.
 */
fun pageEntryChunks(
    animation: PageEntryAnimation,
    seed: Long,
    pageWidth: Float,
    pageHeight: Float,
    fromTop: Boolean = false,
): List<PageEntryChunk> {
    if (!pageEntryIsChunked(animation)) return emptyList()
    if (!(pageWidth > 0f) || !(pageHeight > 0f)) return emptyList()
    if (!pageWidth.isFinite() || !pageHeight.isFinite()) return emptyList()

    val random = EntryRandom(seed)
    // How many rows a page of this shape reads as; roughly square-ish pieces.
    val aspect = pageHeight / pageWidth
    val rows = (aspect * 6f).roundToInt().coerceIn(4, 12)
    val layout = when (animation) {
        PageEntryAnimation.TILES -> tileRows(rows)
        PageEntryAnimation.JIGSAW -> jigsawRows(rows, random)
        PageEntryAnimation.ASSEMBLER -> assemblerTiles(rows)
        PageEntryAnimation.MASONRY -> masonryBlocks(aspect, random)
        else -> return emptyList()
    }
    return (if (fromTop) layout.reversedVertically() else layout).staggered()
}

/**
 * Mirrors a layout for a page entering from above. Only the vertical direction flips: the
 * stagger runs bottom to top and bottom-origin pieces slide down. Horizontal motion keeps its
 * direction, and within a row the reading order stays left to right.
 */
private fun List<PageEntryChunk>.reversedVertically(): List<PageEntryChunk> =
    map { chunk ->
        chunk.copy(
            origin = when (chunk.origin) {
                PageEntryOrigin.FROM_BOTTOM -> PageEntryOrigin.FROM_TOP
                PageEntryOrigin.FROM_TOP -> PageEntryOrigin.FROM_BOTTOM
                else -> chunk.origin
            },
        )
    }.sortedWith(compareByDescending<PageEntryChunk> { it.bounds.top }.thenBy { it.bounds.left })

/** Full-width rows, each snapping onto the one above - a sheet being laid down row by row. */
private fun tileRows(rows: Int): List<PageEntryChunk> =
    (0 until rows).map { row ->
        PageEntryChunk(
            rects = listOf(rowRect(row, rows)),
            origin = PageEntryOrigin.FROM_BOTTOM,
        )
    }

/**
 * Three interlocking chunks per row. Boundaries carry a step on the row's lower half, so the
 * neighbouring pieces have complementary notches and fit exactly together.
 */
private fun jigsawRows(rows: Int, random: EntryRandom): List<PageEntryChunk> {
    val chunks = ArrayList<PageEntryChunk>(rows * 3)
    for (row in 0 until rows) {
        val top = row.toFloat() / rows
        val bottom = (row + 1).toFloat() / rows
        val mid = (top + bottom) * 0.5f
        val b1 = random.between(0.24f, 0.38f)
        val b2 = random.between(0.62f, 0.76f)
        // The step stays small enough that every bottom rect keeps a positive width.
        val tab = min(0.05f, min(b1, 1f - b2) * 0.5f)
        // Alternate the step direction per boundary and row, so the pattern reads varied
        // while each pair of neighbours still fits.
        val s1 = if (row % 2 == 0) tab else -tab
        val s2 = if (row % 2 == 0) -tab else tab
        chunks += PageEntryChunk(
            rects = listOf(
                PageEntryRect(0f, top, b1, mid),
                PageEntryRect(0f, mid, b1 + s1, bottom),
            ),
            origin = PageEntryOrigin.FROM_BOTTOM,
        )
        chunks += PageEntryChunk(
            rects = listOf(
                PageEntryRect(b1, top, b2, mid),
                PageEntryRect(b1 + s1, mid, b2 + s2, bottom),
            ),
            origin = PageEntryOrigin.FROM_RIGHT,
        )
        chunks += PageEntryChunk(
            rects = listOf(
                PageEntryRect(b2, top, 1f, mid),
                PageEntryRect(b2 + s2, mid, 1f, bottom),
            ),
            origin = PageEntryOrigin.FROM_RIGHT,
        )
    }
    return chunks
}

/** Every tile its own piece: the first of a row from below, the rest from the right. */
private fun assemblerTiles(rows: Int): List<PageEntryChunk> {
    val columns = 3
    val chunks = ArrayList<PageEntryChunk>(rows * columns)
    for (row in 0 until rows) {
        for (column in 0 until columns) {
            val left = column.toFloat() / columns
            val top = row.toFloat() / rows
            chunks += PageEntryChunk(
                rects = listOf(
                    PageEntryRect(
                        left,
                        top,
                        (column + 1).toFloat() / columns,
                        (row + 1).toFloat() / rows,
                    ),
                ),
                origin = if (column == 0) PageEntryOrigin.FROM_BOTTOM else PageEntryOrigin.FROM_RIGHT,
            )
        }
    }
    return chunks
}

/** Offset columns of varied block heights, each block snapping onto the one above it. */
private fun masonryBlocks(aspect: Float, random: EntryRandom): List<PageEntryChunk> {
    val columns = if (aspect > 2f) 3 else 2
    data class Block(val column: Int, val top: Float, val bottom: Float)

    val blocks = ArrayList<Block>()
    for (column in 0 until columns) {
        var top = 0f
        while (top < 1f - 0.001f) {
            val remaining = 1f - top
            val height = if (remaining <= 0.28f) remaining else random.between(0.12f, 0.24f)
            blocks += Block(column, top, top + height)
            top += height
        }
    }
    // Bricks lay down in reading order across the columns, each one settling onto what is
    // already above it in its own column.
    return blocks
        .sortedWith(compareBy({ it.top }, { it.column }))
        .take(MAX_CHUNKS)
        .map { block ->
            PageEntryChunk(
                rects = listOf(
                    PageEntryRect(
                        block.column.toFloat() / columns,
                        block.top,
                        (block.column + 1).toFloat() / columns,
                        block.bottom,
                    ),
                ),
                origin = PageEntryOrigin.FROM_BOTTOM,
            )
        }
}

private fun rowRect(row: Int, rows: Int): PageEntryRect = PageEntryRect(
    left = 0f,
    top = row.toFloat() / rows,
    right = 1f,
    bottom = (row + 1).toFloat() / rows,
)

/** Give each piece its slot on the progress axis: sequential, overlapping like a wave. */
private fun List<PageEntryChunk>.staggered(): List<PageEntryChunk> {
    val count = size
    if (count == 0) return this
    if (count == 1) return listOf(first().copy(start = 0f, span = 1f))
    return mapIndexed { index, chunk ->
        chunk.copy(
            start = CHUNK_STAGGER * index / (count - 1),
            span = CHUNK_SPAN,
        )
    }
}

/** Small deterministic PRNG (xorshift64*), so a page's pieces are stable across frames. */
private class EntryRandom(seed: Long) {
    private var state: Long = if (seed == 0L) 0x2545F4914F6CDD1DL else seed

    private fun nextBits(): Long {
        var x = state
        x = x xor (x ushr 12)
        x = x xor (x shl 25)
        x = x xor (x ushr 27)
        state = x
        return x * 2685821657736338717L
    }

    /** Uniform in 0 until 1. */
    private fun nextFloat(): Float = ((nextBits() ushr 40).toFloat()) / (1 shl 24).toFloat()

    fun between(from: Float, to: Float): Float = from + (to - from) * nextFloat()
}
// KMK <--
