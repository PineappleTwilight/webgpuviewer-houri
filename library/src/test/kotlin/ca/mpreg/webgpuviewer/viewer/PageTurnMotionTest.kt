package ca.mpreg.webgpuviewer.viewer

import org.junit.Assert.assertTrue
import org.junit.Test

class PageTurnMotionTest {

    @Test
    fun `final page-turn snap stays below half a physical pixel`() {
        val largestExpectedViewportPx = 4096
        val remainingPixels = PageTurnMotion.OFFSET_VISIBILITY_THRESHOLD * largestExpectedViewportPx

        assertTrue(remainingPixels < 0.5f)
    }

    @Test
    fun `page-turn threshold is tighter than the former visible offset`() {
        assertTrue(PageTurnMotion.OFFSET_VISIBILITY_THRESHOLD < 0.002f)
    }
}
