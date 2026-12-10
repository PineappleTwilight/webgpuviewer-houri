package ca.mpreg.webgpuviewer.renderer

import java.util.concurrent.atomic.AtomicBoolean

/**
 * One surface-detach transition per viewer lifecycle.
 *
 * Compose's surface callback and a direct ImageViewerState.cleanup can both arrive for the same
 * lifecycle. The first one detaches and drains; every later one is a no-op. [reset] arms the next
 * lifecycle only when the renderer accepts a valid surface and clears its own detached flag.
 */
internal class SurfaceTeardownPolicy {
    private val destroyed = AtomicBoolean(false)

    fun reset(surfaceValid: Boolean) {
        if (surfaceValid) destroyed.set(false)
    }

    fun onSurfaceDestroyed(detach: () -> Unit) {
        if (destroyed.compareAndSet(false, true)) detach()
    }

    /** A direct cleanup takes the same detach-first path as the surface callback. */
    fun cleanup(detach: () -> Unit, cleanup: () -> Unit) {
        onSurfaceDestroyed(detach)
        cleanup()
    }
}

/**
 * Whether a blocking drain is useful. A frame starting after the flag is set sees the detached
 * state before native work, so an already-idle render loop has nothing to wait for.
 */
internal fun shouldDrainSurface(isOnRenderThread: Boolean, frameInFlight: Boolean): Boolean =
    !isOnRenderThread && frameInFlight

/**
 * A lost device's GPUSurface has no safe native method left, including close(). Detach its Kotlin
 * reference without crossing JNI; an ordinary surface recreation still closes the old surface.
 */
internal inline fun closeSurfaceForRecovery(deviceLost: Boolean, close: () -> Unit) {
    if (deviceLost) return
    try {
        close()
    } catch (_: Throwable) {
        // Surface teardown is best-effort, but a native crash is not catchable; see the lost gate.
    }
}
