package ca.mpreg.webgpuviewer.renderer

import android.os.SystemClock
import android.util.Log
import androidx.webgpu.GPUAdapter
import androidx.webgpu.GPUDevice
import ca.mpreg.webgpuviewer.renderer.WebGpuRenderer.Companion.dispatcher
import ca.mpreg.webgpuviewer.renderer.WebGpuRenderer.Companion.mutex
import ca.mpreg.webgpuviewer.viewer.RenderProbe
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean

/**
 * KMK --> Per-renderer recovery and surface-lifetime services.
 *
 * No frame rendering lives here. [WebGpuRenderer] retains upstream's frame loop and calls this
 * controller at the surface/device boundaries. Device-bound host caches are abandoned through the
 * runtime's listeners before a live device is retired; generation-aware renderer caches invalidate
 * themselves on first use, and [resetDeviceBoundCaches] covers the remaining object caches.
 * KMK <--
 */
internal class WebGpuRecovery(private val renderer: WebGpuRenderer) {
    companion object {
        private const val SURFACE_TEARDOWN_PUMPS = 8
        private const val SURFACE_TEARDOWN_PUMP_MS = 2L
        private const val FRAME_DRAIN_TIMEOUT_MS = 250L
        private const val RECOVERY_STABLE_MS = 15_000L
        private const val RECOVERY_GIVE_UP_ATTEMPTS = 12
    }

    internal val surfaceRecreateScheduled = AtomicBoolean(false)
    internal val swapchainResetScheduled = AtomicBoolean(false)
    private val recoveryRetryScheduled = AtomicBoolean(false)

    private var retiredDevice: GPUDevice? = null
    private var retiredAdapter: GPUAdapter? = null

    @Volatile
    private var recoveryFailures = 0

    @Volatile
    private var recoveryCooldownUntil = 0L

    @Volatile
    private var lastRecoverySuccessAt = 0L

    /**
     * Stop driving a platform surface whose destroy callback is about to return, then give the
     * frame in flight a bounded opportunity to finish its native calls.
     */
    fun detachSurface() {
        renderer.surfaceDetached = true
        if (!shouldDrainSurface(WebGpuRenderer.isOnRenderThread(), mutex.isLocked)) return
        try {
            runBlocking {
                withTimeoutOrNull(FRAME_DRAIN_TIMEOUT_MS) {
                    mutex.withLock { }
                }
            }
        } catch (_: Throwable) {
            // The surface callback must return even if a wedged frame cannot be drained.
        }
    }

    /** Rebuild only the WebGPU surface on the same live device and platform window. */
    fun scheduleSurfaceRecreate() {
        if (!surfaceRecreateScheduled.compareAndSet(false, true)) return
        CoroutineScope(dispatcher).launch {
            try {
                mutex.withLock {
                    if (renderer.surfaceDetached || WebGpuRenderer.deviceLost) return@withLock
                    closeSurface()
                    pumpSurfaceTeardown()
                    renderer.createSurface()
                    Log.i("WebGpuRenderer", "surface recreated after a swapchain error streak")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Log.e("WebGpuRenderer", "surface recreation failed", e)
                scheduleSwapchainReset(refreshInstance = false)
            } finally {
                surfaceRecreateScheduled.set(false)
            }
        }
    }

    /** Escalate past the surface: replace the device, then the Dawn instance on the next rung. */
    fun scheduleSwapchainReset(refreshInstance: Boolean) {
        if (!swapchainResetScheduled.compareAndSet(false, true)) return
        CoroutineScope(dispatcher).launch {
            try {
                val ok = recoverFromDeviceLoss(force = true, freshInstance = refreshInstance)
                if (ok) {
                    // Creation is not presentation. Only a Drawn frame clears the error streak.
                    Log.i(
                        "WebGpuRenderer",
                        if (refreshInstance) {
                            "swapchain recovered after a fresh Dawn instance"
                        } else {
                            "swapchain recovered after a device rebuild"
                        },
                    )
                } else {
                    Log.e(
                        "WebGpuRenderer",
                        if (refreshInstance) {
                            "swapchain still wedged after the fresh-instance rebuild"
                        } else {
                            "swapchain still wedged after a device rebuild"
                        },
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Log.e("WebGpuRenderer", "swapchain reset failed", e)
            } finally {
                swapchainResetScheduled.set(false)
            }
        }
    }

    /**
     * Replace the shared device and this renderer's swapchain. A forced call is the swapchain
     * ladder, not a loss retry, so it ignores the loss cooldown and drops live host caches first.
     */
    suspend fun recoverFromDeviceLoss(
        force: Boolean = false,
        freshInstance: Boolean = false,
    ): Boolean {
        val now = SystemClock.uptimeMillis()
        if (!force && now < recoveryCooldownUntil) {
            Log.i(
                "WebGpuRenderer",
                "recovery deferred ${(recoveryCooldownUntil - now) / 1000.0}s " +
                    "(consecutive failures: $recoveryFailures)",
            )
            return false
        }
        if (force && renderer.surfaceDetached) return true
        if (WebGpuRenderer.isAvailable) {
            WebGpuDeviceRuntime.notifyBeforeDeviceRebuild()
        }
        return try {
            withContext(dispatcher) {
                mutex.withLock {
                    destroyRetired()
                    val deadDevice = WebGpuRenderer.deviceOrNull()
                    val deadAdapter = WebGpuRenderer.adapterOrNull()
                    val backendBefore = WebGpuDeviceRuntime.activeBackend

                    // Dawn may defer vkDestroySurfaceKHR. Disconnect the old window before a new
                    // surface is created or the replacement can fail NATIVE_WINDOW_IN_USE.
                    closeSurface()
                    pumpSurfaceTeardown()

                    if (!recreateDeviceLocked(force = force, freshInstance = freshInstance)) {
                        noteRecoveryFailure()
                        return@withLock false
                    }
                    // A fresh instance was already reset before device creation; reset here only
                    // when an ordinary rebuild actually changed the backend's capability answer.
                    if (WebGpuDeviceRuntime.activeBackend != backendBefore && !freshInstance) {
                        Hdr.resetSurfaceSupportForBackendChange()
                        Log.i("WebGpuRenderer", "surface formats reset after device/instance rebuild")
                    }
                    deadDevice?.handle?.let(WebGpuDeviceRuntime::rememberRetiredHandle)
                    retiredDevice = deadDevice
                    retiredAdapter = deadAdapter
                    RenderProbe.discardTextureSample()
                    try {
                        renderer.filters.cleanup()
                    } catch (e: Throwable) {
                        Log.w("WebGpuRenderer", "filter cleanup during recovery failed", e)
                    }
                    val platform = renderer.platformSurface
                    if (platform == null || !platform.isValid || renderer.surfaceDetached) {
                        renderer.platformSurface = null
                        Log.w(
                            "WebGpuRenderer",
                            "recovery has no live platform surface; next init() rebuilds it",
                        )
                        noteRecoverySuccess()
                        return@withLock true
                    }
                    renderer.createSurface()
                    if (WebGpuRenderer.deviceLost) {
                        noteRecoveryFailure()
                        return@withLock false
                    }
                    if (renderer.surface == null) {
                        Log.e(
                            "WebGpuRenderer",
                            "recovery produced no surface at ${renderer.width}x${renderer.height}; " +
                                "the swapchain cannot present until init()/resize() rebuilds it",
                        )
                        noteRecoveryFailure()
                        return@withLock false
                    }
                    noteRecoverySuccess()
                    true
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Log.e("WebGpuRenderer", "recoverFromDeviceLoss failed", e)
            noteRecoveryFailure()
            false
        }
    }

    /** Device-only retry used by the viewer registry when no device is available. */
    suspend fun reinit(): Boolean {
        if (WebGpuRenderer.isAvailable) return true
        return try {
            withContext(dispatcher) {
                mutex.withLock { recreateDeviceLocked() }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Log.e("WebGpuRenderer", "reinit failed", e)
            false
        }
    }

    fun requestReinit() {
        try {
            runBlocking(dispatcher) { reinit() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Log.w("WebGpuRenderer", "requestReinit dispatch failed", e)
        }
    }

    /** Must hold [mutex]. The caller has already closed this renderer's surface when recovering. */
    private suspend fun recreateDeviceLocked(
        force: Boolean = false,
        freshInstance: Boolean = false,
    ): Boolean {
        if (WebGpuRenderer.isAvailable && !force) return true
        return try {
            if (freshInstance) {
                Log.i(
                    "WebGpuRenderer",
                    "recreating the Dawn instance (previous one left for process exit)",
                )
                // Do not close an instance that retired wrappers may still name.
                WebGpuRenderer.instance = WebGpuDeviceRuntime.createInstanceWithLibrary()
                Hdr.resetSurfaceSupportForBackendChange()
            }
            // An adapter is consumed by its first successful requestDevice, so always re-request.
            WebGpuRenderer.adapter = WebGpuDeviceRuntime.requestAdapter()
            WebGpuRenderer.device = WebGpuDeviceRuntime.requestDevice()
            WebGpuDeviceRuntime.checkImmediateSupport(WebGpuRenderer.device)
            WebGpuDeviceRuntime.noteDeviceReady(WebGpuRenderer.device, rebuilt = true)
            resetDeviceBoundCaches()
            Log.i(
                "WebGpuRenderer",
                "recreated the device (generation ${WebGpuRenderer.deviceGeneration}, " +
                    "maxTextureDimension2D=${WebGpuRenderer.maxTextureDimension2D}, " +
                    "adapter ${WebGpuRenderer.adapterDescription})",
            )
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Log.e("WebGpuRenderer", "recreateDevice requestDevice failed", e)
            WebGpuRenderer.initError = e
            false
        }
    }

    /** Close only this renderer's surface/window. The caller decides whether native calls are safe. */
    private fun closeSurface() {
        val previous = renderer.surface
        renderer.surface = null
        renderer.configuredFormat = 0
        closeSurfaceForRecovery(WebGpuRenderer.deviceLost) {
            previous?.close()
        }
        if (renderer.window != 0L) {
            NativeWindow.release(renderer.window)
            renderer.window = 0L
        }
    }

    internal suspend fun pumpSurfaceTeardown() {
        repeat(SURFACE_TEARDOWN_PUMPS) {
            WebGpuRenderer.instance.processEvents()
            delay(SURFACE_TEARDOWN_PUMP_MS)
        }
    }

    /**
     * Destroy the previous recovery's device, never close its Java wrapper. Dawn can still dispatch
     * a queued callback through that wrapper; closing it deletes the global JNI reference.
     */
    private fun destroyRetired() {
        retiredDevice?.let { device ->
            WebGpuDeviceRuntime.rememberRetiredHandle(device.handle)
            try {
                device.destroy()
            } catch (_: Throwable) {
            }
        }
        retiredDevice = null
        retiredAdapter?.let { adapter ->
            try {
                adapter.close()
            } catch (_: Throwable) {
            }
        }
        retiredAdapter = null
    }

    private fun recoveryBackoffMs(failures: Int): Long =
        if (failures <= 3) 300L * failures else minOf(1_500L shl (failures - 4), 30_000L)

    private fun noteRecoveryFailure() {
        recoveryFailures++
        val backoff = recoveryBackoffMs(recoveryFailures)
        recoveryCooldownUntil = SystemClock.uptimeMillis() + backoff
        Log.w(
            "WebGpuRenderer",
            "recovery failed (consecutive: $recoveryFailures, next attempt in ${backoff}ms)",
        )
        if (recoveryFailures < RECOVERY_GIVE_UP_ATTEMPTS) {
            scheduleRecoveryRetry(backoff)
        } else if (recoveryFailures == RECOVERY_GIVE_UP_ATTEMPTS) {
            Log.e(
                "WebGpuRenderer",
                "recovery gave up after $recoveryFailures consecutive failures; " +
                    "a later device-loss event restarts the ladder",
            )
        }
    }

    private fun noteRecoverySuccess() {
        val now = SystemClock.uptimeMillis()
        if (now - lastRecoverySuccessAt >= RECOVERY_STABLE_MS) recoveryFailures = 0
        lastRecoverySuccessAt = now
        WebGpuDeviceRuntime.notifyDeviceRecovered()
    }

    private fun scheduleRecoveryRetry(delayMs: Long) {
        if (!recoveryRetryScheduled.compareAndSet(false, true)) return
        CoroutineScope(dispatcher).launch {
            try {
                delay(delayMs)
                if (WebGpuRenderer.deviceLost || WebGpuRenderer.initError != null) {
                    recoverFromDeviceLoss()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
            } finally {
                recoveryRetryScheduled.set(false)
            }
        }
    }
}
