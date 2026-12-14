// KMK -->
package ca.mpreg.webgpuviewer.viewer

import kotlin.math.max
import kotlin.math.min

/**
 * How a continuous page enters the viewport the first time it is drawn.
 *
 * [CONNECTED_TILE] is the default: the new page's top edge starts below its slot and slides up
 * to lock against the previous page's bottom edge, so a scrolling strip reads as one continuous
 * sheet being laid down rather than as cards appearing.
 */
enum class PageEntryAnimation {
    /** Appears at once. */
    NONE,

    /** Quickly slides up into its slot and locks against the previous page (default). */
    CONNECTED_TILE,

    /** Fades in from the page background. */
    FADE_IN,

    /** Fades in while growing from slightly smaller. */
    GROW_IN,

    /** Fades in while sliding from the reading-direction side. */
    SLIDE_SIDE,

    /** Rows slide up one after another and snap onto the row above. */
    TILES,

    /** Three interlocking chunks per row: the first from below, the rest from the right. */
    JIGSAW,

    /** Like [JIGSAW] for every single tile - the most draw-call heavy style. */
    ASSEMBLER,

    /** Offset columns of varied blocks, each sliding up onto the block above it. */
    MASONRY,
}

/**
 * One entry frame, as fractions of the page: [alpha] 0..1, [offsetX] and [offsetY] of its width
 * and height, and [scale] around its centre. Identity is alpha 1, offsets 0, scale 1.
 *
 * The continuous viewer normalizes the vertical offset against the viewport rather than the
 * page's own height, so a long page does not slide proportionally farther - and so read as
 * faster - in the same duration. See [PageEntryPlacement.offsetHeight].
 */
data class PageEntryFrame(
    val alpha: Float,
    val offsetX: Float = 0f,
    val offsetY: Float = 0f,
    val scale: Float = 1f,
)

/** Entry length; short enough to read as the page settling, long enough to see. */
const val PAGE_ENTRY_DURATION_MS = 180

/** How far a connected tile starts below its slot, as a fraction of the page height. */
private const val CONNECTED_TILE_SHIFT = 0.06f

/** The scale a growing page starts at. */
private const val GROW_FROM = 0.92f

/** How far a side-entering page starts from its slot, as a fraction of the page width. */
private const val SLIDE_SIDE_SHIFT = 0.08f

/**
 * The frame [animation] draws at [progress] (0..1), for a page entering from [side] (+1 = the
 * reading direction's forward edge, -1 = the other). [fromTop] mirrors every directional style
 * for a page that entered from above, as one does when scrolling back up. Pure, so the motion is
 * assertable without a GPU: `PageEntryMotionTest` pins every style's endpoints, monotonicity and
 * bounds.
 */
fun pageEntryFrame(
    animation: PageEntryAnimation,
    progress: Float,
    side: Float = 1f,
    fromTop: Boolean = false,
): PageEntryFrame {
    if (!progress.isFinite()) return PageEntryFrame(1f)
    val p = progress.coerceIn(0f, 1f)
    // Ease-out cubic: most of the motion happens immediately and the page settles gently.
    val eased = 1f - (1f - p) * (1f - p) * (1f - p)
    val remaining = 1f - eased
    // A zero or non-finite side still enters from the reading direction.
    val direction = if (side.isFinite() && side < 0f) -1f else 1f
    // Entering from above mirrors every directional slide: down instead of up, left instead
    // of right.
    val vertical = if (fromTop) -1f else 1f
    return when (animation) {
        PageEntryAnimation.NONE -> PageEntryFrame(1f)
        PageEntryAnimation.CONNECTED_TILE -> PageEntryFrame(
            // Opaque almost at once; the slide is what the eye follows.
            alpha = (p * 3f).coerceIn(0f, 1f),
            offsetY = remaining * CONNECTED_TILE_SHIFT * vertical,
        )
        PageEntryAnimation.FADE_IN -> PageEntryFrame(alpha = eased)
        PageEntryAnimation.GROW_IN -> PageEntryFrame(
            alpha = eased,
            scale = GROW_FROM + (1f - GROW_FROM) * eased,
        )
        PageEntryAnimation.SLIDE_SIDE -> PageEntryFrame(
            alpha = eased,
            // Horizontal motion keeps its direction when scrolling back up.
            offsetX = remaining * SLIDE_SIDE_SHIFT * direction,
        )
        // Chunked styles move their pieces, never the page as a whole - see [pageEntryChunks]
        // and [chunkEntryFrame].
        PageEntryAnimation.TILES,
        PageEntryAnimation.JIGSAW,
        PageEntryAnimation.ASSEMBLER,
        PageEntryAnimation.MASONRY,
        -> PageEntryFrame(1f)
    }
}

/** Whether [animation] needs per-frame redraws at all; a static style must not wake the renderer. */
fun pageEntryAnimates(animation: PageEntryAnimation): Boolean = animation != PageEntryAnimation.NONE

/**
 * Whether a page occupying [pageTop]..[pageTop] + [pageHeight] intersects the viewport
 * [viewportTop]..[viewportBottom], all in document space.
 *
 * This gates the entry clock, and it is the whole difference between an animation and a page that
 * zaps in: the render walk includes decoded pages up to a tile beyond either viewport edge so their
 * tiles can be prepared. Starting the clock on that snapshot spends the motion off screen - by the
 * time the page scrolls into view its 180 ms are over and it appears settled. Only pages the reader
 * can actually see may consume their entry.
 *
 * Degenerate inputs (zero height, inverted viewport, non-finite values) answer false, so a bad
 * measurement can never start a permanently animating clock.
 */
fun pageEntryInViewport(
    pageTop: Float,
    pageHeight: Float,
    viewportTop: Float,
    viewportBottom: Float,
): Boolean {
    if (!pageTop.isFinite() || !pageHeight.isFinite()) return false
    if (!viewportTop.isFinite() || !viewportBottom.isFinite()) return false
    if (pageHeight <= 0f || viewportBottom <= viewportTop) return false
    return pageTop < viewportBottom && pageTop + pageHeight > viewportTop
}

/**
 * A progress delta per frame from the elapsed time, so the motion is time-based, not frame-based.
 * [durationMs] is the style's own length - chunked styles stagger their pieces and run longer.
 */
fun pageEntryProgress(
    elapsedMs: Long,
    durationMs: Int = PAGE_ENTRY_DURATION_MS,
): Float =
    if (elapsedMs <= 0L) 0f else (elapsedMs.toFloat() / durationMs.coerceAtLeast(1)).coerceIn(0f, 1f)

/** How many entries may wait behind the running one before later pages skip their animation. */
const val PAGE_ENTRY_QUEUE_LIMIT = 4

/**
 * How far into the previous page's entry the next queued page may start, as a fraction of the
 * entry's duration.
 *
 * Half: by then the ease-out has spent ~87% of the previous page's motion, so the next page's
 * own slide dominates the seam between them. Waiting for the previous page to finish instead
 * ran a burst of pages one whole duration apart - at a long duration setting a chapter opened
 * to a strip that filled in one page at a time for seconds.
 */
const val PAGE_ENTRY_STAGGER_FRACTION = 0.5f

/** The minimum gap between two entry starts for a [durationMs]-long entry, in nanoseconds. */
fun pageEntryStaggerNanos(durationMs: Int): Long =
    durationMs.coerceAtLeast(1).toLong() * (PAGE_ENTRY_STAGGER_FRACTION * 1_000_000).toLong()

/** At most this many pages run an entry at once, bounding the per-frame entry draw work. */
const val PAGE_ENTRY_MAX_CONCURRENT = 2

/**
 * Whether the next queued page may start: no more than [PAGE_ENTRY_MAX_CONCURRENT] entries run
 * at once, and a start is spaced from the previous one by [pageEntryStaggerNanos].
 */
fun pageEntryMayStart(
    nowNanos: Long,
    lastStartNanos: Long,
    durationMs: Int,
    running: Int,
): Boolean = running < PAGE_ENTRY_MAX_CONCURRENT &&
    (lastStartNanos == 0L || nowNanos - lastStartNanos >= pageEntryStaggerNanos(durationMs))

/** A page waiting to start its entry, with the facts that decide its turn. */
data class EntryCandidate<T>(
    val item: T,
    /** How much of the viewport the page covers, 0..1 - see [pageVisibleFraction]. */
    val visibleFraction: Float,
    /** The page being read: always first. */
    val isReadThrough: Boolean,
    /** Reading order of travel; the final tie-break. */
    val order: Int,
)

/**
 * Admission order for pages entering in the same frame: the read-through page first, then the
 * most visible, then reading order. With a bounded queue, ranking by visibility keeps the
 * animation on the page the reader is looking at instead of whichever page happened to be
 * walked first.
 */
fun <T> rankEntryCandidates(candidates: List<EntryCandidate<T>>): List<T> = candidates
    .sortedWith(
        compareByDescending<EntryCandidate<T>> { it.isReadThrough }
            .thenByDescending { it.visibleFraction }
            .thenBy { it.order },
    )
    .map { it.item }

/**
 * The part of the viewport [pageTop]..[pageTop] + [pageHeight] covers, 0..1: the overlap over
 * the smaller of the page and the viewport, so a short page reads fully visible at 1 and a tall
 * page filling the viewport does too. Degenerate geometry answers 0.
 */
fun pageVisibleFraction(
    pageTop: Float,
    pageHeight: Float,
    viewportTop: Float,
    viewportBottom: Float,
): Float {
    if (!pageTop.isFinite() || !pageHeight.isFinite()) return 0f
    if (!viewportTop.isFinite() || !viewportBottom.isFinite()) return 0f
    if (pageHeight <= 0f || viewportBottom <= viewportTop) return 0f
    val overlap = min(pageTop + pageHeight, viewportBottom) - max(pageTop, viewportTop)
    if (overlap <= 0f) return 0f
    return (overlap / min(pageHeight, viewportBottom - viewportTop)).coerceIn(0f, 1f)
}

/**
 * Orders page entry animations: starts are staggered into the previous entry, and pages that
 * stream in together wait their turn instead of all starting on the same frame.
 *
 * Generic and Android-free so the real rule runs in an offline harness. Order is admission
 * order - the caller feeds pages in the reading order of travel - and the caller drops pages
 * that leave the render walk.
 */
class PageEntryQueue<T>(private val limit: Int = PAGE_ENTRY_QUEUE_LIMIT) {
    private val waiting = ArrayDeque<T>()

    val isEmpty: Boolean get() = waiting.isEmpty()

    /** Adds [item] at the back; false when it already waits or the queue is full. */
    fun enqueue(item: T): Boolean {
        if (item in waiting) return false
        if (waiting.size >= limit) return false
        waiting.addLast(item)
        return true
    }

    /** Adds [item] at the front, ahead of everything waiting; a full queue grows by one. */
    fun enqueueFirst(item: T): Boolean {
        if (item in waiting) return false
        waiting.addFirst(item)
        return true
    }

    /** Drops every waiting item [keep] rejects, so a page that left the walk cannot wait forever. */
    fun retain(keep: (T) -> Boolean) {
        waiting.removeAll { !keep(it) }
    }

    /** Takes the next item to animate, if any. */
    fun poll(): T? = waiting.removeFirstOrNull()

    fun clear() = waiting.clear()
}
// KMK <--
