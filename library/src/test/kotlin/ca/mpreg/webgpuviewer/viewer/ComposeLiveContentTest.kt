package ca.mpreg.webgpuviewer.viewer

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ComposeLiveContentTest {
    private val captured = ImagePage.Compose()
    private val live = object : ImagePage.Compose() {
        override val usesLiveWindow: Boolean get() = true
    }
    private val placement = PagePlacement(12f, 34f, 1f)

    @Test
    fun ordinaryComposeWaitsForStillness() {
        assertNull(composeWindowPlacement(captured, placement, stillPasses = 0))
        assertSame(placement, composeWindowPlacement(captured, placement, stillPasses = 3))
    }

    @Test
    fun liveComposeCapturesFallbackOnlyUntilWindowPresents() {
        assertSame(placement, composeWindowPlacement(live, placement, stillPasses = 0))
        assertTrue(shouldCaptureComposePage(live, liveWindowPresented = false))
        assertFalse(liveWindowPresentationReady(warmup = 1))
        assertTrue(liveWindowPresentationReady(warmup = 0))
        assertFalse(shouldCaptureComposePage(live, liveWindowPresented = true))
    }

    @Test
    fun offscreenAndOrdinaryPoliciesRemainSafe() {
        assertNull(composeWindowPlacement(live, null, stillPasses = 20))
        assertTrue(shouldCaptureComposePage(captured))
    }

    @Test
    fun capturesArePacedAfterTheFirstSnapshot() {
        val interval = 50_000_000L
        assertTrue(
            composeCaptureDue(
                hasSnapshot = false, warmup = 0, sinceLastCaptureNanos = 0, intervalNanos = interval,
            ),
        )
        assertTrue(
            composeCaptureDue(
                hasSnapshot = true, warmup = 1, sinceLastCaptureNanos = 0, intervalNanos = interval,
            ),
        )
        assertFalse(
            composeCaptureDue(
                hasSnapshot = true, warmup = 0, sinceLastCaptureNanos = 16_000_000, intervalNanos = interval,
            ),
        )
        assertTrue(
            composeCaptureDue(
                hasSnapshot = true, warmup = 0, sinceLastCaptureNanos = interval, intervalNanos = interval,
            ),
        )
    }

    @Test
    fun liveChromeIsPlacedByItsOwnGeometry() {
        // Intersecting the viewport is enough; the render walk need not list a loading page.
        assertTrue(livePlacementVisible(top = -100f, drawnHeight = 400f, viewportHeight = 1000f))
        assertTrue(livePlacementVisible(top = 900f, drawnHeight = 400f, viewportHeight = 1000f))
        // Entirely above or below the viewport is not placed.
        assertFalse(livePlacementVisible(top = -500f, drawnHeight = 400f, viewportHeight = 1000f))
        assertFalse(livePlacementVisible(top = 1000f, drawnHeight = 400f, viewportHeight = 1000f))
        // An unmeasured page has nothing to draw.
        assertFalse(livePlacementVisible(top = 0f, drawnHeight = 0f, viewportHeight = 1000f))
    }
}
