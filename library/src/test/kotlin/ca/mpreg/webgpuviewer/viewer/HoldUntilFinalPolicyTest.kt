package ca.mpreg.webgpuviewer.viewer

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HoldUntilFinalPolicyTest {
    @Test
    fun firstLoadingFrameDraws() {
        assertFalse(shouldHoldUntilFinal(HoldStage.Loading, null))
    }

    @Test
    fun loadingProgressIsNeverHeld() {
        assertFalse(shouldHoldUntilFinal(HoldStage.Loading, HoldStage.Loading))
    }

    @Test
    fun everyAnimatedLoadingUpdateDraws() {
        var shown: HoldStage? = null
        repeat(20) {
            assertFalse(shouldHoldUntilFinal(HoldStage.Loading, shown))
            shown = HoldStage.Loading
        }
    }

    @Test
    fun onlyRepeatedFastFramesAreHeld() {
        assertFalse(shouldHoldUntilFinal(HoldStage.Fast, null))
        assertFalse(shouldHoldUntilFinal(HoldStage.Fast, HoldStage.Loading))
        assertTrue(shouldHoldUntilFinal(HoldStage.Fast, HoldStage.Fast))
        assertFalse(shouldHoldUntilFinal(HoldStage.Final, null))
        assertFalse(shouldHoldUntilFinal(HoldStage.Final, HoldStage.Fast))
        assertFalse(shouldHoldUntilFinal(HoldStage.Final, HoldStage.Final))
        assertFalse(shouldHoldUntilFinal(HoldStage.Loading, HoldStage.Fast))
        assertFalse(shouldHoldUntilFinal(HoldStage.Loading, HoldStage.Final))
    }
}
