package ca.mpreg.webgpuviewer.renderer

import androidx.webgpu.ErrorFilter
import androidx.webgpu.GPUConstantEntry
import kotlinx.coroutines.withContext

/**
 * The WGSL [TileRenderer] resolves a high-quality tile with: in one step through [RenderPage.render],
 * or after tile filters through [TileResize].
 *
 * [code] defines `resolve(src_start, scale, bounds) -> vec4<f32>`: the top-left of one destination
 * pixel's footprint in source texels, its size in texels (under 1 per axis enlarges), and the first
 * (xy) and last (zw) texel it may read, a `vec4<i32>`, to colour as texels are stored: sRGB-encoded,
 * straight alpha, extended-sRGB in an HDR tile. It reads only through the host's
 * `load(texel) -> vec4<f32>`, which gives them so, and only within bounds: past them, it clamps.
 * Which space it filters in is its own choice. Filtering colour without weighting by alpha bleeds
 * transparent texels' colour.
 *
 * Any sampler handles any ratio, so either of [TileRenderer]'s two roles may take it. Networks that
 * change resolution are [ImageFilter]s instead.
 *
 * `//!PARAM` blocks, as an [ImageFilterWgsl]'s, declare its `override`s; [with] sets them.
 * Immutable: a viewer drops its tiles when given a different instance.
 *
 * `//!REACH n` gives [reach], texels it reads past the footprint ([WgslNetwork.DEFAULT_REACH] if
 * absent). Only a filter's output keeps that many past a tile.
 *
 * [name] is for display.
 *
 * @throws IllegalArgumentException if a `//!PARAM` or `//!REACH` is malformed.
 */
class Sampler private constructor(
    val code: String,
    val name: String,
    val params: List<ImageFilterWgsl.Param>,
    val reach: Int,
    private val values: FloatArray,
) {
    constructor(code: String, name: String) : this(code, name, WgslNetwork.sampler(code))

    private constructor(code: String, name: String, header: WgslNetwork.SamplerHeader) : this(
        code, name, header.params, header.reach,
        FloatArray(header.params.size) { header.params[it].default },
    )

    /** Keys the pipelines built from it. */
    internal val key: String = code + values.joinToString("") { "\n//$it" }

    internal fun constants(): Array<GPUConstantEntry> =
        Array(params.size) { GPUConstantEntry(params[it].name, values[it].toDouble()) }

    private fun indexOf(name: String): Int =
        params.indexOfFirst { it.name == name }.also {
            require(it >= 0) { "${this.name}: no //!PARAM $name" }
        }

    operator fun get(name: String): Float = values[indexOf(name)]

    /**
     * A copy with [changes] in place of the current values, each clamped to its param's range; this
     * one if none differ.
     *
     * @throws IllegalArgumentException if there is no such param, or a value is NaN.
     */
    fun with(changes: Map<String, Float>): Sampler {
        val next = values.copyOf()
        for ((param, value) in changes) {
            require(!value.isNaN()) { "$name: $param is NaN" }
            val i = indexOf(param)
            next[i] = params[i].coerce(value)
        }
        return if (next.contentEquals(values)) this else Sampler(code, name, params, reach, next)
    }

    /**
     * Compiles [code] against both hosts, so a shader the device rejects fails here, not on first
     * use. Does nothing without WebGPU.
     *
     * @throws IllegalArgumentException with the device's message.
     */
    suspend fun validate() {
        if (!WebGpuRenderer.isAvailable) return
        val error = withContext(WebGpuRenderer.dispatcher) {
            val device = WebGpuRenderer.device
            device.pushErrorScope(ErrorFilter.Validation)
            val built = try {
                RenderPage.buildResolve(this@Sampler)
                TileResize.buildResolve(this@Sampler)
                null
            } catch (e: Exception) {
                e.message ?: e.toString()
            }
            // Popped before anything suspends: a frame's errors would land in the scope.
            val pop = ErrorScopes.popMessage(device)
            built ?: ErrorScopes.pumpingEvents { pop.await() }
        }
        require(error == null) { error.orEmpty() }
    }

    companion object {
        const val CATMULL_ROM_FILE = "catmull_rom.wgsl"
        const val BOX_FILE = "box_downscale.wgsl"

        private val CATMULL_ROM by lazy { readWgslResource(CATMULL_ROM_FILE) }
        private val BOX by lazy { readWgslResource(BOX_FILE) }

        /** Catmull-Rom, kernel stretched where a pixel covers more than a texel. */
        fun catmullRom() = Sampler(CATMULL_ROM, CATMULL_ROM_FILE)

        /** Area-weighted average of the source pixels each destination pixel covers. */
        fun box() = Sampler(BOX, BOX_FILE)
    }
}
