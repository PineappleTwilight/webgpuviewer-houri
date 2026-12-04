package ca.mpreg.webgpuviewer.renderer

/**
 * Adapter recognition and the high-quality tile-cache preference.
 *
 * This is deliberately separate from texture tiling: every large page is still uploaded as a grid
 * of [Mipmap] tiles because the device's texture limit requires it. The cache is the optional,
 * screen-space atlas maintained by [TileRenderer].
 *
 * PowerVR follows the same preference as every other adapter. Upstream Mihon renders correctly on
 * these devices; forcing the atlas off was a fork-only quality regression, not a compatibility
 * requirement. When a user disables the cache, [ImageMipPolicy] keeps the direct path's minification
 * quality instead of reverting to full-resolution bilinear sampling.
 */
internal object TileCachePolicy {

    private val POWERVRS = listOf("powervr", "img-tec", "imagination", "rogue")

    fun isPowerVr(adapterDescription: String): Boolean {
        val description = adapterDescription.lowercase()
        return POWERVRS.any { description.contains(it) }
    }

    /** The effective cache switch is exactly the host's choice on every adapter. */
    fun isEnabled(requested: Boolean, adapterDescription: String): Boolean = requested
}
