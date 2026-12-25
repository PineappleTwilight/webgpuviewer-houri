package ca.mpreg.webgpuviewer.renderer

import android.util.Log
import android.view.Surface
import androidx.webgpu.GPUAdapter
import androidx.webgpu.GPUCommandEncoder
import androidx.webgpu.GPUDevice
import androidx.webgpu.GPUInstance
import androidx.webgpu.GPUSurface
import androidx.webgpu.GPUSurfaceConfiguration
import androidx.webgpu.GPUSurfaceDescriptor
import androidx.webgpu.GPUSurfaceSourceAndroidNativeWindow
import androidx.webgpu.GPUTexture
import androidx.webgpu.SurfaceGetCurrentTextureStatus
import androidx.webgpu.TextureUsage
import ca.mpreg.webgpuviewer.filter.FullscreenFilterChain
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.Executors

enum class FrameResult {
    Drawn,
    Retry,
    Unavailable,
}

class WebGpuRenderer {
    companion object {
        const val MIN_SURFACE_DIMENSION = 8

        const val MAX_SURFACE_DIMENSION = 8192

        lateinit var instance: GPUInstance
        lateinit var adapter: GPUAdapter
        lateinit var device: GPUDevice

        /**
         * The device's real texture size ceiling - requested at creation, since Compatibility mode
         * otherwise caps it at 4096 whatever the hardware can do.
         */
        var maxTextureDimension2D = 4096
            // KMK --> Reviewed Hyoukan v60 renderer overlay; see FEATURE_LEDGER.md.
            internal set
            // KMK <--

        /**
         * Whether an 8-bit texture can be read through an sRGB view, so the sampler blends in linear light.
         * Not in Compatibility mode, which is all some devices have, nor on PowerVR, whose driver may lose
         * the device over textures made for it, as it does over some copies - see [Mipmap].
         */
        internal var srgbViews = false
            internal set

        /** What every draw's immediates fit in; several use all of it. */
        // KMK --> Reviewed Hyoukan v60 renderer overlay; see FEATURE_LEDGER.md.
        internal val mutex = Mutex()
        // KMK <--

        var offsetX: Float = 0f
        var offsetY: Float = 0f

        /** Set if [init]'s adapter/device request throws, so a callsite can fail soft instead. */
        @Volatile
        var initError: Throwable? = null
            // KMK --> Reviewed Hyoukan v60 renderer overlay; see FEATURE_LEDGER.md.
            internal set
            // KMK <--

        @Volatile
        // KMK --> Reviewed Hyoukan v60 renderer overlay; see FEATURE_LEDGER.md.
        internal var deviceLost = false
        // KMK <--

        /**
         * Why the device was lost, plus the last uncaptured error before it. Carried in every
         * later "device lost" message, since the log line from the loss itself is easily pruned.
         */
        @Volatile
        // KMK --> Reviewed Hyoukan v60 renderer overlay; see FEATURE_LEDGER.md.
        internal var deviceLostDetail = ""
        // KMK <--

        // KMK --> Reviewed Hyoukan v60 renderer overlay; see FEATURE_LEDGER.md.
        internal val lastUncapturedError: String?
            get() = WebGpuDeviceRuntime.lastUncapturedError
        // KMK <--

        // KMK --> Reviewed Hyoukan v60 renderer overlay; see FEATURE_LEDGER.md.
        /** Upstream's one-shot loss hook; [DeviceLostListener] is the recoverable host channel. */
        // KMK <--
        @Volatile
        var onDeviceLost: (() -> Unit)? = null

        val isAvailable: Boolean
            get() = initError == null && !deviceLost &&
                // KMK --> Reviewed Hyoukan v60 renderer overlay; see FEATURE_LEDGER.md.
                ::instance.isInitialized && ::adapter.isInitialized && ::device.isInitialized
                // KMK <--

        val unavailableReason: String?
            get() = when {
                initError != null -> "WebGPU failed to initialize: ${initError?.message}"
                deviceLost -> "WebGPU device lost$deviceLostDetail"
                !::instance.isInitialized || !::adapter.isInitialized ||
                    // KMK --> Reviewed Hyoukan v60 renderer overlay; see FEATURE_LEDGER.md.
                    !::device.isInitialized -> "WebGPU never initialized"
                    // KMK <--
                else -> null
            }

        fun requireAvailable() {
            check(isAvailable) {
                "WebGPU not available" + (initError?.let { ": ${it.message}" }
                    ?: if (deviceLost) ": device lost$deviceLostDetail" else "")
            }
        }

        val dispatcher = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "WebGPU-Render-Thread")
        }.asCoroutineDispatcher()

        /** The display's shortest frame, which work sharing the render thread is cut to fit. Set by the viewers. */
        @Volatile
        internal var frameNanos = 1e9 / 60

        // Frame time profiling
        var profilingEnabled = false

        /** Guards every field below - written on the render thread, read from wherever polls them. */
        private val profilingLock = Any()
        private var frameCount = 0L
        private var totalFrameTimeNs = 0L
        private var minFrameTimeNs = Long.MAX_VALUE
        private var maxFrameTimeNs = 0L
        private var lastFrameTimeNs = 0L
        private val recentFrameTimes = LongArray(60)
        private var recentFrameIndex = 0

        val lastFrameTimeMs: Float get() = synchronized(profilingLock) { lastFrameTimeNs / 1_000_000f }
        val avgFrameTimeMs: Float
            get() = synchronized(profilingLock) {
                if (frameCount > 0) totalFrameTimeNs / frameCount / 1_000_000f else 0f
            }
        val minFrameTimeMs: Float
            get() = synchronized(profilingLock) {
                if (minFrameTimeNs == Long.MAX_VALUE) 0f else minFrameTimeNs / 1_000_000f
            }
        val maxFrameTimeMs: Float get() = synchronized(profilingLock) { maxFrameTimeNs / 1_000_000f }
        val recentAvgFrameTimeMs: Float
            get() = synchronized(profilingLock) {
                val count = minOf(frameCount.toInt(), 60)
                if (count == 0) return@synchronized 0f
                var sum = 0L
                for (i in 0 until count) {
                    sum += recentFrameTimes[i]
                }
                sum.toFloat() / count / 1_000_000f
            }
        val estimatedFps: Float
            get() = synchronized(profilingLock) {
                if (lastFrameTimeNs > 0) 1_000_000_000f / lastFrameTimeNs else 0f
            }

        fun resetProfiling() = synchronized(profilingLock) {
            frameCount = 0
            totalFrameTimeNs = 0
            minFrameTimeNs = Long.MAX_VALUE
            maxFrameTimeNs = 0
            lastFrameTimeNs = 0
            recentFrameIndex = 0
            recentFrameTimes.fill(0)
        }

        internal fun recordFrameTime(timeNs: Long) {
            if (!profilingEnabled) return
            synchronized(profilingLock) {
                frameCount++
                totalFrameTimeNs += timeNs
                lastFrameTimeNs = timeNs
                if (timeNs < minFrameTimeNs) minFrameTimeNs = timeNs
                if (timeNs > maxFrameTimeNs) maxFrameTimeNs = timeNs
                recentFrameTimes[recentFrameIndex] = timeNs
                recentFrameIndex = (recentFrameIndex + 1) % 60
            }
        }

        // KMK --> Public host API backed by the device/recovery extension files. The upstream
        // fields and initialization above remain the single owner of the actual GPU handles.
        val adapterDescription: String get() = WebGpuDeviceRuntime.adapterDescription
        val tileCacheRequested: Boolean get() = WebGpuDeviceRuntime.tileCacheRequested
        val tileCacheUsable: Boolean get() = WebGpuDeviceRuntime.tileCacheUsable
        val tileCacheOffReason: String get() = WebGpuDeviceRuntime.tileCacheOffReason
        val activeBackendName: String get() = WebGpuDeviceRuntime.activeBackendName
        val deviceModeSummary: String get() = WebGpuDeviceRuntime.deviceModeSummary
        val deviceGeneration: Long get() = WebGpuDeviceRuntime.deviceGeneration
        val validationErrors: Long get() = WebGpuDeviceRuntime.validationErrors

        const val LOSS_REASON_OBSERVED: Int = DeviceLossSignal.REASON_OBSERVED

        fun interface DeviceRebuildListener {
            suspend fun onBeforeDeviceRebuild()
        }

        fun interface DeviceLostListener {
            fun onDeviceLost(reason: Int, message: String)
        }

        fun interface DeviceRecoveredListener {
            fun onDeviceRecovered()
        }

        @JvmStatic
        fun requestTileCache(enabled: Boolean) = WebGpuDeviceRuntime.requestTileCache(enabled)

        @JvmStatic
        fun addDeviceRebuildListener(listener: DeviceRebuildListener) =
            WebGpuDeviceRuntime.addDeviceRebuildListener(listener)

        @JvmStatic
        fun removeDeviceRebuildListener(listener: DeviceRebuildListener) =
            WebGpuDeviceRuntime.removeDeviceRebuildListener(listener)

        fun addDeviceLostListener(listener: DeviceLostListener) =
            WebGpuDeviceRuntime.addDeviceLostListener(listener)

        fun removeDeviceLostListener(listener: DeviceLostListener) =
            WebGpuDeviceRuntime.removeDeviceLostListener(listener)

        fun addDeviceRecoveredListener(listener: DeviceRecoveredListener) =
            WebGpuDeviceRuntime.addDeviceRecoveredListener(listener)

        fun removeDeviceRecoveredListener(listener: DeviceRecoveredListener) =
            WebGpuDeviceRuntime.removeDeviceRecoveredListener(listener)

        fun noteObservedDeviceLoss(source: String, message: String): Boolean =
            WebGpuDeviceRuntime.noteObservedDeviceLoss(source, message)

        fun surfaceDimensionCap(): Int = minOf(MAX_SURFACE_DIMENSION, maxTextureDimension2D)

        fun isOnRenderThread(): Boolean = Thread.currentThread().name == "WebGPU-Render-Thread"

        fun deviceOrNull(): GPUDevice? = if (::device.isInitialized) device else null

        fun adapterOrNull(): GPUAdapter? = if (::adapter.isInitialized) adapter else null

        internal fun hasInstance(): Boolean = ::instance.isInitialized
        // KMK <--

        init {
            runBlocking {
                try {
                    // KMK --> Native-loading and diagnostics are extensions; initial and recovered
                    // devices use v60's canonical Compatibility-only creation and immediate gate.
                    WebGpuDeviceRuntime.safeInitLibrary()
                    instance = WebGpuDeviceRuntime.createInstanceWithLibrary()
                    adapter = WebGpuDeviceRuntime.requestAdapter()
                    val adapterLimits = adapter.getLimits()
                    device = WebGpuDeviceRuntime.requestDevice()
                    WebGpuDeviceRuntime.checkImmediateSupport(device)
                    WebGpuDeviceRuntime.noteDeviceReady(device, rebuilt = false)
                    // KMK <--
                    Log.i(
                        "WebGpuRenderer",
                        // KMK --> Reviewed Hyoukan v60 renderer overlay; see FEATURE_LEDGER.md.
                        "adapter=$adapterDescription; maxTextureDimension2D " +
                            "adapter=${adapterLimits.maxTextureDimension2D} " +
                            "device=$maxTextureDimension2D",
                        // KMK <--
                    )
                } catch (e: Throwable) {
                    // Fails soft via initError - a driver init failure shouldn't poison the whole class.
                    Log.e("WebGpuRenderer", "Failed to initialize WebGPU", e)
                    initError = e
                }
            }
        }

        @JvmStatic
        suspend fun <R> withContext(block: suspend CoroutineScope.(GPUDevice) -> R): R {
            requireAvailable()
            return withContext(dispatcher) {
                mutex.withLock {
                    block(this, device)
                }
            }
        }

        /**
         * Run [block] on the GPU thread *without* taking the render mutex.
         *
         * For long resource work that yields as it goes. [withContext] would defeat that: a
         * [render] call woken by the yield would just block on the mutex and hand the thread
         * straight back, so the work would still run to completion before the next frame. Without
         * the mutex the yield actually lets a frame through.
         *
         * Only safe for work that either owns its resources outright (an image still being built
         * and not yet reachable from a page) or that cannot be observed mid-flight. Anything that
         * has to appear atomically to the renderer belongs in [withContext].
         */
        @JvmStatic
        suspend fun <R> onDispatcher(block: suspend CoroutineScope.(GPUDevice) -> R): R {
            requireAvailable()
            return withContext(dispatcher) {
                block(this, device)
            }
        }
    }

    @Volatile
    // KMK --> Reviewed Hyoukan v60 renderer overlay; see FEATURE_LEDGER.md.
    internal var surface: GPUSurface? = null
    // KMK <--

    // KMK --> Reviewed Hyoukan v60 renderer overlay; see FEATURE_LEDGER.md.
    /** The window reference acquired for [surface], released in [cleanup]; see [NativeWindow]. */
    internal var window = 0L
    // KMK <--

    // KMK --> Reviewed Hyoukan v60 renderer overlay; see FEATURE_LEDGER.md.
    /** The swapchain format, so [render] notices when [Hdr.frameFormat] moves. */
    internal var configuredFormat: Int = 0
    // KMK <--

    // KMK --> Reviewed Hyoukan v60 renderer overlay; see FEATURE_LEDGER.md.
    /** Post-processing over the finished frame; empty means drawing directly to the swapchain. */
    // KMK <--
    val filters = FullscreenFilterChain()

    var width: Int = 0
    var height: Int = 0

    private var scope: CoroutineScope? = null
    // KMK --> Reviewed Hyoukan v60 renderer overlay; see FEATURE_LEDGER.md.
    private var pendingSurface: Surface? = null
    // KMK <--

    // KMK --> Recovery/diagnostics are per-renderer extensions, not replacements for the frame loop.
    internal val recovery = WebGpuRecovery(this)
    private val frameDiagnostics = WebGpuFrameDiagnostics(this)

    /** Retained so device recovery can rebuild without a new platform surface callback. */
    internal var platformSurface: Surface? = null

    @Volatile
    internal var surfaceDetached = false

    val debugSummary: String
        get() = "surface=${width}x$height configured=$configuredFormat frame=${Hdr.frameFormat} " +
            "gen=$deviceGeneration backend=$activeBackendName mode=$deviceModeSummary " +
            "maxTex=$maxTextureDimension2D errs=$validationErrors ${Hdr.surfaceSummary()}"

    val surfaceParkCount: Int get() = frameDiagnostics.surfaceParkCount
    val presentedFrames: Long get() = frameDiagnostics.presentedFrames
    // KMK <--

    @Volatile
    private var resizePending = false

    @Synchronized
    fun init(scope: CoroutineScope, surface: Surface, width: Int, height: Int) {
        if (!isAvailable) {
            Log.w("WebGpuRenderer", "init called but WebGPU not available: $unavailableReason")
            return
        }
        this.scope = scope
        this.pendingSurface = surface
        // KMK --> Retain the window for recovery, respect an already-delivered destroy, and never
        // let a transient 0x0 layout latch degenerate page geometry.
        this.platformSurface = surface
        if (surface.isValid) surfaceDetached = false
        frameDiagnostics.onSurfaceAttached()
        if (width >= MIN_SURFACE_DIMENSION && height >= MIN_SURFACE_DIMENSION) {
            this.width = width.coerceAtMost(surfaceDimensionCap())
            this.height = height.coerceAtMost(surfaceDimensionCap())
        } else {
            Log.w(
                "WebGpuRenderer",
                "init called with degenerate size ${width}x$height - keeping " +
                    "${this.width}x${this.height}",
            )
        }
        // KMK <--
        createSurface()
    }

    @Synchronized
    fun resize(width: Int, height: Int) {
        // KMK --> A detached or degenerate surface has no valid swapchain to resize.
        if (!isAvailable || surfaceDetached) return
        if (width < MIN_SURFACE_DIMENSION || height < MIN_SURFACE_DIMENSION) return
        val w = width.coerceAtMost(surfaceDimensionCap())
        val h = height.coerceAtMost(surfaceDimensionCap())
        // KMK <--
        if (w == this.width && h == this.height && surface != null) return
        this.width = w
        this.height = h

        if (surface == null) {
            createSurface()
        } else {
            // Not here: [render] holds [mutex] across a suspending draw, so blocking on it from
            // this thread deadlocks against the frame that owns it.
            resizePending = true
        }
    }

    // KMK --> Host lifecycle entry points implemented by [WebGpuRecovery].
    fun detachSurface() = recovery.detachSurface()

    suspend fun recoverFromDeviceLoss(
        force: Boolean = false,
        freshInstance: Boolean = false,
    ): Boolean = recovery.recoverFromDeviceLoss(force, freshInstance)

    suspend fun reinit(): Boolean = recovery.reinit()

    fun requestReinit() = recovery.requestReinit()
    // KMK <--

    /** Dispatches only when not already on the render thread, which would deadlock. */
    private fun onRenderThread(block: () -> Unit) {
        // KMK --> Reviewed Hyoukan v60 renderer overlay; see FEATURE_LEDGER.md.
        if (isOnRenderThread()) {
        // KMK <--
            block()
        } else {
            runBlocking(dispatcher) { block() }
        }
    }

    // KMK --> Reviewed Hyoukan v60 renderer overlay; see FEATURE_LEDGER.md.
    internal fun createSurface() {
    // KMK <--
        if (surface != null) return
        val pending = pendingSurface ?: return

        // A transient layout pass can hand over a near-zero size; [resize] picks it up later.
        if (width < MIN_SURFACE_DIMENSION || height < MIN_SURFACE_DIMENSION) {
            Log.w("WebGpuRenderer", "surface deferred at undersized ${width}x${height}")
            return
        }

        val initSurface = initSurface@{
            // A cleanup queued first let [pending] go; a surface from it would leak.
            if (surface != null || pendingSurface !== pending) return@initSurface
            // KMK --> The trace records the exact surface creation that precedes a driver fault.
            Log.i(
                "WebGpuRenderer",
                "creating surface ${this@WebGpuRenderer.width}x${this@WebGpuRenderer.height} " +
                    "valid=${pending.isValid}",
            )
            GpuTrace.mark(
                "surface ${this@WebGpuRenderer.width}x${this@WebGpuRenderer.height} " +
                    "valid=${pending.isValid}",
            )
            // KMK <--
            val created = instance.createSurface(
                GPUSurfaceDescriptor(
                    surfaceSourceAndroidNativeWindow = GPUSurfaceSourceAndroidNativeWindow(
                        // KMK --> Minified-consumer fallback; upstream calls windowFromSurface here.
                        WebGpuDeviceRuntime.safeWindowFromSurface(pending).also { acquired ->
                            window = acquired
                        },
                        // KMK <--
                    // KMK --> Reviewed Hyoukan v60 renderer overlay; see FEATURE_LEDGER.md.
                    ),
                ),
                    // KMK <--
            )
            try {
                created.apply {
                    // Before the first latch, so the swapchain is configured knowing
                    // whether float is even available.
                    Hdr.resolve(this, adapter)
                    // No images exist yet, so a previous session's stranded retains can go
                    // without discarding a live one.
                    Hdr.resetContent()
                    Hdr.latchFrameFormat()
                    configure(
                        GPUSurfaceConfiguration(
                            device,
                            this@WebGpuRenderer.width,
                            this@WebGpuRenderer.height,
                            Hdr.frameFormat,
                            // KMK --> Reviewed Hyoukan v60 renderer overlay; see FEATURE_LEDGER.md.
                            TextureUsage.RenderAttachment,
                        ),
                            // KMK <--
                    )
                    this@WebGpuRenderer.configuredFormat = Hdr.frameFormat
                }
            } catch (e: Throwable) {
                // Unassigned, so cleanup would never free either.
                created.close()
                if (window != 0L) {
                    NativeWindow.release(window)
                    window = 0L
                }
                throw e
            }
            timestamp = NativeWindow.TIMESTAMP_AUTO
            this@WebGpuRenderer.surface = created
            // KMK --> Surface diagnostics and pipeline prewarm happen after successful configure.
            frameDiagnostics.onSurfaceCreated()
            GpuTrace.mark("prewarm begin fmt=${Hdr.frameFormat}")
            try {
                RenderPage.prewarm(Hdr.frameFormat)
                GpuTrace.mark("prewarm end")
            } catch (e: Throwable) {
                GpuTrace.mark("prewarm threw ${e.message?.take(80)}")
                Log.e("WebGpuRenderer", "pipeline prewarm failed", e)
            }
            // KMK <--
        }

        onRenderThread(initSurface)
    }

    /** What the window's buffers are stamped with; see [NativeWindow.setTimestamp]. */
    private var timestamp = NativeWindow.TIMESTAMP_AUTO

    /** Draws a frame with [fn], to show at [showAtNanos] ([System.nanoTime]), or once ready by default. */
    suspend fun render(
        showAtNanos: Long = NativeWindow.TIMESTAMP_AUTO,
        fn: suspend (GPUCommandEncoder, GPUTexture) -> Unit,
    ): FrameResult {
        if (!isAvailable) return FrameResult.Unavailable
        val startTime = if (profilingEnabled) System.nanoTime() else 0L

        mutex.withLock {
            // KMK --> Do not draw into a device/surface currently being rebuilt by our own ladder.
            if (frameDiagnostics.recoveryInProgress) return FrameResult.Retry
            // KMK <--
            // Only [init]/[resize] can build one, so a redraw alone accomplishes nothing.
            // KMK --> Reviewed Hyoukan v60 renderer overlay; see FEATURE_LEDGER.md.
            val surface = surface ?: return frameDiagnostics.noSurfaceResult()
            // KMK <--
            // KMK --> The platform window is being dismantled once its destroy callback returns.
            if (surfaceDetached) return FrameResult.Unavailable
            // KMK <--
            // A stale surface from before a resize shrunk below this would otherwise still reach
            // getCurrentTexture - [createSurface]/[reconfigure] refuse to configure one this small.
            if (width < MIN_SURFACE_DIMENSION || height < MIN_SURFACE_DIMENSION) {
                return FrameResult.Unavailable
            }

            // Between frames and under the lock - the only place a rebuild is safe.
            if (resizePending) {
                resizePending = false
                reconfigure(surface)
                // KMK --> Acquire from the newly configured swapchain on the next frame.
                return FrameResult.Retry
                // KMK <--
            }

            // An HDR image arriving, or the last one leaving, changes what the swapchain should
            // be. Here rather than at the decode: the format can only change between frames, and
            // this is the one place guaranteed to be between them - hence the latch too.
            try {
                Hdr.latchFrameFormat()
                if (Hdr.frameFormat != configuredFormat) {
                    reconfigure(surface)
                    Hdr.syncPresentation()
                    // KMK --> As after resize, let the new swapchain settle for one frame.
                    return FrameResult.Retry
                    // KMK <--
                } else if (Hdr.consumePresentationDirty()) {
                    // Same format, but a brighter image arrived (or the brightest was freed), so
                    // the headroom asked of the display has moved.
                    Hdr.syncPresentation()
                }
            } catch (e: Exception) {
                // Escaping would end the frame loop.
                Log.e("WebGpuRenderer", "HDR presentation update failed", e)
            }

            val current = try {
                // KMK --> Reviewed Hyoukan v60 renderer overlay; see FEATURE_LEDGER.md.
                surface.getCurrentTexture().also { GpuTrace.mark("frame $presentedFrames acquire") }
                // KMK <--
            } catch (e: Exception) {
                Log.w("WebGpuRenderer", "Failed to get current texture", e)
                // KMK --> Throws and non-success statuses share the bounded swapchain ladder.
                return frameDiagnostics.onSwapchainError()
                // KMK <--
            }

            // A non-success status hands back a null texture, and every GPUTexture read goes
            // straight through its handle - so one segfaults rather than throws. Outdated means
            // a window resize under a frame already in flight.
            val texture = current.texture
            if (!current.status.isSurfaceSuccess() || texture.handle == 0L) {
                if (texture.handle != 0L) texture.close()
                // KMK --> Only transient statuses reconfigure/retry directly. Error escalates;
                // Lost waits for a new surface instead of reconfiguring a dead WSI object.
                when (current.status) {
                    SurfaceGetCurrentTextureStatus.Outdated -> {
                        reconfigure(surface)
                        return FrameResult.Retry
                    }
                    SurfaceGetCurrentTextureStatus.Timeout -> return FrameResult.Retry
                    SurfaceGetCurrentTextureStatus.Lost -> {
                        frameDiagnostics.noteSurfaceLost()
                        return FrameResult.Unavailable
                    }
                }
                frameDiagnostics.logSurfaceTextureFailure(current.status)
                return frameDiagnostics.onSwapchainError()
                // KMK <--
            }
            // KMK --> Reviewed Hyoukan v60 renderer overlay; see FEATURE_LEDGER.md.
            frameDiagnostics.noteSurfaceAcquired()
            // KMK <--

            var encoder: GPUCommandEncoder? = null
            // KMK --> Optional one-shot diagnostic readback owned by this encoded frame.
            var sampleBuffer: androidx.webgpu.GPUBuffer? = null
            // KMK <--
            try {
                encoder = device.createCommandEncoder()
                // KMK --> Reset the page-walk probe before invoking upstream's draw callback.
                frameDiagnostics.beginEncodedFrame()
                // KMK <--
                // Draws into an offscreen texture when filters are enabled; endFrame runs them
                // over it and lands the result on the swapchain.
                fn(encoder, filters.beginFrame(texture))
                filters.endFrame(encoder, texture)
                // KMK --> Encode the optional probe, then recheck live device/window state before
                // crossing the JNI submit boundary. Validation errors are checked after submit.
                sampleBuffer = frameDiagnostics.encodeTextureSample(encoder)
                frameDiagnostics.preSubmitDropReason()?.let { reason ->
                    Log.w("WebGpuRenderer", "$reason; dropping frame")
                    return FrameResult.Unavailable
                }
                val errorsBefore = validationErrors
                // KMK <--
                // KMK --> Reviewed Hyoukan v60 renderer overlay; see FEATURE_LEDGER.md.
                GpuTrace.mark("frame $presentedFrames submit")
                // KMK <--
                device.queue.submitAndRelease(encoder)
                encoder = null
                // KMK --> A synchronous loss callback or validation error makes this a failed frame.
                frameDiagnostics.afterSubmit(errorsBefore)?.let { result -> return result }
                // KMK <--
                if (timestamp != showAtNanos && NativeWindow.setTimestamp(window, showAtNanos)) {
                    timestamp = showAtNanos
                }
                surface.present()
                // KMK --> Count only a frame that actually reached present, then resolve the probe.
                frameDiagnostics.notePresented()
                val buffer = sampleBuffer
                sampleBuffer = null
                if (buffer != null) {
                    frameDiagnostics.resolveTextureSample(buffer)?.let { result -> return result }
                }
                // KMK <--
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("WebGpuRenderer", "Render error", e)
                // KMK --> Failed draws are bounded and native loss messages join device recovery.
                if (DeviceLossSignal.isLostDeviceMessage(e.message)) {
                    noteObservedDeviceLoss("frame", e.message.orEmpty())
                }
                return frameDiagnostics.onDrawError()
                // KMK <--
            } catch (e: OutOfMemoryError) {
                Log.e("WebGpuRenderer", "Out of memory rendering", e)
                // KMK --> Report OOM as a failed frame rather than falling through to Drawn.
                System.gc()
                return frameDiagnostics.onDrawError()
                // KMK <--
            } finally {
                // Unsubmitted if the frame threw.
                encoder?.close()
                // KMK --> Never call into a readback buffer owned by a lost device.
                sampleBuffer?.let(frameDiagnostics::releaseTextureSample)
                // KMK <--
                // getCurrentTexture hands out a new reference every frame - see [endAndRelease].
                texture.close()
            }
            // KMK --> Only a frame that submitted, presented and resolved its probe reaches here.
            frameDiagnostics.noteDrawn()
            // KMK <--
        }

        if (profilingEnabled) {
            val frameTime = System.nanoTime() - startTime
            recordFrameTime(frameTime)
            Log.d(
                // KMK --> Reviewed Hyoukan v60 renderer overlay; see FEATURE_LEDGER.md.
                "WebGpuRenderer",
                "Frame: %.2fms | Avg: %.2fms | FPS: %.1f".format(
                    frameTime / 1_000_000f,
                    recentAvgFrameTimeMs,
                    estimatedFps,
                ),
                // KMK <--
            )
        }

        return FrameResult.Drawn
    }

    /** Rebuild the swapchain at the size [init] was last given. Must hold [mutex]. */
    private fun reconfigure(surface: GPUSurface) {
        if (width < MIN_SURFACE_DIMENSION || height < MIN_SURFACE_DIMENSION) return
        try {
            surface.configure(
                GPUSurfaceConfiguration(
                    // KMK --> Reviewed Hyoukan v60 renderer overlay; see FEATURE_LEDGER.md.
                    device,
                    width,
                    height,
                    Hdr.frameFormat,
                    TextureUsage.RenderAttachment,
                ),
                    // KMK <--
            )
            configuredFormat = Hdr.frameFormat
        } catch (e: Exception) {
            Log.w("WebGpuRenderer", "Failed to reconfigure surface", e)
        }
    }

    fun cleanup() {
        // Check if already on dispatcher thread to avoid deadlock
        // KMK --> Reviewed Hyoukan v60 renderer overlay; see FEATURE_LEDGER.md.
        val isOnDispatcherThread = isOnRenderThread()
        // KMK <--

        val doCleanup: suspend () -> Unit = {
            mutex.withLock {
                // Once the device is lost there is nothing to free, and calling into its objects
                // crashed in native code.
                if (!deviceLost) {
                    filters.cleanup()
                    surface?.close()
                }
                surface = null
                // After the surface: Vulkan holds its own reference while its surface lives, so ours is the last.
                if (window != 0L) {
                    NativeWindow.release(window)
                    window = 0L
                }
                pendingSurface = null
                resizePending = false
                // KMK --> Let Dawn's deferred surface destruction run before a successor attaches
                // the same window (reading-mode switch/rotation).
                if (hasInstance()) recovery.pumpSurfaceTeardown()
                // KMK <--
            }
        }

        if (isOnDispatcherThread && mutex.isLocked) {
            // The mutex holder is on this thread: blocking would deadlock.
            CoroutineScope(dispatcher).launch { doCleanup() }
        } else if (isOnDispatcherThread) {
            // Already on dispatcher, run synchronously
            runBlocking {
                doCleanup()
            }
        } else {
            runBlocking(dispatcher) {
                doCleanup()
            }
        }
    }
}

/** Suboptimal still draws - it only asks to be reconfigured eventually. */
private fun Int.isSurfaceSuccess(): Boolean =
    this == SurfaceGetCurrentTextureStatus.SuccessOptimal ||
        // KMK --> Reviewed Hyoukan v60 renderer overlay; see FEATURE_LEDGER.md.
        this == SurfaceGetCurrentTextureStatus.SuccessSuboptimal
        // KMK <--
