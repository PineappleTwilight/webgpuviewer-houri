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
/** Resolve a host budget publication against the low-memory shrink still in force. */
internal fun resolveTileCacheBudget(requested: Long, savedBeforeLowMemory: Long?, current: Long): Long {
    val safeRequested = requested.coerceAtLeast(0L)
    if (savedBeforeLowMemory == null) return safeRequested
    val nominal = if (safeRequested == 0L) {
        savedBeforeLowMemory
    } else {
        savedBeforeLowMemory.coerceAtMost(safeRequested)
    }
    // The saved value is the restoration ceiling, not permission to grow on the next poll. Only
    // restoreMemoryBudget clears it; a genuinely lower request or another low-memory rung can shrink.
    return current.coerceAtMost(nominal)
}

internal object TileCachePolicy {

    private val POWERVRS = listOf("powervr", "img-tec", "imagination", "rogue")

    fun isPowerVr(adapterDescription: String): Boolean {
        val description = adapterDescription.lowercase()
        return POWERVRS.any { description.contains(it) }
    }

    /** The effective cache switch is exactly the host's choice on every adapter. */
    fun isEnabled(requested: Boolean, adapterDescription: String): Boolean = requested
}
