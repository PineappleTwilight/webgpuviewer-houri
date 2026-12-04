package ca.mpreg.webgpuviewer.viewer

import org.junit.Assert.assertEquals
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
