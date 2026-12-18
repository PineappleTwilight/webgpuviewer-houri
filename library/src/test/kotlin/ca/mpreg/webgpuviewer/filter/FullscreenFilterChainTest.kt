package ca.mpreg.webgpuviewer.filter

import androidx.webgpu.GPUCommandEncoder
import androidx.webgpu.GPUTextureView
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The chain's retirement rule: a filter that leaves [FullscreenFilterChain.filters] still owns GPU
 * objects, and the render thread is the only place they may be released.
 */
class FullscreenFilterChainTest {

    private class CountingFilter : Filter() {
        var cleanups = 0

        override fun run(
            chain: FullscreenFilterChain,
            encoder: GPUCommandEncoder,
            src: GPUTextureView,
            srcWidth: Int,
            srcHeight: Int,
            dst: GPUTextureView,
            dstWidth: Int,
            dstHeight: Int,
        ) = Unit

        override fun cleanup() {
            cleanups++
        }
    }

    @Test
    fun `a filter removed from the chain is cleaned on the next drain`() {
        val chain = FullscreenFilterChain()
        val filter = CountingFilter()
        chain.filters = listOf(filter)
        chain.filters = emptyList()

        // Not on the assigning thread: a frame may still be reading it.
        assertEquals(0, filter.cleanups)

        chain.drainRetiredFilters(currentGeneration = 0L)
        assertEquals(1, filter.cleanups)
    }

    @Test
    fun `a filter re-added before the drain is kept`() {
        val chain = FullscreenFilterChain()
        val filter = CountingFilter()
        chain.filters = listOf(filter)
        chain.filters = emptyList()
        chain.filters = listOf(filter)

        chain.drainRetiredFilters(currentGeneration = 0L)
        assertEquals(0, filter.cleanups)
    }

    @Test
    fun `cleanup releases a filter that already left the chain`() {
        val chain = FullscreenFilterChain()
        val filter = CountingFilter()
        chain.filters = listOf(filter)
        chain.filters = emptyList()

        chain.cleanup()
        assertEquals(1, filter.cleanups)
    }

    @Test
    fun `toggling a filter off and on again queues one cleanup, not two`() {
        val chain = FullscreenFilterChain()
        val filter = CountingFilter()
        chain.filters = listOf(filter)
        chain.filters = emptyList()
        chain.filters = listOf(filter)
        chain.filters = emptyList()

        chain.drainRetiredFilters(currentGeneration = 0L)
        assertEquals(1, filter.cleanups)
    }

    @Test
    fun `a filter retired on a previous device is dropped without touching its handles`() {
        val chain = FullscreenFilterChain()
        val filter = CountingFilter()
        chain.filters = listOf(filter)
        chain.filters = emptyList()

        // The device was rebuilt in between: the handles are retired ones, never destroyed.
        chain.drainRetiredFilters(currentGeneration = 1L)
        assertEquals(0, filter.cleanups)

        // Dropped for good - a later drain at the old generation must not resurrect it.
        chain.drainRetiredFilters(currentGeneration = 0L)
        assertEquals(0, filter.cleanups)
    }
}
