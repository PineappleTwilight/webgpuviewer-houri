package ca.mpreg.webgpuviewer.renderer

import android.os.Build
import android.os.Debug
import android.os.SystemClock

/**
 * KMK --> A bounded, chronological record of what the GPU was asked to do, kept so that a device
 * loss can be read as "this exact operation killed it" instead of inferred from a nearby log line.
 *
 * The 2026-11 PowerVR reports were undiagnosable from the existing logs: `vkQueueSubmit failed
 * with VK_ERROR_OUT_OF_DEVICE_MEMORY` says nothing about *which* submit died, and every fix aimed
 * at the upload turned out to be aimed at the wrong half of the pipeline. This buffer exists to
 * settle that in one field report rather than in six.
 *
 * ## Contract
 *
 * - [mark] is cheap enough to call per frame and per `writeTexture` span: one synchronized append
 *   of a pre-sized ring of 96 entries. Nothing is formatted until [recentEvents] is read, which
 *   happens on a device loss and at session close - never on the hot path.
 * - An operation that *starts* something long-lived marks `begin`, and its completion marks `end`
 *   with the same label. The reader can then see the operation that was in flight at the loss.
 * - [noteTexture] / [noteTextureDestroyed] track live textures across device generations: a count
 *   that only ever grows is the leak the address-space hypothesis needs proven or ruled out.
 * - [recentEvents] is the whole buffer, oldest first, with millisecond deltas from the first
 *   event so a loss can be placed in the sequence.
 *
 * Not a metrics system: no aggregation, no network, no files. The app's own diagnostics pulls
 * [recentEvents] into the session report, and the renderer logs it on a device loss.
 * KMK <--
 */
object GpuTrace {

    private const val CAPACITY = 96

    private val lock = Any()
    private val labels = arrayOfNulls<String>(CAPACITY)
    private val times = LongArray(CAPACITY)
    private var head = 0
    private var count = 0
    private var firstAt = 0L

    @Volatile
    private var liveTextures = 0

    @Volatile
    private var createdTextures = 0L

    @Volatile
    private var destroyedTextures = 0L

    /** Append one event. [label] should be short and specific (page key, span params, frame id). */
    fun mark(label: String) {
        val now = SystemClock.elapsedRealtimeNanos()
        synchronized(lock) {
            if (count == 0) firstAt = now
            labels[head] = label
            times[head] = now
            head = (head + 1) % CAPACITY
            if (count < CAPACITY) count++
        }
    }

    fun noteTexture() {
        createdTextures++
        liveTextures++
    }

    fun noteTextureDestroyed() {
        destroyedTextures++
        if (liveTextures > 0) liveTextures--
    }

    /** Live texture count and the lifetime create/destroy totals, for the loss line. */
    fun textureSummary(): String =
        "live=$liveTextures created=$createdTextures destroyed=$destroyedTextures"

    /** 32 vs 64 bit userspace, once per call. Cheap enough for the loss path only. */
    fun abiSummary(): String = buildString {
        append("abis=")
        append(Build.SUPPORTED_ABIS.joinToString(","))
        append(" 64bit=")
        append(is64BitProcess())
        append(" nativeHeapAllocated=")
        append(Debug.getNativeHeapAllocatedSize() / (1024L * 1024L))
        append("MB nativeHeapFree=")
        append(Debug.getNativeHeapFreeSize() / (1024L * 1024L))
        append("MB")
    }

    private fun is64BitProcess(): Boolean = Build.SUPPORTED_ABIS.any { it.contains("64") }

    /**
     * The buffered events, oldest first, each with its offset in ms from the first event.
     * Ends with the texture and ABI summaries so a single paste carries the whole picture.
     */
    fun recentEvents(): String {
        val out = StringBuilder(4096)
        val snapshot = synchronized(lock) {
            val n = count
            val start = if (n < CAPACITY) 0 else head
            Array(n) { i ->
                val idx = (start + i) % CAPACITY
                (times[idx] - firstAt) / 1_000_000L to (labels[idx] ?: "")
            }
        }
        for ((deltaMs, label) in snapshot) {
            out.append("  +").append(deltaMs).append("ms ").append(label).append('\n')
        }
        out.append("  textures ").append(textureSummary()).append('\n')
        out.append("  ").append(abiSummary())
        return out.toString()
    }
}
