package ca.mpreg.webgpuviewer.renderer

import android.util.Log
import androidx.webgpu.BufferUsage
import androidx.webgpu.GPUBuffer
import androidx.webgpu.GPUBufferDescriptor
import androidx.webgpu.GPUCommandEncoder
import androidx.webgpu.GPUExtent3D
import androidx.webgpu.GPUOrigin3D
import androidx.webgpu.GPUTexelCopyBufferInfo
import androidx.webgpu.GPUTexelCopyBufferLayout
import androidx.webgpu.GPUTexelCopyTextureInfo
import androidx.webgpu.MapMode
import androidx.webgpu.SurfaceGetCurrentTextureStatus
import androidx.webgpu.TextureAspect
import ca.mpreg.webgpuviewer.viewer.RenderProbe

/**
 * KMK --> Diagnostics and bounded failure policy for upstream [WebGpuRenderer.render].
 *
 * This class does not encode page content and does not change upstream's frame resource ownership.
 * It adds the facts a field report needs (presented frames, swapchain parks and a one-shot texture
 * sample) and turns failed draws/swapchain acquisitions into bounded [FrameResult]s instead of an
 * eternal black screen reported as healthy.
 * KMK <--
 */
internal class WebGpuFrameDiagnostics(private val renderer: WebGpuRenderer) {
    companion object {
        private const val DRAW_FAILURE_GIVE_UP_STREAK = 30
    }

    private var surfaceErrorStreak = 0
    private var drawFailureStreak = 0
    private var surfaceMissingLogged = false

    @Volatile
    var surfaceParkCount = 0
        private set

    @Volatile
    var presentedFrames = 0L
        private set

    val recoveryInProgress: Boolean
        get() = renderer.recovery.swapchainResetScheduled.get()

    fun onSurfaceAttached() {
        surfaceErrorStreak = 0
    }

    fun onSurfaceCreated() {
        surfaceMissingLogged = false
    }

    /** A temporarily absent surface during our own rebuild is Retry; any other absence is an outage. */
    fun noSurfaceResult(): FrameResult {
        if (
            renderer.recovery.surfaceRecreateScheduled.get() ||
            renderer.recovery.swapchainResetScheduled.get()
        ) {
            return FrameResult.Retry
        }
        if (!surfaceMissingLogged) {
            surfaceMissingLogged = true
            Log.w(
                "WebGpuRenderer",
                "no surface: frames cannot present until init()/resize() builds a swapchain",
            )
        }
        return FrameResult.Unavailable
    }

    fun beginEncodedFrame() {
        RenderProbe.beginFrame()
    }

    /**
     * Encode the session's one-shot page-texture readback. PowerVR skips it by policy: on that
     * driver the diagnostic copy itself has lost otherwise healthy devices.
     */
    fun encodeTextureSample(encoder: GPUCommandEncoder): GPUBuffer? {
        val sample = RenderProbe.takeTextureSample() ?: return null
        if (!RenderProbePolicy.textureReadbackAllowed(WebGpuRenderer.adapterDescription)) {
            RenderProbe.noteTextureSample(
                "skipped (powervr: texture copies lose this device)",
                success = true,
            )
            return null
        }
        var buffer: GPUBuffer? = null
        return try {
            buffer = WebGpuRenderer.device.createBuffer(
                GPUBufferDescriptor(
                    usage = BufferUsage.MapRead or BufferUsage.CopyDst,
                    size = 256,
                    label = "page-readback",
                ),
            )
            encoder.copyTextureToBuffer(
                GPUTexelCopyTextureInfo(
                    sample.texture,
                    0,
                    GPUOrigin3D(sample.x, sample.y, 0),
                    TextureAspect.All,
                ),
                GPUTexelCopyBufferInfo(
                    buffer,
                    GPUTexelCopyBufferLayout(0, 256, 1),
                ),
                GPUExtent3D(1, 1, 1),
            )
            buffer
        } catch (e: Throwable) {
            RenderProbe.noteTextureSample("copy failed ${e.message}", success = false)
            buffer?.let(::releaseBuffer)
            null
        }
    }

    /** Null when submit is safe; otherwise the reason this encoded frame must be dropped. */
    fun preSubmitDropReason(): String? = when {
        renderer.surfaceDetached -> "Surface detached mid-frame"
        renderer.platformSurface?.isValid == false -> "Platform surface invalid mid-frame"
        !WebGpuRenderer.isAvailable || WebGpuRenderer.deviceLost -> "Device lost mid-frame"
        else -> null
    }

    /** Device loss and validation both invalidate a submit even when the JNI call returns. */
    fun afterSubmit(errorsBefore: Long): FrameResult? {
        if (WebGpuRenderer.deviceLost || renderer.surfaceDetached) {
            Log.w("WebGpuRenderer", "Device lost during submit; dropping frame")
            return FrameResult.Unavailable
        }
        if (WebGpuRenderer.validationErrors != errorsBefore) {
            Log.e(
                "WebGpuRenderer",
                "dropping frame: ${WebGpuRenderer.validationErrors - errorsBefore} " +
                    "WebGPU validation error(s) last=${WebGpuRenderer.lastUncapturedError.orEmpty()}",
            )
            return onDrawError()
        }
        return null
    }

    fun notePresented() {
        presentedFrames++
        GpuTrace.mark("frame $presentedFrames present")
    }

    /** Resolve and release a readback, or abandon it without native calls once the device is gone. */
    suspend fun resolveTextureSample(buffer: GPUBuffer): FrameResult? {
        var deviceGone = WebGpuRenderer.deviceLost
        try {
            if (deviceGone) {
                Log.w("WebGpuRenderer", "Skipping texture readback: device lost")
                drawFailureStreak++
                return FrameResult.Unavailable
            }
            try {
                // A map's callback runs only while events are processed, and this frame holds the
                // render mutex: without a pump of our own, a driver that needs ProcessEvents parks
                // the mutex forever and no later frame can run. The pump yields between calls, so
                // the suspended map resumes on this thread.
                ErrorScopes.pumpingEvents { buffer.mapAndAwait(MapMode.Read, 0, 4) }
                val bytes = ByteArray(4)
                buffer.getMappedRange(0, 4).get(bytes)
                RenderProbe.noteTextureSample(
                    "rgba=${bytes[0].toInt() and 0xFF},${bytes[1].toInt() and 0xFF}," +
                        "${bytes[2].toInt() and 0xFF},${bytes[3].toInt() and 0xFF}",
                )
            } catch (e: Throwable) {
                RenderProbe.noteTextureSample("map failed ${e.message}", success = false)
                deviceGone = true
                if (DeviceLossSignal.isLostDeviceMessage(e.message)) {
                    Log.w(
                        "WebGpuRenderer",
                        "Device lost detected during texture readback: ${e.message}",
                    )
                    WebGpuRenderer.noteObservedDeviceLoss("texture readback", e.message.orEmpty())
                    drawFailureStreak++
                    return FrameResult.Unavailable
                }
            }
        } finally {
            if (!deviceGone && !WebGpuRenderer.deviceLost) releaseBuffer(buffer, unmap = true)
        }
        return null
    }

    fun releaseTextureSample(buffer: GPUBuffer) {
        if (!WebGpuRenderer.deviceLost) releaseBuffer(buffer)
    }

    private fun releaseBuffer(buffer: GPUBuffer, unmap: Boolean = false) {
        if (unmap) {
            try {
                buffer.unmap()
            } catch (_: Throwable) {
            }
        }
        try {
            buffer.destroy()
        } catch (_: Throwable) {
        }
        try {
            buffer.close()
        } catch (_: Throwable) {
        }
    }

    /** A successful acquisition clears only the swapchain streak, not an unrelated draw failure. */
    fun logSurfaceTextureFailure(status: Int) {
        if (surfaceErrorStreak != 0) return
        Log.w(
            "WebGpuRenderer",
            "No surface texture: ${SurfaceGetCurrentTextureStatus.toString(status)}" +
                (WebGpuRenderer.lastUncapturedError?.let { " last=$it" } ?: ""),
        )
    }

    fun noteSurfaceAcquired() {
        surfaceErrorStreak = 0
    }

    fun noteSurfaceLost() {
        surfaceErrorStreak = 0
    }

    fun noteDrawn() {
        drawFailureStreak = 0
    }

    fun onDrawError(): FrameResult {
        drawFailureStreak++
        if (drawFailureStreak >= DRAW_FAILURE_GIVE_UP_STREAK) {
            Log.e(
                "WebGpuRenderer",
                "draw failure streak $drawFailureStreak frames; parking until the next invalidation",
            )
            drawFailureStreak = 0
            return FrameResult.Unavailable
        }
        return FrameResult.Retry
    }

    /** Apply the pure recovery table; only a later presented frame proves the wedge is gone. */
    fun onSwapchainError(): FrameResult {
        surfaceErrorStreak++
        when (SwapchainRecoveryPolicy.stepFor(surfaceErrorStreak)) {
            SwapchainRecoveryStep.PARK -> {
                Log.e(
                    "WebGpuRenderer",
                    "swapchain error streak $surfaceErrorStreak frames; " +
                        "parking until the surface changes",
                )
                surfaceParkCount++
                surfaceErrorStreak = 0
                return FrameResult.Unavailable
            }

            SwapchainRecoveryStep.RECREATE_SURFACE -> {
                Log.w(
                    "WebGpuRenderer",
                    "swapchain error streak $surfaceErrorStreak frames; recreating the surface",
                )
                renderer.recovery.scheduleSurfaceRecreate()
            }

            SwapchainRecoveryStep.REBUILD_DEVICE -> {
                Log.w(
                    "WebGpuRenderer",
                    "swapchain error streak $surfaceErrorStreak frames; rebuilding the GPU device",
                )
                renderer.recovery.scheduleSwapchainReset(refreshInstance = false)
            }

            SwapchainRecoveryStep.REFRESH_INSTANCE -> {
                Log.w(
                    "WebGpuRenderer",
                    "swapchain error streak $surfaceErrorStreak frames; rebuilding the Dawn instance",
                )
                renderer.recovery.scheduleSwapchainReset(refreshInstance = true)
            }

            SwapchainRecoveryStep.RETRY -> Unit
        }
        return FrameResult.Retry
    }
}
