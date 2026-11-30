package ca.mpreg.webgpuviewer.renderer

import androidx.webgpu.GPUDevice
import androidx.webgpu.GPURenderPipeline

// Sampler pipelines shared across the process by key.
internal object RenderPipelines {
    private const val MAX_IDLE = 16

    private val cache = RefCache<GPURenderPipeline>(
        MAX_IDLE,
        // A lost device's objects crash when called into.
        close = { if (WebGpuRenderer.isAvailable) it.closeWithLayout() else forgetGroupLayout(it) },
        forget = { forgetGroupLayout(it) },
    )

    private var builtOn: GPUDevice? = null

    private fun forgetReplacedDevice() {
        val device = WebGpuRenderer.device
        if (builtOn != null && builtOn !== device) cache.clear()
        builtOn = device
    }

    // Pair with [release].
    @Synchronized
    fun acquire(key: String, build: () -> GPURenderPipeline): RefCache.Entry<GPURenderPipeline> {
        forgetReplacedDevice()
        return cache.acquire(key, build)
    }

    @Synchronized
    fun release(entry: RefCache.Entry<GPURenderPipeline>) {
        // Else a replaced device's entry would be closed, not forgotten.
        if (WebGpuRenderer.isAvailable) forgetReplacedDevice()
        cache.release(entry)
    }
}

/**
 * One user's pipelines for one [Sampler] at a time, held until it changes or [release]. Render
 * thread.
 */
internal class SamplerPipelines(
    private val host: String,
    private val build: (Sampler, format: Int) -> GPURenderPipeline,
) {
    private var sampler: Sampler? = null
    private var builtOn: GPUDevice? = null
    private val held = HashMap<Int, RefCache.Entry<GPURenderPipeline>>(2)

    fun pipeline(sampler: Sampler, format: Int): GPURenderPipeline {
        val device = WebGpuRenderer.device
        if (sampler !== this.sampler || device !== builtOn) {
            release()
            this.sampler = sampler
            builtOn = device
        }
        return held.getOrPut(format) {
            RenderPipelines.acquire("$host $format\n${sampler.key}") { build(sampler, format) }
        }.value
    }

    fun release() {
        held.values.forEach { RenderPipelines.release(it) }
        held.clear()
        sampler = null
        builtOn = null
    }
}
