// KMK -->
package ca.mpreg.webgpuviewer.transition

import androidx.compose.ui.geometry.Offset
import androidx.webgpu.GPUCommandEncoder
import androidx.webgpu.GPUTexture
import ca.mpreg.webgpuviewer.renderer.TileRenderer
import ca.mpreg.webgpuviewer.viewer.ImagePage

/** E-ink's non-animated vertical transition, implemented with v60's vertical slide geometry. */
object TransitionNoneVertical : Transition() {
    override fun render(
        page1: ImagePage,
        page2: ImagePage,
        encoder: GPUCommandEncoder,
        dst: GPUTexture,
        frac: Float,
        pos1: Offset,
        pos2: Offset,
        tiles: TileRenderer,
    ) {
        TransitionBasic.Vertical.render(page1, page2, encoder, dst, frac, pos1, pos2, tiles)
    }
}
// KMK <--
