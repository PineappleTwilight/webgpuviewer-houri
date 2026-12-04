package ca.mpreg.webgpuviewer.viewer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ContinuousPageWalkTest {
    @Test
    fun measuredPageHoldsAtOrBeforeItsBottom() {
        assertEquals(
            ContinuousForwardPageAction.HOLD_POSITION,
            continuousForwardPageAction(900.0, 1_000f, 1_000f),
        )
        assertEquals(
            ContinuousForwardPageAction.HOLD_POSITION,
            continuousForwardPageAction(1_000.0, 1_000f, 1_000f),
        )
    }

    @Test
    fun measuredPageAdvancesOnlyPastItsBottom() {
        assertEquals(
            ContinuousForwardPageAction.ADVANCE_PAGE,
            continuousForwardPageAction(1_001.0, 1_000f, 1_000f),
        )
    }

    @Test
    fun measuredPageGapRemainsPartOfItsSlot() {
        assertEquals(
            ContinuousForwardPageAction.HOLD_POSITION,
            continuousForwardPageAction(1_100.0, 1_000f, 1_200f),
        )
        assertEquals(
            ContinuousForwardPageAction.ADVANCE_PAGE,
            continuousForwardPageAction(1_201.0, 1_000f, 1_200f),
        )
    }

    @Test
    fun unsizedPageWaitsEvenWithAPageGap() {
        assertEquals(
            ContinuousForwardPageAction.WAIT_FOR_SIZE,
            continuousForwardPageAction(500.0, 0f, 0f),
        )
        assertEquals(
            ContinuousForwardPageAction.WAIT_FOR_SIZE,
            continuousForwardPageAction(500.0, 0f, 200f),
        )
    }

    @Test
    fun invalidPageHeightWaitsInsteadOfWalkingChapters() {
        assertEquals(
            ContinuousForwardPageAction.WAIT_FOR_SIZE,
            continuousForwardPageAction(500.0, -1f, 0f),
        )
        assertEquals(
            ContinuousForwardPageAction.WAIT_FOR_SIZE,
            continuousForwardPageAction(500.0, Float.NaN, 0f),
        )
        assertEquals(
            ContinuousForwardPageAction.WAIT_FOR_SIZE,
            continuousForwardPageAction(500.0, Float.POSITIVE_INFINITY, 0f),
        )
    }

    @Test
    fun oneFlingCannotSkipFromChapterOneToTheChapterThreeFourBoundary() {
        data class Page(val name: String, val contentHeight: Float) {
            val slotHeight: Float get() = contentHeight
        }

        val pages = listOf(
            Page("chapter 1 / current", 1_000f),
            Page("chapter 1 / loading", 0f),
            Page("chapter 2 / loading", 0f),
            Page("chapter 2 / next loading", 0f),
            Page("chapter 3 / loading", 0f),
            Page("chapter 3 -> 4 boundary", 0f),
        )
        var index = 0
        var scrollY = 50_000.0
        var guard = 0
        while (guard++ < 100) {
            val page = pages[index]
            when (continuousForwardPageAction(scrollY, page.contentHeight, page.slotHeight)) {
                ContinuousForwardPageAction.HOLD_POSITION -> break
                ContinuousForwardPageAction.WAIT_FOR_SIZE -> {
                    scrollY = 0.0
                    break
                }
                ContinuousForwardPageAction.ADVANCE_PAGE -> {
                    if (index == pages.lastIndex) break
                    scrollY -= page.slotHeight
                    index++
                }
            }
        }

        assertEquals("chapter 1 / loading", pages[index].name)
        assertEquals(0.0, scrollY, 0.0)
    }
}

class ContinuousAnchorTest {
    @Test
    fun composeOriginUsesTheCenteredContentColumn() {
        assertEquals(270f, continuousComposeLeft(540f, 1f, 540f))
        assertEquals(0f, continuousComposeLeft(540f, 1f, 1_080f))
        assertEquals(160f, continuousComposeLeft(700f, 2f, 540f))
    }

    @Test
    fun decodeGrowthPreservesAbsoluteOffset() {
        assertEquals(
            1_600.0,
            continuousScrollAfterPageHeightChange(1_600.0, 1_920f, 8_192f, false),
            0.0,
        )
        assertEquals(
            1_900.0,
            continuousScrollAfterPageHeightChange(1_900.0, 1_920f, 8_192f, false),
            0.0,
        )
    }

    @Test
    fun decodeShrinkStopsAtTheNewBottom() {
        assertEquals(
            1_000.0,
            continuousScrollAfterPageHeightChange(1_600.0, 1_920f, 1_000f, false),
            0.0,
        )
    }

    @Test
    fun viewportResizePreservesFractionalOffset() {
        assertEquals(
            3_200.0,
            continuousScrollAfterPageHeightChange(1_600.0, 1_920f, 3_840f, true),
            0.0,
        )
        assertEquals(
            800.0,
            continuousScrollAfterPageHeightChange(1_600.0, 3_840f, 1_920f, true),
            0.0,
        )
    }

    @Test
    fun decodeGrowthDoesNotCarryAnOldPlaceholderEndPinToTheDecodedBottom() {
        assertFalse(shouldHoldDocumentEndAfterPageHeightChange(false, true))
        assertTrue(shouldHoldDocumentEndAfterPageHeightChange(true, true))
        assertFalse(shouldHoldDocumentEndAfterPageHeightChange(true, false))
    }

    @Test
    fun missingOrInvalidMeasurementsDoNotMoveTheReader() {
        assertEquals(1_600.0, continuousScrollAfterPageHeightChange(1_600.0, 0f, 8_192f, false), 0.0)
        assertEquals(1_600.0, continuousScrollAfterPageHeightChange(1_600.0, 1_920f, 0f, false), 0.0)
        assertEquals(
            1_600.0,
            continuousScrollAfterPageHeightChange(1_600.0, Float.NaN, 8_192f, false),
            0.0,
        )
        assertEquals(
            1_600.0,
            continuousScrollAfterPageHeightChange(1_600.0, 1_920f, 1_920f, false),
            0.0,
        )
    }
}
