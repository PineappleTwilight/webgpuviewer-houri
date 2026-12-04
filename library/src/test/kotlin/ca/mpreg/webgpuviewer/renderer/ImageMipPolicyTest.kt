package ca.mpreg.webgpuviewer.renderer

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ImageMipPolicyTest {
    @Test
    fun `chain continues to the uploader floor`() {
        var width = 960
        var height = 1376
        var levels = 1
        while (ImageMipPolicy.shouldBuildNextLevel(width, height)) {
            width /= 2
            height /= 2
            levels++
        }
        assertTrue(width >= ImageMipPolicy.MIN_MIP_DIMENSION)
        assertTrue(height >= ImageMipPolicy.MIN_MIP_DIMENSION)
        assertEquals(7, levels)
        assertFalse(ImageMipPolicy.shouldBuildNextLevel(15, 32))
        assertFalse(ImageMipPolicy.shouldBuildNextLevel(32, 15))
        assertTrue(ImageMipPolicy.shouldBuildNextLevel(16, 16))
    }

    @Test
    fun `selection rounds to the nearest level instead of flooring`() {
        assertEquals(0, ImageMipPolicy.levelForScale(1f, 4))
        assertEquals(0, ImageMipPolicy.levelForScale(0.9f, 4))
        assertEquals(1, ImageMipPolicy.levelForScale(0.6f, 4))
        assertEquals(1, ImageMipPolicy.levelForScale(0.5f, 4))
        assertEquals(2, ImageMipPolicy.levelForScale(0.3f, 4))
        assertEquals(3, ImageMipPolicy.levelForScale(0.1f, 4))
    }

    @Test
    fun `selection handles invalid scales and level bounds`() {
        assertEquals(0, ImageMipPolicy.levelForScale(0f, 4))
        assertEquals(0, ImageMipPolicy.levelForScale(-1f, 4))
        assertEquals(0, ImageMipPolicy.levelForScale(Float.NaN, 4))
        assertEquals(0, ImageMipPolicy.levelForScale(Float.POSITIVE_INFINITY, 4))
        assertEquals(0, ImageMipPolicy.levelForScale(0.1f, 0))
        assertEquals(0, ImageMipPolicy.levelForScale(0.1f, 1))
        assertEquals(1, ImageMipPolicy.levelForScale(0.01f, 2))
    }
}
