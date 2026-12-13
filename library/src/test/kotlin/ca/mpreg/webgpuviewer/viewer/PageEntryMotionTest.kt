package ca.mpreg.webgpuviewer.viewer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PageEntryMotionTest {

    private val styles = PageEntryAnimation.entries

    @Test
    fun noneIsAlwaysIdentity() {
        for (progress in listOf(0f, 0.3f, 1f)) {
            assertEquals(PageEntryFrame(1f), pageEntryFrame(PageEntryAnimation.NONE, progress))
        }
    }

    @Test
    fun everyStyleSettlesAtIdentity() {
        for (style in styles) {
            val frame = pageEntryFrame(style, 1f)
            assertEquals("$style alpha", 1f, frame.alpha, 0.0001f)
            assertEquals("$style offsetX", 0f, frame.offsetX, 0.0001f)
            assertEquals("$style offsetY", 0f, frame.offsetY, 0.0001f)
            assertEquals("$style scale", 1f, frame.scale, 0.0001f)
        }
    }

    @Test
    fun everyStyleStaysBoundedAndMonotonic() {
        for (style in styles) {
            var previous = pageEntryFrame(style, 0f)
            for (step in 1..20) {
                val frame = pageEntryFrame(style, step / 20f)
                assertTrue("$style alpha in range", frame.alpha in 0f..1f)
                assertTrue("$style scale never exceeds one", frame.scale <= 1f + 0.0001f)
                assertTrue("$style alpha never decreases", frame.alpha >= previous.alpha - 0.0001f)
                assertTrue("$style scale never decreases", frame.scale >= previous.scale - 0.0001f)
                assertTrue("$style vertical shift never grows", kotlin.math.abs(frame.offsetY) <= kotlin.math.abs(previous.offsetY) + 0.0001f)
                previous = frame
            }
        }
    }

    @Test
    fun connectedTileStartsBelowItsSlotAndLocksUpward() {
        val start = pageEntryFrame(PageEntryAnimation.CONNECTED_TILE, 0f)
        assertTrue("starts shifted down", start.offsetY > 0f)
        assertEquals(0f, start.alpha, 0f)
        // It is opaque early - the slide is what the eye follows.
        assertEquals(1f, pageEntryFrame(PageEntryAnimation.CONNECTED_TILE, 0.4f).alpha, 0f)
    }

    @Test
    fun growInStartsSmall() {
        assertEquals(0.92f, pageEntryFrame(PageEntryAnimation.GROW_IN, 0f).scale, 0.0001f)
        assertEquals(1f, pageEntryFrame(PageEntryAnimation.GROW_IN, 1f).scale, 0.0001f)
    }

    @Test
    fun slideSideFollowsTheReadingDirection() {
        val forward = pageEntryFrame(PageEntryAnimation.SLIDE_SIDE, 0f, side = 1f)
        val backward = pageEntryFrame(PageEntryAnimation.SLIDE_SIDE, 0f, side = -1f)
        assertTrue(forward.offsetX > 0f)
        assertTrue(backward.offsetX < 0f)
        assertEquals(0f, forward.offsetX + backward.offsetX, 0.0001f)
    }

    @Test
    fun progressIsTimeBasedAndClamped() {
        assertEquals(0f, pageEntryProgress(0L), 0f)
        assertEquals(0f, pageEntryProgress(-5L), 0f)
        assertEquals(0.5f, pageEntryProgress(PAGE_ENTRY_DURATION_MS / 2L), 0.01f)
        assertEquals(1f, pageEntryProgress(PAGE_ENTRY_DURATION_MS.toLong()), 0f)
        assertEquals(1f, pageEntryProgress(PAGE_ENTRY_DURATION_MS * 10L), 0f)
    }

    @Test
    fun theNextEntryStartsStaggeredIntoThePreviousOne() {
        assertEquals(
            PAGE_ENTRY_DURATION_MS / 2L * 1_000_000L,
            pageEntryStaggerNanos(PAGE_ENTRY_DURATION_MS),
        )
        // A longer duration stretches the gap, so the setting paces the whole burst.
        assertTrue(
            pageEntryStaggerNanos(PAGE_ENTRY_DURATION_MS * 2) >
                pageEntryStaggerNanos(PAGE_ENTRY_DURATION_MS),
        )
        // Degenerate durations still leave a usable gap instead of starting every page at once.
        assertTrue(pageEntryStaggerNanos(0) > 0L)
        assertTrue(pageEntryStaggerNanos(-5) > 0L)
    }

    @Test
    fun onlyNoneIsStatic() {
        assertFalse(pageEntryAnimates(PageEntryAnimation.NONE))
        assertTrue(pageEntryAnimates(PageEntryAnimation.CONNECTED_TILE))
    }

    @Test
    fun entryClockStartsOnlyOnceThePageIsInTheViewport() {
        // Viewport 1000..2000 in document space.
        fun visible(pageTop: Float, pageHeight: Float) =
            pageEntryInViewport(pageTop, pageHeight, viewportTop = 1000f, viewportBottom = 2000f)

        // Fully below it: the render walk still includes this page in its margin.
        assertFalse(visible(pageTop = 2100f, pageHeight = 800f))
        // Fully above it.
        assertFalse(visible(pageTop = 100f, pageHeight = 800f))
        // Exactly touching an edge is not visible.
        assertFalse(visible(pageTop = 2000f, pageHeight = 800f))
        assertFalse(visible(pageTop = 200f, pageHeight = 800f))
        // One pixel in from either edge starts it.
        assertTrue(visible(pageTop = 1999f, pageHeight = 800f))
        assertTrue(visible(pageTop = 201f, pageHeight = 800f))
        // A page taller than the viewport spans it.
        assertTrue(visible(pageTop = 0f, pageHeight = 9000f))
    }

    @Test
    fun entryClockRejectsDegenerateGeometry() {
        assertFalse(pageEntryInViewport(0f, 0f, 0f, 1000f))
        assertFalse(pageEntryInViewport(0f, -5f, 0f, 1000f))
        assertFalse(pageEntryInViewport(0f, 100f, 1000f, 1000f))
        assertFalse(pageEntryInViewport(0f, 100f, 1000f, 0f))
        assertFalse(pageEntryInViewport(Float.NaN, 100f, 0f, 1000f))
        assertFalse(pageEntryInViewport(0f, Float.POSITIVE_INFINITY, 0f, 1000f))
        assertFalse(pageEntryInViewport(0f, 100f, Float.NaN, 1000f))
        assertFalse(pageEntryInViewport(0f, 100f, 0f, Float.NEGATIVE_INFINITY))
    }
}
