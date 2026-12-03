package ca.mpreg.webgpuviewer.renderer

/**
 * KMK --> Whether a failed native call is telling us the GPU device itself is gone.
 *
 * The device-loss callback is the designed signal, and it is not enough on its own. The
 * 2026-11-27 PowerVR report (Multilaser M8_4G, Android 11, TINY) presented 350 frames into a
 * black reader with `deviceLosses=0`, `recoveries=0` and `gen=0`; the only proof that the device
 * was dead was the once-per-session page-texture readback failing with
 * `4: [Device] is lost.`. The callback never reached the app, so nothing rebuilt the device and
 * the render loop kept drawing into a dead one for the rest of the session. Any native answer
 * that says the device is lost means what the callback means, whatever path it took to get here.
 *
 * Deliberately narrow. The same readback also fails with "Buffer was destroyed before mapping
 * was resolved.", which is a buffer-lifetime bug, not a dead device - treating it as a loss would
 * throw away a healthy device and reset every decoded page for nothing. Likewise a *surface*
 * that is lost is not a device loss; only the device's own answer counts.
 * KMK <--
 */
object DeviceLossSignal {
    /**
     * A reason code no driver reports, for a loss observed from a native answer rather than the
     * driver's callback. Hosts that record why a session degraded can tell the two apart.
     */
    const val REASON_OBSERVED: Int = -2

    // KMK --> `WGPUDeviceLostReason` values, repeated here rather than imported so this file
    // stays Android-free and the offline harness can link it (see REASON_OBSERVED for the same
    // reason). `Unknown` is the one every real driver fault arrives with.
    const val REASON_UNKNOWN: Int = 1
    const val REASON_DESTROYED: Int = 2
    const val REASON_CALLBACK_CANCELLED: Int = 3
    const val REASON_FAILED_CREATION: Int = 4

    /**
     * Whether a driver loss callback is a late record from a device this process has already
     * replaced, rather than the loss of the device the session is drawing with.
     *
     * The 2026-11-28 M8_4G dump is why this is not a plain handle comparison. The renderer holds
     * one device (generation 0, no recovery ever attempted), the first page upload's
     * `vkQueueSubmit` failed with `VK_ERROR_OUT_OF_DEVICE_MEMORY`, and the callback was dropped
     * as `stale device-lost callback for a retired device` because the handle the glue put on the
     * callback's wrapper was not the handle on the companion's wrapper. Nothing retired that
     * device, so nothing could legitimately be stale - and swallowing the loss left the renderer
     * presenting 75 frames into a dead swapchain while the report said `deviceLosses=0`.
     *
     * So a mismatch alone is not staleness. A callback is stale when:
     *  - no device is named any more (a teardown), or
     *  - its handle is one this process actually retired (a record Dawn dispatched late - the
     *    retired wrapper's global stays alive for exactly that, see `destroyRetired`), or
     *  - its handle is foreign *and* the reason is not a fault: a discarded attempt at creating a
     *    device, or a callback the glue cancelled. Those never describe this session.
     *
     * A foreign handle with `Unknown` is accepted: there is no other device the session could be
     * drawing with, and a dead GPU that keeps presenting black frames is strictly worse than a
     * recovery that turns out to be unnecessary.
     * KMK <--
     */
    fun isStaleDeviceLossCallback(
        callbackHandle: Long,
        currentHandle: Long?,
        retiredHandles: Set<Long>,
        reason: Int,
    ): Boolean {
        if (currentHandle == null) return true
        if (callbackHandle == currentHandle) return false
        if (callbackHandle in retiredHandles) return true
        return reason == REASON_DESTROYED ||
            reason == REASON_FAILED_CREATION ||
            reason == REASON_CALLBACK_CANCELLED
    }

    /**
     * Whether [message] is the device-loss answer.
     *
     * Dawn's shape is `"<status>: [Device] is lost."` - the status prefix varies (it was `4` in
     * the 2026-11-27 report), so only the tail is matched. Case-insensitive because the text
     * comes from the driver.
     */
    fun isLostDeviceMessage(message: String?): Boolean {
        if (message.isNullOrBlank()) return false
        val m = message.lowercase()
        if (m.contains("buffer was destroyed")) return false
        return m.contains("[device] is lost") ||
            m.contains("device is lost") ||
            m.contains("device was destroyed")
    }

    // KMK --> There used to be `shouldPreferGlesAtStart` / `shouldSwitchToGles` here: a PowerVR
    // Vulkan fault moved the session to Dawn's OpenGLES backend, at init and on every recovery.
    // They are gone because the premise was false for the artifact this project ships -
    // `androidx.webgpu:webgpu:1.0.0-alpha06`'s `libwebgpu_c_bundled.so` has backend sources only
    // under `src/dawn/native/vulkan` and links no libEGL/libGLESv2, so no OpenGLES adapter can
    // ever be enumerated. Every such request fell back to Vulkan, and the "fresh instance will
    // find GLES" retry leaked a Dawn instance per recovery while the transfer path kept killing
    // the device (2026-11-29 M8_4G: 51 generations, `frames=0`). The driver answer now lives in
    // [DriverWorkaroundPolicy]: Dawn toggles on the device, which change the upload path itself.
    // KMK <--
}
