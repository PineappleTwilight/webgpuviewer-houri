package ca.mpreg.webgpuviewer.viewer

import kotlin.math.round

/** A continuous page's vertical draw extent in target pixels. */
internal data class ContinuousPageBand(
    val top: Float,
    val bottom: Float,
)

/**
 * Resolve a page directly from its document-space top and measured content height.
 *
 * Both draw paths must use these original inputs. Reconstructing the top from a float center and
 * half-height loses low bits on a long document, and using the unsnapped camera opens a mixed
 * cached/fast boundary by the camera's fractional pixel.
 */
private fun continuousPageBand(
    anchorY: Float,
    scale: Float,
    docTop: Float,
    contentHeight: Float,
    shiftY: Float,
): ContinuousPageBand {
    val top = round(anchorY) + scale * (docTop + shiftY)
    return ContinuousPageBand(
        top = top,
        bottom = top + scale * contentHeight,
    )
}

/** The tile cache's clip, anchored to the same snapped camera as the ordinary draw. */
internal fun continuousTilePageBand(
    anchorY: Float,
    scale: Float,
    docTop: Float,
    contentHeight: Float,
    shiftY: Float = 0f,
): ContinuousPageBand = continuousPageBand(anchorY, scale, docTop, contentHeight, shiftY)

/** The ordinary image draw's extent, before tile coverage is known. */
internal fun continuousFastPageBand(
    anchorY: Float,
    scale: Float,
    docTop: Float,
    contentHeight: Float,
    shiftY: Float = 0f,
): ContinuousPageBand = continuousPageBand(anchorY, scale, docTop, contentHeight, shiftY)
