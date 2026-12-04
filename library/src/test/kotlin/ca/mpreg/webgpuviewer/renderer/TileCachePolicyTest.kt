package ca.mpreg.webgpuviewer.renderer

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class TileCachePolicyTest {
    private val powerVr = "vendor=img-tec arch=rogue device=PowerVR Rogue GE8322"
    private val mali = "vendor=arm arch=mali device=Mali-G76"

    @Test
    fun `PowerVR follows upstream cache preference`() {
        assertTrue(TileCachePolicy.isEnabled(true, powerVr))
        assertFalse(TileCachePolicy.isEnabled(false, powerVr))
    }

    @Test
    fun `other adapters follow the same preference`() {
        assertTrue(TileCachePolicy.isEnabled(true, mali))
        assertFalse(TileCachePolicy.isEnabled(false, mali))
        assertTrue(TileCachePolicy.isEnabled(true, "unknown"))
    }

    @Test
    fun `PowerVR recognition remains available for diagnostics and pacing`() {
        assertTrue(TileCachePolicy.isPowerVr(powerVr))
        assertTrue(TileCachePolicy.isPowerVr(powerVr.uppercase()))
        assertTrue(TileCachePolicy.isPowerVr("arch=rogue"))
        assertFalse(TileCachePolicy.isPowerVr(mali))
    }
}
