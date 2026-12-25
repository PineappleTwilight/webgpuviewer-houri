package ca.mpreg.webgpuviewer.renderer

import android.annotation.SuppressLint
import android.util.Log
import android.view.Surface
import androidx.webgpu.BackendType
import androidx.webgpu.DeviceLostCallback
import androidx.webgpu.FeatureLevel
import androidx.webgpu.FeatureName
import androidx.webgpu.GPU.createInstance
import androidx.webgpu.GPUAdapter
import androidx.webgpu.GPUDevice
import androidx.webgpu.GPUDeviceDescriptor
import androidx.webgpu.GPUInstance
import androidx.webgpu.GPUInstanceDescriptor
import androidx.webgpu.GPULimits
import androidx.webgpu.GPURequestAdapterOptions
import androidx.webgpu.UncapturedErrorCallback
import androidx.webgpu.WGSLLanguageFeatureName
import androidx.webgpu.helper.Util.windowFromSurface
import androidx.webgpu.helper.initLibrary
import ca.mpreg.webgpuviewer.renderer.WebGpuRenderer.Companion.DeviceLostListener
import ca.mpreg.webgpuviewer.renderer.WebGpuRenderer.Companion.DeviceRebuildListener
import ca.mpreg.webgpuviewer.renderer.WebGpuRenderer.Companion.DeviceRecoveredListener
import kotlinx.coroutines.CancellationException
import java.io.File
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executor

/**
 * KMK --> Process-wide device services layered over upstream [WebGpuRenderer].
 *
 * Upstream owns the renderer's frame and surface lifecycle. This file owns only the host features
 * that lifecycle did not have: adapter diagnostics, canonical device creation, loss/recovery
 * listeners, native-library fallbacks and device-generation bookkeeping. Keeping those here makes
 * an upstream renderer update a small hook merge instead of a replacement of its frame loop.
 * KMK <--
 */
internal object WebGpuDeviceRuntime {
    const val IMMEDIATE_BYTES = 64

    private const val WEBGPU_NATIVE_LIBRARY = "webgpu_c_bundled"
    private const val MAX_RETIRED_DEVICE_HANDLES = 16

    @Volatile
    var adapterDescription: String = "unknown"
        private set

    @Volatile
    var tileCacheRequested: Boolean = true
        private set

    val tileCacheUsable: Boolean
        get() = TileCachePolicy.isEnabled(tileCacheRequested, adapterDescription)

    val tileCacheOffReason: String
        get() = if (tileCacheUsable) "" else "preference"

    @Volatile
    var activeBackend: Int = BackendType.Undefined
        private set

    val activeBackendName: String
        get() = BackendType.toString(activeBackend)

    /** Compatibility mode; CoreFeaturesAndLimits is requested additionally off PowerVR. */
    val deviceModeSummary: String
        get() = if (WebGpuRenderer.srgbViews) "compat+core" else "compat"

    @Volatile
    var deviceGeneration = 0L
        private set

    @Volatile
    var validationErrors = 0L
        private set

    @Volatile
    var lastUncapturedError: String? = null
        private set

    private val deviceRebuildListeners = CopyOnWriteArrayList<DeviceRebuildListener>()
    private val deviceLostListeners = CopyOnWriteArrayList<DeviceLostListener>()
    private val deviceRecoveredListeners = CopyOnWriteArrayList<DeviceRecoveredListener>()

    private val retiredDeviceHandleSet: MutableSet<Long> =
        Collections.newSetFromMap(ConcurrentHashMap<Long, Boolean>())

    fun requestTileCache(enabled: Boolean) {
        tileCacheRequested = enabled
    }

    fun addDeviceRebuildListener(listener: DeviceRebuildListener) {
        deviceRebuildListeners.addIfAbsent(listener)
    }

    fun removeDeviceRebuildListener(listener: DeviceRebuildListener) {
        deviceRebuildListeners.remove(listener)
    }

    fun addDeviceLostListener(listener: DeviceLostListener) {
        deviceLostListeners.addIfAbsent(listener)
    }

    fun removeDeviceLostListener(listener: DeviceLostListener) {
        deviceLostListeners.remove(listener)
    }

    fun addDeviceRecoveredListener(listener: DeviceRecoveredListener) {
        deviceRecoveredListeners.addIfAbsent(listener)
    }

    fun removeDeviceRecoveredListener(listener: DeviceRecoveredListener) {
        deviceRecoveredListeners.remove(listener)
    }

    suspend fun notifyBeforeDeviceRebuild() {
        for (listener in deviceRebuildListeners) {
            try {
                listener.onBeforeDeviceRebuild()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Log.w("WebGpuRenderer", "device-rebuild listener failed", e)
            }
        }
    }

    fun notifyDeviceRecovered() {
        for (listener in deviceRecoveredListeners) {
            try {
                listener.onDeviceRecovered()
            } catch (e: Throwable) {
                Log.w("WebGpuRenderer", "device-recovered listener failed", e)
            }
        }
    }

    private fun notifyDeviceLost(reason: Int, message: String) {
        for (listener in deviceLostListeners) {
            try {
                listener.onDeviceLost(reason, message)
            } catch (e: Throwable) {
                Log.w("WebGpuRenderer", "device-lost listener failed", e)
            }
        }
    }

    fun rememberRetiredHandle(handle: Long) {
        if (retiredDeviceHandleSet.size >= MAX_RETIRED_DEVICE_HANDLES) {
            retiredDeviceHandleSet.clear()
        }
        retiredDeviceHandleSet.add(handle)
    }

    private fun retiredHandles(): Set<Long> = retiredDeviceHandleSet

    private fun hex(handle: Long): String = "0x" + java.lang.Long.toHexString(handle)

    private fun describeAdapter(adapter: GPUAdapter): String = runCatching {
        val info = adapter.getInfo()
        "vendor=${info.vendor} arch=${info.architecture} device=${info.device} " +
            "desc=${info.description} backend=${BackendType.toString(info.backendType)}"
    }.getOrElse { "info unavailable: ${it::class.simpleName}" }

    /** Request upstream's Compatibility adapter and retain its diagnostics for fork policies. */
    suspend fun requestAdapter(): GPUAdapter {
        val candidate = WebGpuRenderer.instance.requestAdapter(
            GPURequestAdapterOptions(featureLevel = FeatureLevel.Compatibility)
        )
        activeBackend = runCatching { candidate.getInfo().backendType }
            .getOrDefault(BackendType.Undefined)
        adapterDescription = describeAdapter(candidate)
        return candidate
    }

    /** Imagination's vendor id. */
    private const val POWERVR_VENDOR = 0x1010

    /**
     * TimestampQuery when offered, and CoreFeaturesAndLimits off PowerVR so an 8-bit texture can be
     * read through an sRGB view; see [WebGpuRenderer.srgbViews].
     */
    private fun requiredFeaturesFor(adapter: GPUAdapter): IntArray {
        val info = runCatching { adapter.getInfo() }.getOrNull()
        return listOfNotNull(
            FeatureName.TimestampQuery.takeIf { adapter.hasFeature(it) },
            FeatureName.CoreFeaturesAndLimits.takeIf {
                info != null && info.vendorID != POWERVR_VENDOR && adapter.hasFeature(it)
            },
        ).toIntArray()
    }

    /** What the system has free and this process uses, as drivers report other failures as out-of-memory too. */
    private fun memory(): String = try {
        val free = File("/proc/meminfo").readLines().first { it.startsWith("MemAvailable") }
        val used = File("/proc/self/status").readLines().filter {
            it.startsWith("VmSize") || it.startsWith("VmRSS")
        }
        (used + free).joinToString { it.replace(Regex("\\s+"), " ") }
    } catch (_: Throwable) {
        "memory unknown"
    }

    private fun deviceDescriptor() = GPUDeviceDescriptor(
        deviceLostCallback = DeviceLostCallback { lost, reason, message ->
            // Compare native handles, not Java wrapper identity. A mismatch alone is not stale:
            // only a handle this process retired, a teardown, or a non-fault reason may be dropped.
            val currentHandle = WebGpuRenderer.deviceOrNull()?.handle
            val handle = lost.handle
            val stale = DeviceLossSignal.isStaleDeviceLossCallback(
                callbackHandle = handle,
                currentHandle = currentHandle,
                retiredHandles = retiredHandles(),
                reason = reason,
            )
            if (stale) {
                Log.w(
                    "WebGpuRenderer",
                    "stale device-lost callback for a retired device " +
                        "(callback=${hex(handle)} " +
                        "current=${currentHandle?.let { hex(it) } ?: "none"} " +
                        "reason=$reason: $message)",
                )
                return@DeviceLostCallback
            }
            if (currentHandle != null && handle != currentHandle) {
                Log.w(
                    "WebGpuRenderer",
                    "device-lost callback names ${hex(handle)}, not the live " +
                        "${hex(currentHandle)}; accepting it as this session's loss " +
                        "(nothing retired that device) - reason=$reason: $message",
                )
            }
            recordLostDevice(reason, message, "driver callback device=${hex(handle)}")
        },
        deviceLostCallbackExecutor = Executor(Runnable::run),
        uncapturedErrorCallback = UncapturedErrorCallback { _, type, message ->
            validationErrors++
            lastUncapturedError = "type=$type: $message"
            GpuTrace.mark("uncaptured type=$type: ${message.take(200)}")
            Log.e("WebGpuRenderer", "Uncaptured WebGPU error type=$type: $message")
        },
        uncapturedErrorCallbackExecutor = Executor(Runnable::run),
        requiredFeatures = @SuppressLint("WrongConstant") requiredFeaturesFor(WebGpuRenderer.adapter),
        requiredLimits = GPULimits(
            maxTextureDimension2D = WebGpuRenderer.adapter.getLimits().maxTextureDimension2D,
            maxImmediateSize = WebGpuRenderer.adapter.getLimits().maxImmediateSize,
        ),
    )

    /** Canonical v60 device request, shared by initial creation and every recovery. */
    suspend fun requestDevice(): GPUDevice = WebGpuRenderer.adapter.requestDevice(deviceDescriptor())

    /** Upstream v60's gate, applied at initial creation and after every adapter rebuild. */
    fun checkImmediateSupport(device: GPUDevice) {
        val limits = device.getLimits()
        check(
            limits.maxImmediateSize >= IMMEDIATE_BYTES &&
                WebGpuRenderer.instance.hasWGSLLanguageFeature(
                    WGSLLanguageFeatureName.ImmediateAddressSpace,
                ),
        ) { "no $IMMEDIATE_BYTES bytes of immediates (${limits.maxImmediateSize})" }
    }

    /** Record the facts of a newly installed device. The caller holds the render mutex on rebuild. */
    fun noteDeviceReady(device: GPUDevice, rebuilt: Boolean) {
        WebGpuRenderer.deviceLost = false
        WebGpuRenderer.initError = null
        WebGpuRenderer.maxTextureDimension2D = device.getLimits().maxTextureDimension2D
        WebGpuRenderer.srgbViews = device.hasFeature(FeatureName.CoreFeaturesAndLimits)
        if (rebuilt) deviceGeneration++
        GpuTrace.mark(
            "device gen=$deviceGeneration mode=$deviceModeSummary " +
                "maxTex2D=${WebGpuRenderer.maxTextureDimension2D}",
        )
    }

    /** One notification per dead device, whether the callback or a native answer saw it first. */
    fun recordLostDevice(reason: Int, message: String, source: String) {
        if (WebGpuRenderer.deviceLost) return
        WebGpuRenderer.deviceLostDetail = " (reason=$reason: $message" +
            (lastUncapturedError?.let { "; last error: $it" } ?: "") +
            "; $adapterDescription; ${memory()})"
        WebGpuRenderer.deviceLost = true
        GpuTrace.mark("LOSS $source reason=$reason")
        Log.e("WebGpuRenderer", "WebGPU device lost from $source reason=$reason: $message")
        Log.e("WebGpuRenderer", "GPU trace:\n${GpuTrace.recentEvents()}")
        if (TileCachePolicy.isPowerVr(adapterDescription)) {
            Log.i(
                "WebGpuRenderer",
                "PowerVR device fault; recovery uses canonical Compatibility mode",
            )
        }
        WebGpuRenderer.onDeviceLost?.invoke()
        notifyDeviceLost(reason, message)
    }

    /** Promote a native "device is lost" answer into the same recovery signal as the callback. */
    fun noteObservedDeviceLoss(source: String, message: String): Boolean {
        if (!WebGpuRenderer.isAvailable) return false
        if (WebGpuRenderer.hasInstance()) {
            runCatching { WebGpuRenderer.instance.processEvents() }
        }
        if (WebGpuRenderer.deviceLost) return false
        recordLostDevice(WebGpuRenderer.LOSS_REASON_OBSERVED, message, source)
        return true
    }

    /** Load Dawn before its first JNI call, including minified-consumer fallbacks. */
    fun safeInitLibrary() {
        try {
            System.loadLibrary(WEBGPU_NATIVE_LIBRARY)
            return
        } catch (e: Throwable) {
            Log.w("WebGpuRenderer", "Direct load of $WEBGPU_NATIVE_LIBRARY failed, trying helper", e)
        }
        try {
            initLibrary()
            return
        } catch (e: Throwable) {
            Log.w("WebGpuRenderer", "Util.initLibrary failed, trying WebGpuUtils fallback", e)
        }
        try {
            val cls = Class.forName("androidx.webgpu.helper.WebGpuUtils")
            val method = cls.getMethod("initLibrary")
            method.invoke(null)
        } catch (e: Throwable) {
            Log.e("WebGpuRenderer", "Fallback WebGpuUtils.initLibrary also failed", e)
            throw e
        }
    }

    fun createInstanceWithLibrary(): GPUInstance = try {
        createInstance(GPUInstanceDescriptor())
    } catch (e: UnsatisfiedLinkError) {
        Log.w(
            "WebGpuRenderer",
            "GPU.createInstance had no native implementation; loading " +
                "$WEBGPU_NATIVE_LIBRARY and retrying",
            e,
        )
        System.loadLibrary(WEBGPU_NATIVE_LIBRARY)
        createInstance(GPUInstanceDescriptor())
    }

    fun safeWindowFromSurface(surface: Surface): Long {
        try {
            return windowFromSurface(surface)
        } catch (e: Throwable) {
            Log.w("WebGpuRenderer", "Util.windowFromSurface failed, trying WebGpuUtils", e)
            try {
                val cls = Class.forName("androidx.webgpu.helper.WebGpuUtils")
                val method = cls.getMethod("windowFromSurface", Surface::class.java)
                return method.invoke(null, surface) as Long
            } catch (e2: Throwable) {
                Log.e("WebGpuRenderer", "Fallback windowFromSurface also failed", e2)
                throw e2
            }
        }
    }
}
