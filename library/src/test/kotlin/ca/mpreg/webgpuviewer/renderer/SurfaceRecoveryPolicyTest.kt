package ca.mpreg.webgpuviewer.renderer

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class SurfaceRecoveryPolicyTest {
    @Test
    fun `lost device surface is abandoned without a native close`() {
        var closes = 0

        closeSurfaceForRecovery(deviceLost = true) { closes++ }

        assertEquals(0, closes)
    }

    @Test
    fun `healthy surface recreation still closes the old surface`() {
        var closes = 0

        closeSurfaceForRecovery(deviceLost = false) { closes++ }

        assertEquals(1, closes)
    }

    @Test
    fun `ordinary close failure remains best effort`() {
        closeSurfaceForRecovery(deviceLost = false) {
            throw IllegalStateException("close failed")
        }
    }
}
