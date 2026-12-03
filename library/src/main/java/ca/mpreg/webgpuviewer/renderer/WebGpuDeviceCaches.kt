package ca.mpreg.webgpuviewer.renderer

import ca.mpreg.webgpuviewer.draw.Font
import ca.mpreg.webgpuviewer.transition.Transition

/**
 * KMK --> Device-bound object caches not covered by [FormatKeyed]/[deviceCache].
 *
 * Pipelines and generation-aware samplers rebuild on their next access after
 * [WebGpuRenderer.deviceGeneration] changes; adding their old reset calls here would be redundant.
 * Transition snapshot textures and family font atlases are object graphs, so they need an explicit
 * abandon boundary. Both implementations drop retired native handles without teardown.
 * KMK <--
 */
internal fun resetDeviceBoundCaches() {
    Transition.resetForDeviceRebuild()
    Font.clearCacheForDeviceRebuild()
}
