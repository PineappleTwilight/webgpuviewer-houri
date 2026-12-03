package ca.mpreg.webgpuviewer.renderer

/**
 * One GPU object, rebuilt when the device generation moves.
 *
 * A device rebuild retires every handle the old device produced: samplers, bind-group layouts,
 * pipeline layouts, uniform buffers and query sets. A `by lazy` field caches one forever, so the
 * first draw after a recovery hands Dawn a sampler from the retired device:
 *
 * ```
 * [Sampler (unlabeled)] is associated with [Device], and cannot be used with [Device].
 *   - While validating entries[2] ... sampler: {type: SamplerBindingType::Filtering}
 * [Invalid CommandBuffer] is invalid due to a previous error
 * ```
 *
 * and the frame presents nothing. On PowerVR the submit that carries that invalid command buffer
 * loses the device again, so the session becomes a loss/recover loop with no image.
 *
 * The old value is **dropped, never destroyed**. Once a device is lost, native teardown on one of
 * its objects is the SIGILL class `destroyRetired` already avoids; the memory goes with the
 * retired device when it is freed a recovery cycle later.
 *
 * Not thread-safe: every current caller is the render thread. Pass a generation supplier rather
 * than reading the renderer here so the mechanism stays testable on a plain JVM
 * (`GenerationCacheHarness`).
 */
internal class GenerationCache<T : Any>(
    private val generationOf: () -> Long,
    private val build: () -> T,
) {
    private var value: T? = null
    private var builtAt: Long = Long.MIN_VALUE

    fun get(): T {
        val generation = generationOf()
        val cached = value
        if (cached != null && builtAt == generation) return cached
        // Drop the reference before building: a factory that throws must not leave the old
        // device's object reachable as if it were current.
        value = null
        val fresh = build()
        value = fresh
        builtAt = generation
        return fresh
    }

    /** True when [get] would build rather than reuse - for a caller that wants to log a rebuild. */
    val willBuild: Boolean
        get() = value == null || builtAt != generationOf()

    fun clear() {
        value = null
        builtAt = Long.MIN_VALUE
    }
}
