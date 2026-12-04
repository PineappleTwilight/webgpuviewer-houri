package ca.mpreg.webgpuviewer.filter

import androidx.webgpu.BufferUsage
import androidx.webgpu.GPUBindGroupEntry
import androidx.webgpu.GPUBufferDescriptor
import androidx.webgpu.GPUTextureView
import ca.mpreg.webgpuviewer.renderer.deviceCache
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Shared 16-byte uniform plumbing for the simple scalar fullscreen filters. */
abstract class FilterUniform16 : FilterFullscreen() {
    @Volatile
    private var uniformsDirty = true

    private val uniforms = deviceCache {
        device.createBuffer(
            GPUBufferDescriptor(
                label = label,
                size = FILTER_UNIFORM_BYTES.toLong(),
                usage = BufferUsage.Uniform or BufferUsage.CopyDst,
            )
        )
    }

    private val uniformBytes: ByteBuffer by lazy {
        ByteBuffer.allocateDirect(FILTER_UNIFORM_BYTES).order(ByteOrder.nativeOrder())
    }

    protected abstract fun packUniforms(buffer: ByteBuffer)

    protected fun markUniformsDirty() {
        uniformsDirty = true
    }

    final override fun prepare(srcWidth: Int, srcHeight: Int) {
        if (uniformsDirty || uniforms.willBuild) {
            uniformsDirty = false
            packUniforms(uniformBytes)
            device.queue.writeBuffer(uniforms.get(), 0, uniformBytes)
        }
    }

    final override fun entries(src: GPUTextureView): Array<GPUBindGroupEntry> = arrayOf(
        GPUBindGroupEntry(0, buffer = uniforms.get()),
        GPUBindGroupEntry(1, textureView = src),
    )

    override fun cleanup() {
        rebind()
    }
}
