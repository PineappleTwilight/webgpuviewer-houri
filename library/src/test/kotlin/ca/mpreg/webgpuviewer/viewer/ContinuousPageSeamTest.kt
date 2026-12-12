package ca.mpreg.webgpuviewer.viewer

import org.junit.Assert.assertEquals
import org.junit.Test

class ContinuousPageSeamTest {
    private fun tileBand(
        anchorY: Float,
        scale: Float,
        docTop: Float,
        contentHeight: Float,
        shiftY: Float = 0f,
    ) = continuousTilePageBand(
        anchorY = anchorY,
        scale = scale,
        docTop = docTop,
        contentHeight = contentHeight,
        shiftY = shiftY,
    )

    @Test
    fun cachedUpperPageMeetsFastLowerPageAtFractionalCameraPositions() {
        val upper = tileBand(100.4f, 1f, 0f, 1_000f)
        val lower = continuousFastPageBand(100.4f, 1f, 1_000f, 1_200f)

        assertEquals(upper.bottom, lower.top, 0.001f)
    }

    @Test
    fun fastUpperPageMeetsCachedLowerPageAtFractionalCameraPositions() {
        val upper = continuousFastPageBand(100.4f, 1f, 0f, 1_000f)
        val lower = tileBand(100.4f, 1f, 1_000f, 1_200f)

        assertEquals(upper.bottom, lower.top, 0.001f)
    }

    @Test
    fun mixedPathsRemainSeamlessAcrossZoomAndFractionalPageHeights() {
        for (i in 0 until 1_000) {
            val anchorY = 100.01f + i * 0.013f
            val upper = tileBand(anchorY, 0.75f, 0f, 1_333.3335f)
            val lower = continuousFastPageBand(anchorY, 0.75f, 1_333.3335f, 1_777.7778f)

            assertEquals("camera=$anchorY", upper.bottom, lower.top, 0.001f)
        }
    }

    @Test
    fun mixedPathsPreserveOnlyTheConfiguredGap() {
        val upper = tileBand(100.4f, 1f, 0f, 1_000f)
        val lower = continuousFastPageBand(100.4f, 1f, 1_024f, 1_200f)

        assertEquals(24f, lower.top - upper.bottom, 0.001f)
    }

    @Test
    fun cropShiftDoesNotMoveTheTwoPathsApart() {
        val upper = continuousFastPageBand(100.4f, 1f, 0f, 1_000f, shiftY = 12.5f)
        val lower = tileBand(100.4f, 1f, 1_000f, 1_200f, shiftY = 12.5f)

        assertEquals(upper.bottom, lower.top, 0.001f)
    }

    @Test
    fun entryFadeBandSharesTheAnimatedPagesGeometry() {
        val settled = ContinuousPageBand(top = 100f, bottom = 300f)
        val entering = continuousEntryPageBand(settled, scale = 0.5f, offsetY = 20f)

        assertEquals(170f, entering.top, 0.001f)
        assertEquals(270f, entering.bottom, 0.001f)
        assertEquals(220f, (entering.top + entering.bottom) * 0.5f, 0.001f)

        val home = continuousEntryPageBand(settled, scale = 1f, offsetY = 0f)
        assertEquals(settled, home)
    }

    @Test
    fun anAnimatedEntryNeverDrawsStaticTilesUnderneathItself() {
        val entering = continuousPageDrawPlan(tilesCovered = true, entryActive = true)
        assertEquals(false, entering.drawTiles)
        assertEquals(true, entering.drawFast)

        val enteringUncached = continuousPageDrawPlan(tilesCovered = false, entryActive = true)
        assertEquals(false, enteringUncached.drawTiles)
        assertEquals(true, enteringUncached.drawFast)
    }

    @Test
    fun aSettledPageKeepsTheOrdinaryTileCoveragePath() {
        val covered = continuousPageDrawPlan(tilesCovered = true, entryActive = false)
        assertEquals(true, covered.drawTiles)
        assertEquals(false, covered.drawFast)

        val uncovered = continuousPageDrawPlan(tilesCovered = false, entryActive = false)
        assertEquals(true, uncovered.drawTiles)
        assertEquals(true, uncovered.drawFast)
    }

    @Test
    fun longDocumentUsesOriginalDocumentTopInsteadOfCenterReconstruction() {
        var docTop = 0f
        repeat(500) { docTop += 1_333.3335f }
        val upper = tileBand(250.4f, 1f, docTop, 1_333.3335f)
        val lower = continuousFastPageBand(250.4f, 1f, docTop + 1_333.3335f, 1_200f)

        assertEquals(upper.bottom, lower.top, 0.001f)
    }
}
