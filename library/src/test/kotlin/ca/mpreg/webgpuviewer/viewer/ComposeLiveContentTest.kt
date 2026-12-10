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
}
