package ca.mpreg.webgpuviewer.renderer

import kotlin.math.log2
import kotlin.math.round

/** Mip-chain sizing and selection for the direct, tile-cache-free page draw. */
internal object ImageMipPolicy {

    /** Smallest mip dimension the GPU uploader accepts. */
    const val MIN_MIP_DIMENSION = 8

    /** Whether another half-size level is worth building from [width] x [height]. */
    fun shouldBuildNextLevel(width: Int, height: Int): Boolean =
        width >= MIN_MIP_DIMENSION * 2 && height >= MIN_MIP_DIMENSION * 2

    /**
     * The nearest mip level for [scale], clamped to the resident [levels].
     *
     * Flooring keeps the base level all the way down to 0.5x and visibly aliases screentones.
     * At 0.6x the half-size level is the closer match: its texels cover 1.2 output pixels rather
     * than the base level's 1.67. Invalid scales conservatively keep the base level.
     */
    fun levelForScale(scale: Float, levels: Int): Int {
        if (levels <= 1 || !scale.isFinite() || scale <= 0f) return 0
        return round(log2(1f / scale)).toInt().coerceIn(0, levels - 1)
    }
}
