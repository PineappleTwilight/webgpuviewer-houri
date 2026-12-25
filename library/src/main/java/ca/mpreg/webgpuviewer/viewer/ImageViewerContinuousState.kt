package ca.mpreg.webgpuviewer.viewer

import android.graphics.Rect
import android.graphics.RectF
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.ui.util.fastCoerceIn
import androidx.webgpu.GPUCommandEncoder
// KMK --> The chunked entry path draws its own pieces.
import androidx.webgpu.GPURenderPassEncoder
// KMK <--
import androidx.webgpu.GPUTexture
import ca.mpreg.webgpuviewer.closeTo
import ca.mpreg.webgpuviewer.draw.Draw
import ca.mpreg.webgpuviewer.draw.clear
import ca.mpreg.webgpuviewer.renderer.Image
// KMK -->
import ca.mpreg.webgpuviewer.renderer.Hdr
// KMK <--
import ca.mpreg.webgpuviewer.renderer.RenderPage
import ca.mpreg.webgpuviewer.renderer.WebGpuRenderer
// KMK --> Live Compose placement must use the same content-width scale as GPU capture.
import ca.mpreg.webgpuviewer.renderer.continuousPageScaleAtZoom1
// KMK <--
import ca.mpreg.webgpuviewer.renderer.solveImagePlacement
import ca.mpreg.webgpuviewer.viewer.ImageViewerContinuousState.Companion.MAX_PAGE_WALK
import ca.mpreg.webgpuviewer.viewer.ImageViewerContinuousState.Companion.MAX_VISIBLE_PAGES
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.max
// KMK --> The chunked entry path clamps its own pieces.
import kotlin.math.min
// KMK <--
import kotlin.math.round

class ImageViewerContinuousState : ImageViewerState(isVertical = true) {
    companion object {
        const val MAX_VISIBLE_PAGES = 24

        /** Caps a page walk against a provider that never reports null/zero-height. */
        private const val MAX_PAGE_WALK = 10_000
    }

    var backgroundColor: Int = 0
        set(value) {
            if (value == field) return
            field = value
            invalidate()
        }

    private fun Float.isSane() = !isNaN() && !isInfinite()

    private fun Double.isSane() = !isNaN() && !isInfinite()

    var scale = 1f
        set(value) {
            if (!value.isSane()) return
            field = value
        }

    var offsetX = 0f
        set(value) {
            if (!value.isSane()) return
            field = value
        }

    /**
     * How much of the viewport width a page fills when fully zoomed out, from 0 to 1.
     *
     * Only the zoom-out floor moves: pages are still laid out against the full width, so
     * [getPageHeight] and document space are unchanged. Setting it lifts a [scale] already
     * below the floor, so it applies without waiting for a gesture.
     */
    var homeScale: Float = 1f
        set(value) {
            val clamped = value.fastCoerceIn(0.01f, 1f)
            if (clamped == field) return
            field = clamped
            if (scale < clamped) scale = clamped
            invalidate()
        }

    /** Lowest [scale] a gesture may settle at - see [homeScale]. */
    var minScale = 0f
        get() {
            if (field > 0) return field
            return homeScale
        }

    val atHomeScale: Boolean
        get() = scale.closeTo(homeScale)

    val doubleTapScale: Float get() = homeScale * 2f

    /** Highest [scale] a gesture may settle at. Unset, twice [doubleTapScale] and at least 4. */
    var maxScale = 0f
        get() {
            if (field > 0) return max(field, homeScale)
            return max(doubleTapScale * 2f, 4f)
        }

    /**
     * True while a gesture is driving zoom (pinch, drag, fling, snap-back). Gates every visible
     * page's tile grid, as [ImagePage.isScaleAnimating] does for the paged viewer.
     */
    @Volatile
    var isScaleAnimating: Boolean = false

    /**
     * True while a plain (non-zoom) fling is scrolling - also set for [animateScroll], a tap
     * navigation's own scroll animation. Tile generation shares the render thread with the frame,
     * so it is held off while the camera moves fast. Separate from [isScaleAnimating] - different
     * gestures, either can be true alone.
     */
    @Volatile
    var isFlinging: Boolean = false

    /** Set while [restorePosition] walks pages, so its intermediate steps don't reach the app. */
    @Volatile
    private var isRestoring: Boolean = false

    private val scrollLock = Any()

    /** [scrollY]/[anchorDocY]'s storage - double precision against long-document drift. */
    private var scrollYInternal: Double = 0.0
    private var anchorDocYInternal: Double = 0.0

    // KMK -->
    /**
     * Drag distance parked by an unmeasured current page, replayed by the next [scrollBy] once it
     * measures. Cleared at gesture end by [clearPendingDragScroll], so a later fling or zoom cannot
     * inherit it.
     */
    private var pendingDragScroll: Double = 0.0

    /** Drops parked drag distance at gesture end. */
    fun clearPendingDragScroll() {
        synchronized(scrollLock) { pendingDragScroll = 0.0 }
    }
    // KMK <--

    val scrollY: Float get() = synchronized(scrollLock) { scrollYInternal.toFloat() }

    /**
     * Document-space top of the page at [scrollY] == 0, in screen pixels at zoom 1. The only
     * position state kept across frames: every other visible page's is re-derived from it each
     * frame (see [captureRenderState]), never stored per page - a page's identity doesn't
     * survive a decode, so anything kept on it would be lost exactly when a placeholder
     * corrects to its real height. Written only by [scrollBy].
     */
    private val anchorDocY: Float get() = anchorDocYInternal.toFloat()

    /**
     * Visual-only slide, animated to 0 by [animateSlideIn]. Kept out of [scrollY], which would
     * walk into the page before it and report a page change.
     */
    private var slideOffset = 0f

    // KMK -->
    /**
     * Sign of the last scroll movement, captured when a page's entry starts: scrolling up
     * reveals pages from above, so their vertical motion mirrors. 0 (no movement yet, e.g. a
     * fresh open or a restore) keeps the ordinary downward-entry motion.
     */
    @Volatile
    private var lastScrollDirection = 0
    // KMK <--

    /**
     * Height of [page]'s own content in screen pixels.
     *
     * Measured the same decoded or not: a placeholder must occupy exactly the space its decoded
     * self will, or the pages below jump when it decodes.
     *
     * Only an [ImagePage.ImageSingle] fits the viewer's full width. A [ImagePage.Render] page is
     * reserved and drawn at its native size - see the matching pageScale in [renderSnapshot].
     */
    /** KMK --> Optional centred content column; 0 keeps upstream's full-width behaviour. */
    var forceColumnWidth: Int = 0
        set(value) {
            val clamped = value.coerceAtLeast(0)
            if (field == clamped) return
            field = clamped
            currentPageHeight = null
            invalidate()
        }

    private val contentWidth: Float
        get() = forceColumnWidth.takeIf { it > 0 }?.toFloat() ?: width.toFloat()
    // KMK <--

    fun getPageHeight(page: ImagePage): Float {
        if (page !is ImagePage.ImageSingle) return page.height.toFloat()
        val crop = cropOf(page)
        val pageWidth = crop?.width() ?: page.width
        // KMK --> Reviewed Hyoukan v60 renderer overlay; see FEATURE_LEDGER.md.
        if (pageWidth <= 0 || contentWidth <= 0f) return page.height.toFloat()
        return (crop?.height() ?: page.height) * (contentWidth / pageWidth)
        // KMK <--
    }

    /**
     * Cut each page to its measured trim: the trim fills the width, its slot is the trim's
     * height, and nothing outside it draws. Unlike the paged viewer, no zoom is involved.
     */
    // KMK -->
    /** How a page enters the strip: none, connected tile, fade, grow or side slide. */
    var entryAnimation: PageEntryAnimation = PageEntryAnimation.CONNECTED_TILE
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    /** Multiplier on every entry style's own duration; 1 is exactly the style's timing. */
    var entryDurationScale: Float = 1f
        set(value) {
            val clamped = if (value.isFinite()) value.coerceAtLeast(0f) else 1f
            if (field == clamped) return
            field = clamped
            invalidate()
        }

    /** Pages waiting their turn: entries start staggered so streamed pages do not overlap. */
    private val entryQueue = PageEntryQueue<ImagePage>()

    /** When the last queued entry started, so the next start can be staggered after it. */
    private var lastEntryStartedAtNanos = 0L

    /** Key of a cached chunk layout: it is only valid for the style and size it was cut for. */
    private data class EntryChunkKey(
        val animation: PageEntryAnimation,
        val fromTop: Boolean,
        val width: Int,
        val height: Int,
    )

    /**
     * Chunk layouts already cut for a page, so every frame of an entry reuses them instead of
     * re-running the layout PRNG and re-allocating its pieces. Render-thread only, and bounded:
     * a layout outlives its entry only until the small LRU evicts it.
     */
    private val entryChunkLayouts = object :
        LinkedHashMap<ImagePage, Pair<EntryChunkKey, List<PageEntryChunk>>>(4, 0.75f, true) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<ImagePage, Pair<EntryChunkKey, List<PageEntryChunk>>>,
        ): Boolean = size > 4
    }
    // KMK <--

    var cropBorders: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            currentPageHeight = null
            invalidate()
        }

    /**
     * [crop], in [page]'s pixels, in [image]'s - placed [offsetX] from the page's centre and
     * [imageScale] times over, as [ImagePage.ImageSingle.forEachImage] gives it.
     */
    private fun cropInImage(
        crop: Rect, page: ImagePage.ImageSingle, image: Image, offsetX: Float, imageScale: Float,
    ): RectF {
        fun x(px: Int) = (px - page.width / 2f - offsetX) / imageScale - image.offsetX + image.width / 2f
        fun y(py: Int) = (py - page.height / 2f) / imageScale - image.offsetY + image.height / 2f
        return RectF(x(crop.left), y(crop.top), x(crop.right), y(crop.bottom))
    }

    /** The part of [page] drawn, in its own pixels; null for all of it. */
    private fun cropOf(page: ImagePage.ImageSingle): Rect? {
        if (!cropBorders) return null
        val trim = page.image?.visibleTrim ?: return null
        return if (trim.width() > 0 && trim.height() > 0) Rect(trim) else null
    }

    /**
     * Empty space between pages, from 0 to 1 viewport heights. Resolved against [height], so it
     * lands in document space at zoom 1 and zooms with the content.
     *
     * Part of the page slot (see [getPageSlotHeight]), not a separate element: a page sits at
     * the top of its slot with the gap trailing below, so the first page starts flush against
     * the document's top. Document space measures slots, so nothing else knows the gap exists.
     */
    var pageGap: Float = 0f
        set(value) {
            val clamped = value.fastCoerceIn(0f, 1f)
            if (!clamped.isSane() || clamped == field) return
            field = clamped
            currentPageHeight = null
            invalidate()
        }

    /** [pageGap] in document-space pixels. 0 until the surface has a height to measure against. */
    private val pageGapPx: Float get() = pageGap * height

    /**
     * Height [page] reserves in document space: [getPageHeight] plus [pageGapPx]. This, not
     * [getPageHeight], is what document space is built from.
     */
    fun getPageSlotHeight(page: ImagePage): Float = getPageHeight(page) + pageGapPx

    /** Slot height page 0 was last measured at, to carry the position across a decode. */
    private var currentPageHeight: Float? = null

    // KMK --> Distinguish viewport rotation from a placeholder gaining its decoded dimensions.
    private var currentPageViewportWidth: Int? = null
    private var currentPageViewportHeight: Int? = null
    // KMK <--

    /** Set by [savePosition], applied by [captureRenderState] once a page is actually available. */
    private var pendingRestore: ContinuousPosition? = null

    /**
     * [readThrough] is the deepest page whose bottom has reached the viewport's; where
     * [onPageChange] means "reached this page", this means "read past it" - so the document's
     * last page reads through exactly when its bottom comes on screen. Reported every frame while
     * [isFlinging] or [isPanning] - real scroll, not merely something else invalidating a frame -
     * not on a change alone: an edge that loses a race is lost for good, so diff it yourself.
     * Observation only - it never moves the scroll.
     */
    var onViewport: ((readThrough: ImagePage?) -> Unit)? = null

    // Set with [onScreenPages].
    private var marginPages: List<ImagePage> = emptyList()

    override val heldPages: List<ImagePage> get() = onScreenPages - marginPages.toSet()

    override fun neighbours(): List<ImagePage> =
        listOfNotNull(getPage(-pagesAbove - 1), getPage(pagesBelow + 1))

    // The camera is captured; pages have no position of their own here.
    override fun holdsPosition(snapshot: Any): Boolean = true

    /**
     * Pages the last frame reached below and above the current one. How many the viewport shows
     * depends on the zoom, so a decode window must follow this rather than a fixed count.
     */
    @Volatile
    var pagesBelow: Int = 0
        private set

    @Volatile
    var pagesAbove: Int = 0
        private set

    /**
     * Scroll by [deltaPixels], moving the current page as many times as the delta covers.
     *
     * One fling frame can cross several short pages, so both walks loop. Each stops on a
     * zero-height page, which would never advance the position; [MAX_PAGE_WALK] guards a
     * provider that never reports one.
     */
    fun scrollBy(deltaPixels: Float) {
        if (!deltaPixels.isSane()) return
        // KMK --> Remember which way the strip moved for the next page entry.
        if (deltaPixels != 0f) lastScrollDirection = if (deltaPixels < 0f) -1 else 1
        // KMK <--
        synchronized(scrollLock) {
            getPage(0) ?: return
            slideOffset = 0f

            scrollYInternal += deltaPixels.toDouble()
            // KMK --> Replay what an unmeasured page held back, now that it may have a size.
            if (pendingDragScroll != 0.0) {
                scrollYInternal += pendingDragScroll
                pendingDragScroll = 0.0
            }
            // KMK <--

            // Backwards, above the current page top.
            var guard = 0
            while (scrollYInternal < 0.0 && guard++ < MAX_PAGE_WALK) {
                if (getPage(-1) == null) {
                    scrollYInternal = 0.0
                    break
                }
                // KMK --> Reviewed Hyoukan v60 renderer overlay; see FEATURE_LEDGER.md.
                if (!isRestoring) {
                    onBeforePageChange?.runCatching { invoke(-1) }
                    onPageChange?.runCatching { invoke(-1) }
                }
                // KMK <--
                val newPage = getPage(0) ?: return
                val newHeight = getPageSlotHeight(newPage)
                anchorDocYInternal -= newHeight.toDouble()
                currentPageHeight = newHeight
                // Nothing to hold a position inside, so rest at its top - left above it, the
                // next scroll reads it as another step back.
                if (newHeight <= 0f) {
                    scrollYInternal = 0.0
                    break
                }
                scrollYInternal += newHeight.toDouble()
            }

            // Forwards, while it sits past the bottom. Stops at the last page rather than
            // stepping off the end.
            guard = 0
            while (guard++ < MAX_PAGE_WALK) {
                val page = getPage(0) ?: return
                // KMK --> A composed page with no measured content cannot consume scroll distance.
                val contentHeight = getPageHeight(page)
                val pageHeight = contentHeight + pageGapPx
                when (continuousForwardPageAction(scrollYInternal, contentHeight, pageHeight)) {
                    ContinuousForwardPageAction.HOLD_POSITION -> break
                    ContinuousForwardPageAction.WAIT_FOR_SIZE -> {
                        // Park the drag instead of discarding it: the next call replays it
                        // once the page measures, so the finger's distance is not lost mid-drag.
                        if (scrollYInternal.isSane()) pendingDragScroll = scrollYInternal
                        // No latent remainder: it would jump when the real height arrives.
                        scrollYInternal = 0.0
                        break
                    }
                    ContinuousForwardPageAction.ADVANCE_PAGE -> Unit
                }
                // KMK <--
                if (getPage(1) == null) {
                    scrollYInternal = pageHeight.toDouble()
                    break
                }
                // KMK --> Reviewed Hyoukan v60 renderer overlay; see FEATURE_LEDGER.md.
                if (!isRestoring) {
                    onBeforePageChange?.runCatching { invoke(1) }
                    onPageChange?.runCatching { invoke(1) }
                }
                // KMK <--
                anchorDocYInternal += pageHeight.toDouble()
                val newPage = getPage(0) ?: return
                currentPageHeight = getPageSlotHeight(newPage)
                scrollYInternal -= pageHeight.toDouble()
            }

            clampToDocumentEnd()
            if (!scrollYInternal.isSane()) scrollYInternal = 0.0
            if (!anchorDocYInternal.isSane()) anchorDocYInternal = 0.0
        }
    }

    private val safeScale: Float get() = if (scale.isSane() && scale > 0f) scale else 1f

    /** Page-space height of the viewport. Runs from page-space 0 - the camera is top-anchored. */
    private val bandHeight: Double get() = height / safeScale.toDouble()

    /**
     * Furthest [scrollY] may go: the last page's bottom stops at the viewport's, or - zoomed
     * out past what [MAX_VISIBLE_PAGES] can measure - the last drawn page's does. Null when
     * there is provably content enough below.
     * Negative when the end falls above page 0's top - see [clampToDocumentEnd].
     *
     * Measured to the last page's content: past the end there is nothing for its [pageGap] to
     * separate, so the gap is neither scrollable nor content to fill a viewport with.
     */
    private fun maxScrollY(): Double? {
        val bottomEdge = bandHeight
        var slotTop = 0.0
        for (i in 0..MAX_VISIBLE_PAGES) {
            val page = getPage(i) ?: return max(0.0, slotTop - pageGapPx) - bottomEdge
            val contentHeight = getPageHeight(page).toDouble()
            if (contentHeight <= 0.0) return null
            // Enough content below to fill the viewport, whatever follows it.
            if (slotTop + contentHeight - bottomEdge > scrollYInternal) return null
            slotTop += contentHeight + pageGapPx
        }

        // Zoomed out past what [MAX_VISIBLE_PAGES] can measure. Bound by the last page it
        // reaches, not "no bound": past that is only blank, and unbounded scrolls off and snaps
        // back once the end comes into range.
        return max(0.0, slotTop - pageGapPx) - bottomEdge
    }

    /**
     * Hold [scrollY] at the document's end, which the walks above can overshoot. A last page
     * shorter than the viewport ends above page 0's top, and [scrollY] can't be negative (the
     * backward walk reads that as "step up"), so step back to a page that can hold it.
     */
    private fun clampToDocumentEnd() {
        var guard = 0
        while (guard++ < MAX_PAGE_WALK) {
            val max = maxScrollY() ?: return
            if (scrollYInternal <= max) return
            if (max >= 0.0) {
                scrollYInternal = max
                return
            }
            // Nothing above to measure from, so stop at the document's top.
            if (getPage(-1) == null) {
                scrollYInternal = 0.0
                return
            }
            // KMK --> Reviewed Hyoukan v60 renderer overlay; see FEATURE_LEDGER.md.
            if (!isRestoring) {
                onBeforePageChange?.runCatching { invoke(-1) }
                onPageChange?.runCatching { invoke(-1) }
            }
            // KMK <--
            val newPage = getPage(0) ?: return
            val newHeight = getPageSlotHeight(newPage)
            anchorDocYInternal -= newHeight.toDouble()
            currentPageHeight = newHeight
            // No height yet to hold it either, so rest at its top.
            if (newHeight <= 0f) {
                scrollYInternal = 0.0
                return
            }
            // The same document position, measured off the page now at 0.
            scrollYInternal = max + newHeight.toDouble()
        }
    }

    /**
     * Document-space position of the viewport's top, in page-space pixels at zoom 1. Unlike
     * [scrollY] it survives a page crossing, so it is what to remember a position by and
     * [scrollTo] what to restore it with.
     */
    val documentY: Float get() = synchronized(scrollLock) { (anchorDocYInternal + scrollYInternal).toFloat() }

    /** As [documentY], at the precision [savePosition] actually keeps it in. */
    val documentYDouble: Double get() = synchronized(scrollLock) { anchorDocYInternal + scrollYInternal }

    /** Put the viewport's top at [docY] - see [documentY]. */
    fun scrollTo(docY: Float) {
        if (!docY.isSane()) return
        synchronized(scrollLock) { scrollBy((docY.toDouble() - (anchorDocYInternal + scrollYInternal)).toFloat()) }
    }

    /** As [scrollTo], at [documentYDouble]'s precision. */
    fun scrollToDouble(docY: Double) {
        if (!docY.isSane()) return
        synchronized(scrollLock) { scrollBy((docY - (anchorDocYInternal + scrollYInternal)).toFloat()) }
    }

    /** Move to the top of the page [getPage] now answers 0 with, after the app jumps pages. */
    fun resetScroll() {
        synchronized(scrollLock) {
            scrollYInternal = 0.0
            // A different page now: its height is the baseline, not the one left behind.
            currentPageHeight = null
            pendingRestore = null
        }
    }

    /**
     * A [documentY] plus enough to re-find it after a fresh set of pages replaces the ones it was
     * taken against: the raw number is only meaningful against *this* session's [anchorDocY], so
     * [pageIndexHint]/[fractionWithinPage] re-derive the place by page index.
     */
    data class ContinuousPosition(
        val documentY: Float,
        val scale: Float = 1f,
        val offsetX: Float = 0f,
        val pageIndexHint: Int = -1,
        val fractionWithinPage: Float = 0f,
    )

    /** Capture where the viewport is right now, to hand to [restorePosition] later. */
    fun savePosition(): ContinuousPosition = synchronized(scrollLock) {
        val docY = (anchorDocYInternal + scrollYInternal).toFloat()
        val page = getPage(0)
        val pageHeight = page?.let { getPageSlotHeight(it) } ?: 0f
        val fraction = if (pageHeight > 0f) (scrollYInternal / pageHeight).toFloat()
            .fastCoerceIn(0f, 1f) else 0f
        ContinuousPosition(
            documentY = docY,
            scale = scale,
            offsetX = offsetX,
            pageIndexHint = getCurrentPageIndexLocked() ?: -1,
            fractionWithinPage = fraction,
        )
    }

    /** Put the viewport back at [pos]. Deferred to [captureRenderState] if no page exists yet. */
    fun restorePosition(pos: ContinuousPosition) {
        if (!pos.documentY.isSane() || !pos.scale.isSane() || !pos.offsetX.isSane()) return
        synchronized(scrollLock) {
            if (getPage(0) == null) {
                pendingRestore = pos
                return
            }
            applyRestoreLocked(pos)
        }
    }

    private fun applyRestoreLocked(pos: ContinuousPosition) {
        isRestoring = true
        try {
            scale = pos.scale.fastCoerceIn(minScale, maxScale)
            val targetDocY = resolveDocumentYForRestoreLocked(pos)
            scrollBy((targetDocY - (anchorDocYInternal + scrollYInternal)).toFloat())
            val maxOffsetX = max(0f, (scale - 1f) / (2f * scale))
            offsetX = pos.offsetX.fastCoerceIn(-maxOffsetX, maxOffsetX)
            pendingRestore = null
        } finally {
            isRestoring = false
        }
        invalidate()
    }

    /** [pos]'s page/fraction hint when it resolves, its raw documentY otherwise. */
    private fun resolveDocumentYForRestoreLocked(pos: ContinuousPosition): Double {
        if (pos.pageIndexHint >= 0) {
            documentYForPageIndexLocked(
                pos.pageIndexHint,
                pos.fractionWithinPage
            )?.let { return it }
        }
        return pos.documentY.toDouble()
    }

    /** The page index [getPage] would need to answer 0 with to reach [documentY] - see [ContinuousPosition]. */
    private fun getCurrentPageIndexLocked(): Int {
        val docY = anchorDocYInternal + scrollYInternal
        var y = anchorDocYInternal
        var idx = 0
        var guard = 0
        while (guard++ < MAX_PAGE_WALK) {
            val page = getPage(idx) ?: break
            val h = getPageSlotHeight(page).toDouble()
            if (h <= 0.0) break
            if (docY < y + h) return idx
            y += h
            idx++
        }
        return 0
    }

    /** As [getCurrentPageIndexLocked], safe to call without already holding [scrollLock]. */
    fun getCurrentPageIndex(): Int = synchronized(scrollLock) { getCurrentPageIndexLocked() ?: 0 }

    /**
     * Document-space position [fraction] of the way down page [pageIndex] (relative to the page
     * [getPage] answers 0 with), or null if walking there runs off the pages available.
     */
    private fun documentYForPageIndexLocked(pageIndex: Int, fraction: Float): Double? {
        val clampedFraction = fraction.fastCoerceIn(0f, 1f)
        var docY = anchorDocYInternal
        if (pageIndex == 0) {
            val h = getPage(0)?.let { getPageSlotHeight(it).toDouble() } ?: return null
            return docY + h * clampedFraction
        }
        if (pageIndex > 0) {
            for (i in 0 until pageIndex) {
                val p = getPage(i) ?: return null
                docY += getPageSlotHeight(p).toDouble()
            }
            val target = getPage(pageIndex) ?: return null
            return docY + getPageSlotHeight(target).toDouble() * clampedFraction
        }
        for (i in pageIndex until 0) {
            val p = getPage(i) ?: return null
            docY -= getPageSlotHeight(p).toDouble()
        }
        val target = getPage(pageIndex) ?: return null
        return docY + getPageSlotHeight(target).toDouble() * clampedFraction
    }

    /** Slide the current page into place after a jump - [direction] 1 when it came from below. */
    fun animateSlideIn(direction: Int) {
        animationJob?.cancel()
        animationJob = scope?.launch {
            try {
                animate(
                    direction * height / 2f, 0f, animationSpec = spring(
                        stiffness = Spring.StiffnessMediumLow, visibilityThreshold = 0.5f
                    )
                ) { value, _ ->
                    slideOffset = value
                    invalidate()
                }
            } finally {
                // Not if cancelled: this resumes after its replacement set its own.
                if (animationJob === coroutineContext[Job]) {
                    slideOffset = 0f
                    invalidate()
                }
            }
        }
    }

    fun animateScroll(deltaPixels: Float) {
        if (!deltaPixels.isSane()) return
        animationJob?.cancel()
        animationJob = scope?.launch {
            isFlinging = true
            try {
                var lastValue = 0f
                animate(
                    0f, deltaPixels, animationSpec = spring(
                        stiffness = Spring.StiffnessMediumLow, visibilityThreshold = 0.002f
                    )
                ) { value, _ ->
                    scrollBy(value - lastValue)
                    lastValue = value
                    invalidate()
                }
            } finally {
                isFlinging = false
                invalidate()
            }
        }
    }

    /**
     * One page visible this frame, at the document-space slot top [captureRenderState] found.
     * [pageHeight] is the slot, [contentHeight] the page drawn at its top.
     */
    private class VisiblePage(
        val page: ImagePage,
        val docTop: Float,
        val pageHeight: Float,
        val contentHeight: Float,
        /** As [getPageHeight] measured it, so the draw places what the layout sized. */
        val crop: Rect?,
        // KMK --> Reuse one measured walk for placement and the document-end proof.
        val viewportTop: Float,
        // KMK <--
    )

    // KMK --> A walk stays local until its document-end answer is known.
    private class PageWalk(
        val pages: List<VisiblePage>,
        val visible: List<ImagePage>,
        val margin: List<ImagePage>,
        val below: Int,
        val above: Int,
        val readThrough: ImagePage?,
        val maxScrollYIsNull: Boolean,
    )
    // KMK <--

    private class ContinuousRenderSnapshot(
        val pages: List<VisiblePage>,
        val scale: Float,
        val offsetX: Float,
        /** Document position (see [anchorDocY]) currently at the viewport's vertical centre. */
        val cameraDocY: Float,
        /** [isScaleAnimating] or [isFlinging] - either means "don't generate tiles right now". */
        val suppressGeneration: Boolean,
        val backgroundColor: Int,
        val readThrough: ImagePage?,
    )

    private fun cropFor(page: ImagePage) = (page as? ImagePage.ImageSingle)?.let(::cropOf)

    override fun isMoving(snapshot: Any): Boolean {
        if (snapshot !is ContinuousRenderSnapshot) return super.isMoving(snapshot)
        return isPanning || isFlinging || isScaleAnimating || animationJob?.isActive == true
    }

    override fun viewOf(snapshot: Any): Any? {
        val s = snapshot as? ContinuousRenderSnapshot ?: return super.viewOf(snapshot)
        // Not the margin's: a prefetch decode there changes nothing on screen.
        val shown = s.pages.map { it.page }.filter { it !in marginPages }
        return listOf(shown, s.cameraDocY, s.offsetX, s.scale, width, height)
    }

    override fun tilesComplete(snapshot: Any): Boolean {
        val s = snapshot as? ContinuousRenderSnapshot ?: return super.tilesComplete(snapshot)
        // Not `all`, which stops at the first miss: every page's tiles are queued.
        return s.pages.map { vp ->
            val page = tiled(vp.page) ?: return@map true
            tiles.ensureTiles(
                page, width, height, s.cameraDocY, vp.docTop, vp.contentHeight, s.offsetX, s.scale,
                vp.crop,
                // KMK --> Reviewed Hyoukan v60 renderer overlay; see FEATURE_LEDGER.md.
                contentWidth,
                // KMK <--
            )
        }.all { it }
    }

    override fun captureRenderState(): Any {
        val snapshot = captureLocked()

        if (isFlinging || isPanning) onViewport?.runCatching { invoke(snapshot.readThrough) }
        return snapshot
    }

    // KMK --> Measure the ordinary walks once when they also prove the end clamp is a no-op.
    private fun walkPages(
        y0: Float,
        screenBot: Float,
        visBot: Float,
        firstPage: ImagePage?,
    ): PageWalk {
        val pages = mutableListOf<VisiblePage>()
        // Undecoded ones too: [pages] skips them, and their decode's invalidate must still land.
        val visible = mutableListOf<ImagePage>()
        // Of those, past the screen's bottom: the prefetch margin.
        val margin = mutableListOf<ImagePage>()
        val visTop = 0f

        // Read past, not merely reached - see [onViewport]. The bottom edge alone: a page
        // covering the viewport's top is one being read, and matching it would report it over
        // the finished pages below. Against the content, not the slot, or the trailing gap
        // keeps the last page from ever reporting - the end lands its bottom on screenBot.
        fun isScrolledThrough(top: Float, contentHeight: Float) =
            contentHeight > 0f && top + contentHeight <= screenBot + 0.5f

        var scrolledThrough: ImagePage? = null

        // Pages above page 0 - only ever there while [slideOffset] holds it down the screen,
        // since the band starts at its top. Mirrors the forward walk, toward negatives.
        var yTop = y0
        var iBack = -1
        var docTopBack = anchorDocY
        var above = 0
        while (yTop > visTop && iBack >= -MAX_VISIBLE_PAGES) {
            val page = getPage(iBack) ?: break
            above = -iBack
            val contentHeight = getPageHeight(page)
            val pageHeight = contentHeight + pageGapPx
            docTopBack -= pageHeight
            yTop -= pageHeight
            // Walking up, so the first match is the deepest one above page 0.
            if (scrolledThrough == null && isScrolledThrough(yTop, contentHeight)) {
                scrolledThrough = page
            }
            visible.add(page)
            // Walked upward, so each goes in front of the last - top to bottom, as the
            // forward walk appends.
            if (page.isDecoded && contentHeight > 0f) {
                pages.add(
                    0,
                    VisiblePage(
                        page, docTopBack, pageHeight, contentHeight, cropFor(page), yTop,
                    ),
                )
            }
            // Unsized (composed, pre-measure): skip rather than end the walk, or every later page vanishes.
            iBack--
        }

        // Until the viewport (plus margin) is covered or MAX_VISIBLE_PAGES is reached: zoomed
        // far out, or with short pages, the document-space bound alone would walk on. Purely
        // local - nothing is written back to a page.
        val forward = mutableListOf<VisiblePage>()
        var y = y0
        var i = 0
        var docTop = anchorDocY
        var prevHeight = 0f
        var hasPrev = false
        var below = 0
        while (y < visBot && i <= MAX_VISIBLE_PAGES) {
            val page = (if (i == 0) firstPage ?: getPage(0) else getPage(i)) ?: break
            below = i
            // Anchored to the previous page in this walk, never frozen: an undecoded page's
            // height is a guess, and re-deriving it self-corrects once it decodes.
            if (hasPrev) docTop += prevHeight
            hasPrev = true
            val contentHeight = getPageHeight(page)
            val pageHeight = contentHeight + pageGapPx
            forward.add(
                VisiblePage(page, docTop, pageHeight, contentHeight, cropFor(page), y),
            )

            prevHeight = pageHeight
            y += pageHeight
            // KMK --> An unsized page after the anchor is the scroll's own hard boundary
            // (continuousForwardPageAction WAIT_FOR_SIZE): scrollBy cannot advance past it
            // until it measures. Stepping past a run of them walked the whole 24-page cap on
            // every frame at a chapter boundary, creating and evicting pages faster than they
            // could decode (the same pages were decoded 40+ times). The anchor itself may stay
            // unsized - its neighbours can already be visible below it.
            if (i > 0 && contentHeight <= 0f) break
            // KMK <--
            i++
        }

        // maxScrollY() has no bound to apply in precisely these cases. An incomplete walk is not
        // proof: it can stop at the prefetch margin, the page cap, or a null neighbour.
        val maxScrollYIsNull = continuousDocumentEndClampIsNoOp(
            pageCount = forward.size,
            contentHeightAt = { forward[it].contentHeight },
            pageGapPx = pageGapPx,
            bottomEdge = bandHeight,
            scrollY = scrollYInternal,
        )

        for (measured in forward) {
            val page = measured.page
            val top = measured.viewportTop
            val contentHeight = measured.contentHeight
            val pageHeight = measured.pageHeight

            // Walking down, so a later match replaces whatever the backward walk found.
            if (isScrolledThrough(top, contentHeight)) scrolledThrough = page

            if (top + pageHeight > visTop) {
                visible.add(page)
                if (top >= screenBot) margin.add(page)
                if (page.isDecoded && contentHeight > 0f) pages.add(measured)
            }
        }

        return PageWalk(
            pages, visible, margin, below, above, scrolledThrough, maxScrollYIsNull,
        )
    }
    // KMK <--

    // KMK --> Capture the shared measured walk before publishing the render snapshot.
    private fun captureLocked(): ContinuousRenderSnapshot = synchronized(scrollLock) {
        val screenH = height.toFloat()

        val page0 = getPage(0)
        // KMK <--
        // KMK --> The initial page can be reused only if restore did not change the anchor.
        val hadPendingRestore = pendingRestore != null
        // KMK <--

        // KMK --> Apply a pending restore before selecting the initial page.
        pendingRestore?.let { pending ->
            if (getPage(0) != null) applyRestoreLocked(pending)
        }
        // KMK <--

        // KMK --> A height correction keeps the legacy clamp order exactly.
        var previousPageHeight: Float? = null
        var wasPinned = false
        // KMK <--
        // KMK --> Read the current page height before choosing the walk.
        if (page0 != null) {
            val pageHeight = getPageSlotHeight(page0)
            // KMK <--
            // KMK --> Keep viewport resizing distinct from a decode correcting placeholder geometry.
            val viewportResized = currentPageViewportWidth?.let {
                it != width || currentPageViewportHeight != height
            } == true
            previousPageHeight = currentPageHeight
                ?.takeIf { it > 0f && pageHeight > 0f && pageHeight != it }
            wasPinned = shouldHoldDocumentEndAfterPageHeightChange(
                viewportResized = viewportResized,
                wasAtDocumentEnd = previousPageHeight != null &&
                    maxScrollY()?.let { scrollYInternal >= it } == true,
            )
            // A correction must not move the strip under the finger; it lands on the first
            // settled frame instead.
            if (previousPageHeight != null && !isPanning && !isFlinging) {
                scrollYInternal = continuousScrollAfterPageHeightChange(
                    scrollY = scrollYInternal,
                    previousSlotHeight = previousPageHeight!!,
                    newSlotHeight = pageHeight,
                    viewportResized = viewportResized,
                )
            }
            // KMK <--
            // KMK --> Retain the measured height and derive the visible walk bounds.
            if (pageHeight > 0f) currentPageHeight = pageHeight
        }

        val s = safeScale
        val screenBot = screenH / s
        // +1 tile, matching TileRenderer's prefetch ring, so a boundary tile just past the
        // viewport has its page already discovered.
        val visBot = screenBot + tiles.preferredTileSize / s
        // KMK <--

        // KMK --> Speculate only without a current-page height correction. If the same forward
        // measurements cannot prove maxScrollY() null, discard them and run the legacy clamp and
        // walks. This also covers another page shrinking at the document end.
        var y0 = if (page0 != null) (-scrollYInternal + slideOffset).toFloat() else 0f
        var cameraDocY = anchorDocY - y0 + 0.5f * screenH / s
        var walk = if (page0 == null || previousPageHeight == null) {
            walkPages(
                y0,
                screenBot,
                visBot,
                page0.takeIf { !hadPendingRestore },
            )
        } else {
            null
        }

        if (page0 != null && walk?.maxScrollYIsNull != true) {
            // Deferred while a gesture owns the scroll: clamping mid-drag is the stick-then-jump
            // the reader sees on loading chapters. The settled frame applies it.
            if (!isPanning && !isFlinging) clampToDocumentEnd()
            // A decode can shorten the document under a position already at its end.
            if (wasPinned) maxScrollY()?.let {
                if (it >= 0.0 && scrollYInternal < it) scrollYInternal = it
            }

            // After the clamp, which can step the page at 0 back.
            y0 = (-scrollYInternal + slideOffset).toFloat()
            cameraDocY = anchorDocY - y0 + 0.5f * screenH / s
            walk = walkPages(y0, screenBot, visBot, firstPage = null)
        }
        // KMK <--

        // KMK --> Sample only after the correction above has seen the previous viewport.
        currentPageViewportWidth = width
        currentPageViewportHeight = height
        // KMK <--

        // KMK --> Publish the one completed walk and its read-through result.
        val completedWalk = walk!!
        onScreenPages = completedWalk.visible
        marginPages = completedWalk.margin
        pagesBelow = completedWalk.below
        pagesAbove = completedWalk.above
        nextPages = neighbours()

        var scrolledThrough = completedWalk.readThrough
        if (scrolledThrough == null) {
            scrolledThrough = getPage(-1)?.takeIf { getPageHeight(it) > 0f }
        }

        ContinuousRenderSnapshot(
            completedWalk.pages,
            scale,
            offsetX,
            cameraDocY,
            isScaleAnimating || isFlinging,
            backgroundColor,
            scrolledThrough,
        )
    }
    // KMK <--

    /**
     * [page]'s live top-left in screen pixels and screen pixels per page pixel; null beyond
     * [MAX_VISIBLE_PAGES] below page 0.
     *
     * [renderSnapshot]'s arithmetic for an uncropped [ImagePage.ImageSingle], against the live position:
     * [ComposePageHost] draws over the surface's snapshot, so both must hit the same pixels, and a captured
     * frame lags the scroll.
     */
    internal fun screenPlacement(page: ImagePage): PagePlacement? = synchronized(scrollLock) {
        if (page.width <= 0 || width <= 0 || height <= 0) return null
        val docTop = docTopOf(page) ?: return null

        val screenW = width.toFloat()
        val screenH = height.toFloat()
        val s = safeScale
        // As captureLocked and renderSnapshot have them, term for term.
        val y0 = (-scrollYInternal + slideOffset).toFloat()
        val cameraDocY = anchorDocY - y0 + 0.5f * screenH / s
        val anchorX = round(screenW / 2f + s * (offsetX * screenW + WebGpuRenderer.offsetX * screenW))
        val anchorY = round(screenH / 2f - s * cameraDocY + s * WebGpuRenderer.offsetY * screenH)

        PagePlacement(
            // KMK --> Compose origin and scale fit contentWidth, not the surface's full width.
            left = composeLeft(anchorX, s, contentWidth),
            top = composeTop(anchorY, s, docTop),
            scale = s * continuousPageScaleAtZoom1(contentWidth, page.width),
            // KMK <--
        )
    }

    /*
     * An [ImagePage.Compose] page's top-left, snapped to whole pixels as the window snaps its own draw;
     * otherwise the snapshot sits up to half a pixel off, and softer, while both show. Paged placements
     * are already whole.
     */
    // KMK --> Share the content-column origin with the pure placement harness.
    private fun composeLeft(anchorX: Float, scale: Float, contentWidth: Float) =
        continuousComposeLeft(anchorX, scale, contentWidth)
    // KMK <--

    private fun composeTop(anchorY: Float, scale: Float, docTop: Float) =
        round(anchorY + scale * docTop)

    // KMK --> Live window placement walks both directions from the current anchor.
    /** [page]'s slot top in document space, walked off [anchorDocY] as [captureLocked] does. */
    private fun docTopOf(page: ImagePage): Float? {
        val anchorPage = getPage(0) ?: return null
        if (page === anchorPage) return anchorDocY

        // screenPlacement is called for an on-screen page, so the last render walk already knows
        // both identities. Resolve between them without fetching the chain again.
        val visible = onScreenPages
        val targetPosition = visible.indexOfFirst { it === page }
        val anchorPosition = visible.indexOfFirst { it === anchorPage }
        if (targetPosition >= 0 && anchorPosition >= 0) {
            var top = anchorDocY
            if (targetPosition > anchorPosition) {
                for (i in anchorPosition until targetPosition) top += getPageSlotHeight(visible[i])
            } else {
                for (i in targetPosition until anchorPosition) top -= getPageSlotHeight(visible[i])
            }
            return top
        }

        // KMK --> The page is on screen by construction, so its slot is inside the viewport plus
        // the prefetch margin. Walking past that only creates - and evicts - pages nobody can see;
        // the old search went the full 24-page cap forward and then backward, per page, per frame.
        val margin = tiles.preferredTileSize / safeScale
        val viewportTop = anchorDocY + scrollYInternal - slideOffset
        val viewportBottom = viewportTop + bandHeight.toFloat() + margin
        val topBound = viewportTop - margin
        // KMK <--

        var docTop = anchorDocY
        for (i in 0..MAX_VISIBLE_PAGES) {
            // KMK --> Bounded by the viewport, not the page cap.
            if (docTop > viewportBottom) return null
            // KMK <--
            val candidate = getPage(i) ?: break
            if (candidate === page) return docTop
            val contentHeight = getPageHeight(candidate)
            // KMK --> An unsized page is the scroll's hard boundary; nothing past it is on screen.
            if (i > 0 && contentHeight <= 0f) return null
            // KMK <--
            // An unsized page adds nothing, as in the render walk.
            docTop += contentHeight + pageGapPx
        }
        docTop = anchorDocY
        for (i in -1 downTo -MAX_VISIBLE_PAGES) {
            val candidate = getPage(i) ?: return null
            val contentHeight = getPageHeight(candidate)
            docTop -= contentHeight + pageGapPx
            if (candidate === page) return docTop
            // KMK --> Same bound above the viewport.
            if (docTop + contentHeight + pageGapPx < topBound) return null
            // KMK <--
        }
        return null
    }
    // KMK <--

    override suspend fun renderSnapshot(
        encoder: GPUCommandEncoder, texture: GPUTexture, snapshot: Any
    ) {
        val s = snapshot as ContinuousRenderSnapshot
        tiles.newFrame()
        // KMK --> Entry animations are time-based and keep asking for frames until settled.
        // Starts are paced and capped: pages that stream in together wait in the queue instead
        // of running independent animations over each other, and at most two run at once so a
        // burst cannot multiply the per-frame draw work.
        if (pageEntryAnimates(entryAnimation)) {
            val now = System.nanoTime()
            val durationMs = pageEntryDurationMs(entryAnimation, entryDurationScale)
            // The viewport in document space. The walk below includes pages up to a tile beyond
            // either edge, and starting their clocks there spends the motion off screen.
            val viewportTop = s.cameraDocY - 0.5f * texture.height / s.scale
            val viewportBottom = s.cameraDocY + 0.5f * texture.height / s.scale
            fun visible(vp: VisiblePage) =
                pageEntryInViewport(vp.docTop, vp.contentHeight, viewportTop, viewportBottom)

            // Only a page that is still visible may wait. A queued page left hidden while it
            // preloads off screen would spend its animation where nobody sees it, and would
            // delay the pages that are actually on screen. Dropping it lets it animate when it
            // scrolls back in; nothing was drawn in the meantime, so there is nothing to pop.
            if (!entryQueue.isEmpty) {
                val onScreen = s.pages.filter(::visible).mapTo(HashSet()) { it.page }
                entryQueue.retain { page ->
                    val keep = page in onScreen && !page.destroyed
                    if (!keep) page.entryQueued = false
                    keep
                }
            }

            // Reading order of travel: scrolling up reveals pages from the bottom edge, so it
            // walks the other way. Admission then ranks: read-through first, most visible
            // next, so a bounded queue animates the page the reader is looking at.
            val ordered = if (lastScrollDirection < 0) s.pages.asReversed() else s.pages
            val candidates = ordered.mapIndexedNotNull { order, vp ->
                val page = vp.page
                if (page.entryStartedAtNanos != 0L || page.entryQueued || page.entrySettled) {
                    return@mapIndexedNotNull null
                }
                if (!visible(vp)) return@mapIndexedNotNull null
                EntryCandidate(
                    item = vp,
                    visibleFraction = pageVisibleFraction(
                        vp.docTop, vp.contentHeight, viewportTop, viewportBottom,
                    ),
                    isReadThrough = page === s.readThrough,
                    order = order,
                )
            }
            for (vp in rankEntryCandidates(candidates)) {
                val page = vp.page
                val admitted = if (page === s.readThrough) {
                    entryQueue.enqueueFirst(page)
                } else {
                    entryQueue.enqueue(page)
                }
                if (admitted) {
                    page.entryQueued = true
                    page.entryProgress = 0f
                    page.setEntryAlpha(0f)
                } else {
                    // No room to wait: settle it now, permanently. Leaving its clock unstarted
                    // made the progress pass below animate it anyway from the same frame,
                    // in parallel with the queued page - the burst had no consistent motion.
                    page.entrySettled = true
                    page.entryProgress = 1f
                    page.setEntryAlpha(1f)
                }
            }

            var animating = !entryQueue.isEmpty
            var running = 0
            s.pages.forEach { vp ->
                val page = vp.page
                if (page.entryStartedAtNanos == 0L || page.entrySettled) return@forEach
                val elapsedMs = (now - page.entryStartedAtNanos) / 1_000_000L
                // The duration pinned when this page started: a live setting change must not
                // rewind a running entry (progress is elapsed over duration).
                page.entryProgress = pageEntryProgress(elapsedMs, page.entryDurationMs)
                page.setEntryAlpha(pageEntryFrame(entryAnimation, page.entryProgress).alpha)
                if (page.entryProgress < 1f) {
                    running++
                    animating = true
                } else {
                    // Done: stop rewriting its alpha, or a later replacement fade never shows.
                    page.entrySettled = true
                }
            }

            // The next queued page starts a stagger into the previous one, not after it
            // finishes: waiting for the whole clock made a burst fill the screen one page per
            // duration, which at a long duration setting reads as pages popping in for seconds.
            if (!entryQueue.isEmpty &&
                pageEntryMayStart(now, lastEntryStartedAtNanos, durationMs, running)
            ) {
                var next = entryQueue.poll()
                while (next != null && next.destroyed) next = entryQueue.poll()
                if (next != null) {
                    next.entryQueued = false
                    next.beginEntry(now, durationMs)
                    // Scrolling up reveals pages from above: their vertical motion mirrors.
                    next.entryReversed = lastScrollDirection < 0
                    next.entryProgress = 0f
                    next.setEntryAlpha(pageEntryFrame(entryAnimation, 0f).alpha)
                    lastEntryStartedAtNanos = now
                    animating = true
                }
            }
            if (animating) Hdr.requestFrame?.invoke()
        } else {
            entryQueue.retain { page ->
                page.entryQueued = false
                false
            }
            lastEntryStartedAtNanos = 0L
            s.pages.forEach { it.page.setEntryAlpha(1f) }
        }
        // KMK <--
        // KMK --> Match the shared pass's attachment state, including cache-free rendering.
        val pagePipeline = continuousPagePipeline(tiles.enabled)
        // KMK <--
        // Still clear: the swapchain rotates buffers, so leaving it would show a stale frame.
        if (s.pages.isEmpty()) {
            Draw.clear(encoder, texture, s.backgroundColor)
            return
        }

        // ImageSingle pages batch into one shared pass; a Render page has no image or tile to
        // draw, so it goes afterward through renderLoaded. renderLoaded loads rather than clears
        // (clearing this shared texture would blank the other pages), so something must clear it
        // first: the ImageSingle batch's pass, or Draw.clear when every page is a Render page.
        val hasImagePage = s.pages.any { it.page is ImagePage.ImageSingle }
        // KMK --> Reviewed Hyoukan v60 renderer overlay; see FEATURE_LEDGER.md.
        s.pages.firstOrNull { it.page.isDecoded }?.let { visible ->
            onPageDrawn?.runCatching { invoke(visible.page) }
        }
        // KMK <--

        val dstW = texture.width.toFloat()
        val dstH = texture.height.toFloat()
        // Screen position of document space's origin - must mirror TileRenderer's continuous
        // anchor exactly, or the fast path, tile cache and Render pages disagree on placement.
        // On whole pixels, as it snaps its tiles, or a page without any leaves a line at its neighbour.
        val anchorX = round(dstW / 2f + s.scale * (s.offsetX * dstW + WebGpuRenderer.offsetX * dstW))
        val anchorY = round(dstH / 2f - s.scale * s.cameraDocY + s.scale * WebGpuRenderer.offsetY * dstH)

        if (hasImagePage) {
            renderPass(encoder, texture, s.backgroundColor) { pass ->
                s.pages.forEach { vp ->
                    val page = vp.page as? ImagePage.ImageSingle ?: return@forEach
                    // Captured on the main thread: the page can have been evicted since, its
                    // image buffers gone, and drawing one throws.
                    if (page.destroyed || !page.isDecoded || page.width <= 0) return@forEach
                    // KMK --> A queued page waits hidden; drawing it would be a full-page draw
                    // at alpha 0, and a queued chunked page would draw every piece invisible.
                    if (page.entryQueued) return@forEach
                    // KMK <--

                    // A crop fills the width, and the page's own centre sits off the crop's.
                    val crop = vp.crop
                    // KMK --> Reviewed Hyoukan v60 renderer overlay; see FEATURE_LEDGER.md.
                    val pageScale = contentWidth / (crop?.width() ?: page.width)
                    // KMK <--
                    val shiftX = crop?.let { pageScale * (page.width / 2f - it.exactCenterX()) }
                        ?: 0f
                    val shiftY = crop?.let { pageScale * (page.height / 2f - it.exactCenterY()) }
                        ?: 0f

                    // KMK --> Entry animation: scale around the slot and slide up into place.
                    // Tiles stay off during it so both paths share one transform.
                    val entry = pageEntryFrame(
                        entryAnimation, page.entryProgress, fromTop = page.entryReversed,
                    )
                    // Chunked styles animate their pieces, not the page frame.
                    val chunked = pageEntryIsChunked(entryAnimation)
                    val entryActive = if (chunked) {
                        page.entryProgress < 1f
                    } else {
                        entry.alpha < 1f || entry.offsetX != 0f ||
                            entry.offsetY != 0f || entry.scale != 1f
                    }
                    val entryShiftX = entry.offsetX * s.scale * contentWidth
                    // Normalized by the viewport, not by the page's own height: a long page
                    // otherwise travels proportionally more pixels in the same duration and
                    // reads as a faster animation than a short one.
                    val entryShiftY = entry.offsetY * texture.height
                    // KMK <--
                    // Tiles first, marking the stencil; the sampler below shades only what is
                    // left, and nothing once the draw reports full coverage.
                    // KMK --> An entering page skips static tiles instead of drawing them under
                    // its animated copy, which caused a double image and doubled the GPU work.
                    val covered = !entryActive && tiles.draw(
                    // KMK <--
                        pass,
                        page,
                        texture,
                        s.cameraDocY,
                        vp.docTop,
                        vp.contentHeight,
                        s.offsetX,
                        s.scale,
                        s.suppressGeneration,
                        crop,
                        // KMK --> Reviewed Hyoukan v60 renderer overlay; see FEATURE_LEDGER.md.
                        contentWidth,
                        // KMK <--
                    )
                    // KMK --> Entry animation draws through the sampler only.
                    val drawPlan = continuousPageDrawPlan(covered, entryActive)
                    if (drawPlan.drawFast) {
                    // KMK <--
                        // KMK --> Chunked styles draw their own pieces; the else keeps the
                        // ordinary whole-page path untouched.
                        if (pageEntryDrawsChunks(entryAnimation, page.entryProgress)) {
                            drawChunkedEntry(
                                pass, texture, s, vp, page, anchorX, anchorY, dstW, dstH,
                                pagePipeline, crop, pageScale, shiftX, shiftY,
                            )
                        } else {
                        // KMK <--
                        // KMK --> Compare the ordinary draw's real band with the tile clip.
                        val fastPageBand = continuousFastPageBand(
                            anchorY, s.scale, vp.docTop, vp.contentHeight, shiftY,
                        )
                        // KMK <--
                        page.forEachImage { image, srcOffsetX, sideScale ->
                            if (image.mipmaps.isEmpty()) return@forEachImage
                            // KMK --> Entry animation scales around the slot.
                            val imageScale = pageScale * s.scale * sideScale * entry.scale
                            // KMK <--
                            val docCenterX =
                                shiftX + pageScale * (srcOffsetX + sideScale * image.offsetX)
                            // A composed page lands where the window draws it - see [composeLeft].
                            val compose = page is ImagePage.Compose
                            val origin = image.pageOrigin
                            val targetX = if (compose) {
                                // KMK --> Match the live window's content-column origin exactly.
                                composeLeft(anchorX, s.scale, contentWidth) +
                                    imageScale * (origin.x + 0.5f * image.width) + entryShiftX
                                // KMK <--
                            } else {
                                // KMK --> Side entry shifts the ordinary page too.
                                anchorX + s.scale * docCenterX + entryShiftX
                                // KMK <--
                            }
                            val targetY = if (compose) {
                                // KMK --> Entry animation shifts the composed page too.
                                composeTop(
                                    anchorY,
                                    s.scale,
                                    vp.docTop
                                ) + imageScale * (origin.y + 0.5f * image.height) + entryShiftY
                                // KMK <--
                            } else {
                                // KMK --> The band owns the page center and crop shift.
                                fastPageBand.top + 0.5f * s.scale * vp.contentHeight +
                                    imageScale * image.offsetY + entryShiftY
                                // KMK <--
                            }
                            val (x, y) = solveImagePlacement(
                                targetX, targetY, imageScale, image, dstW, dstH
                            )
                            RenderPage.renderFast(
                                pass, image, texture, x, y, imageScale,
                                // KMK --> A stencil-free pass must use the unmasked pipeline twins.
                                masked = pagePipeline == ContinuousPagePipeline.MASKED,
                                // KMK <--
                                src = crop?.let {
                                    cropInImage(
                                        it,
                                        page,
                                        image,
                                        srcOffsetX,
                                        sideScale
                                    )
                                },
                                filtered = tiles.filteredRegions(image),
                            )
                        }
                        // KMK --> The chunked branch owns this closing brace.
                        }
                        // KMK <--
                    }

                    // Last, and over this page's content band only - pages tile vertically, so
                    // veiling anything taller fades its neighbours too.
                    if (page.fade < 1f) {
                        // KMK --> The veil follows the entry's scale and slide as well as the
                        // ordinary draw; a settled veil over a moving page flickers at its seam.
                        val settledBand = continuousFastPageBand(
                            anchorY, s.scale, vp.docTop, vp.contentHeight,
                        )
                        val entryBand = continuousEntryPageBand(settledBand, entry.scale, entryShiftY)
                        val entryHalfWidth = s.scale * entry.scale * contentWidth / 2f
                        // KMK <--
                        page.drawFade(
                            pass,
                            texture.format,
                            // KMK --> Reviewed Hyoukan v60 renderer overlay; see FEATURE_LEDGER.md.
                            (anchorX + entryShiftX - entryHalfWidth) / dstW,
                            // KMK <--
                            // KMK --> The veil's vertical band is the animated one.
                            entryBand.top / dstH,
                            // KMK <--
                            // KMK --> Reviewed Hyoukan v60 renderer overlay; see FEATURE_LEDGER.md.
                            (anchorX + entryShiftX + entryHalfWidth) / dstW,
                            // KMK <--
                            // KMK --> Fade rects share the same attachment contract as page draws.
                            entryBand.bottom / dstH,
                            masked = pagePipeline == ContinuousPagePipeline.MASKED,
                            // KMK <--
                        )
                    }
                }
            }
        } else {
            Draw.clear(encoder, texture, s.backgroundColor)
        }

        s.pages.forEach { vp ->
            if (vp.page is ImagePage.ImageSingle) return@forEach
            // captureRenderState's isDecoded filter already excluded anything that isn't a
            // Render page with drawable content.
            val page = vp.page as ImagePage.Render
            if (page.destroyed) return@forEach

            // Render's x/y/scale are fractions of dst, not of this page's own width/height,
            // which is never stretched to the viewer's width (see [getPageHeight]). So no
            // dstW/page.width factor belongs here - folding one in scales its content by that
            // ratio. page.x/page.y are left out for the same reason: they're in that
            // dst-fraction unit and can't be added to vp.docTop's doc-space pixels.
            val renderScale = s.scale * page.scale
            val targetX = anchorX
            val targetY = anchorY + s.scale * (vp.docTop + 0.5f * vp.contentHeight)

            val x = (targetX - dstW / 2f) / (renderScale * dstW)
            val y = (targetY - dstH / 2f) / (renderScale * dstH)
            page.renderLoaded(encoder, x, y, renderScale, texture)
        }
    }

    // KMK -->
    /**
     * [page]'s chunks for the current style and size, cut once per page instead of once per
     * frame: the layout is deterministic per page, and an entry redraws the same pieces for its
     * whole duration.
     */
    private fun entryChunksFor(page: ImagePage.ImageSingle): List<PageEntryChunk> {
        val key = EntryChunkKey(entryAnimation, page.entryReversed, page.width, page.height)
        entryChunkLayouts[page]?.let { (cachedKey, chunks) ->
            if (cachedKey == key) return chunks
        }
        val chunks = pageEntryChunks(
            entryAnimation,
            System.identityHashCode(page).toLong(),
            page.width.toFloat(),
            page.height.toFloat(),
            fromTop = page.entryReversed,
        )
        entryChunkLayouts[page] = key to chunks
        return chunks
    }

    /**
     * Chunked entry: draws one entering page as its pieces. Each piece draws only its own source
     * region, so disjoint pieces never blend twice, and the pixel work stays near one page draw.
     * Every piece shares the page's settled rect and applies its own slide around its centre.
     */
    private fun drawChunkedEntry(
        pass: GPURenderPassEncoder,
        texture: GPUTexture,
        s: ContinuousRenderSnapshot,
        vp: VisiblePage,
        page: ImagePage.ImageSingle,
        anchorX: Float,
        anchorY: Float,
        dstW: Float,
        dstH: Float,
        pagePipeline: ContinuousPagePipeline,
        crop: Rect?,
        pageScale: Float,
        shiftX: Float,
        shiftY: Float,
    ) {
        val pageW = page.width.toFloat()
        val pageH = page.height.toFloat()
        val chunks = entryChunksFor(page)
        if (chunks.isEmpty()) return
        // The page's settled rect on screen - what every piece starts from.
        val compose = page is ImagePage.Compose
        val settledLeft = if (compose) {
            composeLeft(anchorX, s.scale, contentWidth)
        } else {
            anchorX + s.scale * shiftX - 0.5f * s.scale * contentWidth
        }
        val settledTop = if (compose) {
            composeTop(anchorY, s.scale, vp.docTop)
        } else {
            continuousFastPageBand(anchorY, s.scale, vp.docTop, vp.contentHeight, shiftY).top
        }
        val settledWidth = s.scale * contentWidth
        val settledHeight = s.scale * vp.contentHeight
        if (settledWidth <= 0f || settledHeight <= 0f) return
        val masked = pagePipeline == ContinuousPagePipeline.MASKED
        // Where the page's own pixels land: the visible part of the page (the crop, or the whole
        // page) fills the settled rect. The pieces are cut in page pixels, so this is what turns
        // a piece's source rect into the rect it draws in.
        val placement = PageEntryPlacement(
            left = settledLeft,
            top = settledTop,
            width = settledWidth,
            height = settledHeight,
            pageWidth = pageW,
            pageHeight = pageH,
            visibleLeft = crop?.left?.toFloat() ?: 0f,
            visibleTop = crop?.top?.toFloat() ?: 0f,
            visibleWidth = crop?.width()?.toFloat() ?: pageW,
            visibleHeight = crop?.height()?.toFloat() ?: pageH,
            // A slide is a fixed on-screen distance, so a long page does not animate faster.
            offsetHeight = dstH,
        )

        for (chunk in chunks) {
            val frame = chunkEntryFrame(chunk, page.entryProgress)
            if (frame.alpha <= 0f) continue
            // Scale around the piece's own centre, as the whole-page styles scale around the slot.
            fun mapX(pageX: Float) = pageEntryPieceX(placement, chunk.bounds, frame, pageX)
            fun mapY(pageY: Float) = pageEntryPieceY(placement, chunk.bounds, frame, pageY)
            // The piece's transformed bounds, reused for the cull and its veil. Off the target,
            // nothing would be drawn anyway: skipping saves the piece's whole draw (and its
            // bind group), which on a long page is most of them.
            val pieceLeft = mapX(chunk.bounds.left * pageW)
            val pieceRight = mapX(chunk.bounds.right * pageW)
            val pieceTop = mapY(chunk.bounds.top * pageH)
            val pieceBottom = mapY(chunk.bounds.bottom * pageH)
            if (pieceRight < 0f || pieceLeft > dstW || pieceBottom < 0f || pieceTop > dstH) continue

            for (rect in chunk.rects) {
                val rectLeft = rect.left * pageW
                val rectTop = rect.top * pageH
                val rectRight = rect.right * pageW
                val rectBottom = rect.bottom * pageH
                page.forEachImage { image, offsetX, sideScale ->
                    if (image.mipmaps.isEmpty()) return@forEachImage
                    // The image's visible source rect in page space: its crop (or whole self),
                    // mapped through this side's placement.
                    val limit = image.cropRect ?: Rect(0, 0, image.width, image.height)
                    val ccx = (limit.left + limit.right) * 0.5f
                    val ccy = (limit.top + limit.bottom) * 0.5f
                    val visCenterX = pageW / 2f + offsetX + image.offsetX * sideScale +
                        (ccx - image.width / 2f) * sideScale
                    val visCenterY = pageH / 2f + image.offsetY * sideScale +
                        (ccy - image.height / 2f) * sideScale
                    val halfW = 0.5f * limit.width() * sideScale
                    val halfH = 0.5f * limit.height() * sideScale
                    // Honour the page-level crop too, in page pixels.
                    val left = max(rectLeft, max(visCenterX - halfW, crop?.left?.toFloat() ?: 0f))
                    val top = max(rectTop, max(visCenterY - halfH, crop?.top?.toFloat() ?: 0f))
                    val right = min(rectRight, min(visCenterX + halfW, crop?.right?.toFloat() ?: pageW))
                    val bottom = min(rectBottom, min(visCenterY + halfH, crop?.bottom?.toFloat() ?: pageH))
                    if (left >= right || top >= bottom) return@forEachImage

                    fun imageX(pageX: Float) =
                        (pageX - pageW / 2f - offsetX) / sideScale - image.offsetX +
                            image.width / 2f
                    fun imageY(pageY: Float) =
                        (pageY - pageH / 2f) / sideScale - image.offsetY + image.height / 2f

                    val imageScale = pageScale * s.scale * sideScale * frame.scale
                    // The image centre's target, solved so the part's centre lands where the
                    // chunk transform puts it.
                    val partCenterX = (left + right) * 0.5f
                    val partCenterY = (top + bottom) * 0.5f
                    val targetX = mapX(partCenterX) - imageScale * (imageX(partCenterX) - image.width / 2f)
                    val targetY = mapY(partCenterY) - imageScale * (imageY(partCenterY) - image.height / 2f)
                    val (x, y) = solveImagePlacement(targetX, targetY, imageScale, image, dstW, dstH)
                    RenderPage.renderFast(
                        pass, image, texture, x, y, imageScale,
                        masked = masked,
                        src = RectF(imageX(left), imageY(top), imageX(right), imageY(bottom)),
                        filtered = tiles.filteredRegions(image),
                    )
                }
            }
            // The piece's own veil: what is left of its alpha, over its transformed bounds.
            page.drawEntryVeil(
                pass,
                texture.format,
                pieceLeft / dstW,
                pieceTop / dstH,
                pieceRight / dstW,
                pieceBottom / dstH,
                1f - frame.alpha,
                masked,
            )
        }
    }
    // KMK <--
}

// KMK --> Pure early-null cases of maxScrollY for an already measured forward walk.
/**
 * True only when the measured pages prove `maxScrollY()` would return null: either enough content
 * remains below the viewport, or an unsized page makes the end unknown. False is not proof of an
 * end; a truncated walk must still run the ordinary clamp.
 */
internal fun continuousDocumentEndClampIsNoOp(
    pageCount: Int,
    contentHeightAt: (Int) -> Float,
    pageGapPx: Float,
    bottomEdge: Double,
    scrollY: Double,
): Boolean {
    var slotTop = 0.0
    for (i in 0 until pageCount) {
        val contentHeight = contentHeightAt(i).toDouble()
        if (contentHeight <= 0.0) return true
        if (slotTop + contentHeight - bottomEdge > scrollY) return true
        slotTop += contentHeight + pageGapPx
    }
    return false
}
// KMK <--
