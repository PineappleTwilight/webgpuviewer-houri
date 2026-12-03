package ca.mpreg.webgpuviewer.renderer

import androidx.webgpu.TextureFormat

/**
 * A GPU object built once per target texture format and kept.
 *
 * A render pipeline bakes its colour target's format, so one cached pipeline serves one format -
 * and an SDR page and an HDR page can be drawn in the same frame. An SDR-only session still
 * builds exactly what it always did.
 *
 // KMK --> Reviewed Hyoukan v60 renderer overlay; see FEATURE_LEDGER.md.
 * **The cache belongs to one device generation.** A pipeline built on a retired device is invalid
 * on its replacement, and using one makes Dawn reject the whole command buffer - the frame presents
 * nothing and, on PowerVR, the submit loses the device again. Checking the generation on access
 * means every `FormatKeyed` in the renderer (page draws, tile blits, transitions, filters,
 * rescalers) rebuilds itself without each owner having to remember a reset hook. The explicit
 * `clear()` calls stay for the paths that run at rebuild time; they are now belt and braces.
 *
 // KMK <--
 * Not thread-safe, and doesn't need to be: every pipeline is built and used on the render thread.
 */
class FormatKeyed<T>(private val build: (format: Int) -> T) {
    private val byFormat = HashMap<Int, T>(2)
    // KMK --> Reviewed Hyoukan v60 renderer overlay; see FEATURE_LEDGER.md.
    private var generation = Long.MIN_VALUE
    // KMK <--

    // KMK --> Reviewed Hyoukan v60 renderer overlay; see FEATURE_LEDGER.md.
    operator fun get(format: Int): T {
        val current = WebGpuRenderer.deviceGeneration
        if (generation != current) {
            // Drop only. The values carry native handles owned by the retired device.
            byFormat.clear()
            generation = current
        }
        return byFormat.getOrPut(format) { build(format) }
    }
    // KMK <--

    /** Every instance built so far, for cleanup. */
    val built: Collection<T> get() = byFormat.values

    fun clear() = byFormat.clear()
}

// KMK --> Reviewed Hyoukan v60 renderer overlay; see FEATURE_LEDGER.md.
/**
 * A single device-bound object that follows [WebGpuRenderer.deviceGeneration]. See
 * [GenerationCache] for why this exists and why the old value is not destroyed.
 */
internal fun <T : Any> deviceCache(build: () -> T): GenerationCache<T> =
    GenerationCache({ WebGpuRenderer.deviceGeneration }, build)
// KMK <--

/** A storage texture's format is shader text, so it is interpolated in, not passed as a value. */
internal fun wgslStorageFormat(format: Int): String = when (format) {
    TextureFormat.RGBA16Float -> "rgba16float"
    TextureFormat.RGBA8Unorm -> "rgba8unorm"
    else -> error("No WGSL storage format for ${TextureFormat.toString(format)}")
}
