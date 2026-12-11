// KMK -->
package ca.mpreg.webgpuviewer.viewer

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
}

/**
 * One entry frame, as fractions of the page: [alpha] 0..1, [offsetX] and [offsetY] of its width
 * and height, and [scale] around its centre. Identity is alpha 1, offsets 0, scale 1.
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
 * reading direction's forward edge, -1 = the other). Pure, so the motion is assertable without a
 * GPU: `PageEntryMotionTest` pins every style's endpoints, monotonicity and bounds.
 */
fun pageEntryFrame(
    animation: PageEntryAnimation,
    progress: Float,
    side: Float = 1f,
): PageEntryFrame {
    if (!progress.isFinite()) return PageEntryFrame(1f)
    val p = progress.coerceIn(0f, 1f)
    // Ease-out cubic: most of the motion happens immediately and the page settles gently.
    val eased = 1f - (1f - p) * (1f - p) * (1f - p)
    val remaining = 1f - eased
    // A zero or non-finite side still enters from the reading direction.
    val direction = if (side.isFinite() && side < 0f) -1f else 1f
    return when (animation) {
        PageEntryAnimation.NONE -> PageEntryFrame(1f)
        PageEntryAnimation.CONNECTED_TILE -> PageEntryFrame(
            // Opaque almost at once; the slide is what the eye follows.
            alpha = (p * 3f).coerceIn(0f, 1f),
            offsetY = remaining * CONNECTED_TILE_SHIFT,
        )
        PageEntryAnimation.FADE_IN -> PageEntryFrame(alpha = eased)
        PageEntryAnimation.GROW_IN -> PageEntryFrame(
            alpha = eased,
            scale = GROW_FROM + (1f - GROW_FROM) * eased,
        )
        PageEntryAnimation.SLIDE_SIDE -> PageEntryFrame(
            alpha = eased,
            offsetX = remaining * SLIDE_SIDE_SHIFT * direction,
        )
    }
}

/** Whether [animation] needs per-frame redraws at all; a static style must not wake the renderer. */
fun pageEntryAnimates(animation: PageEntryAnimation): Boolean = animation != PageEntryAnimation.NONE

/** A progress delta per frame from the elapsed time, so the motion is time-based, not frame-based. */
fun pageEntryProgress(elapsedMs: Long): Float =
    if (elapsedMs <= 0L) 0f else (elapsedMs.toFloat() / PAGE_ENTRY_DURATION_MS).coerceIn(0f, 1f)
// KMK <--
