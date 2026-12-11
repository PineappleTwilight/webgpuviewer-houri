// KMK -->
package ca.mpreg.webgpuviewer.viewer

/**
 * Motion constants for whole-page turns, whose offset is measured in viewports.
 *
 * A spring may stop once its remaining distance is below its visibility threshold. The old
 * threshold (0.002) therefore allowed the final animation frame to leave the incoming page up to
 * 0.2% of a viewport away from rest before the page-change callback snapped it into place. On a
 * tall tablet that was several physical pixels and looked like a small directional jump.
 *
 * Keep the remaining distance below half a physical pixel even on a 4096 px viewport. This is
 * deliberately scoped to page turns; continuous scrolling and page zoom use different units.
 */
internal object PageTurnMotion {
    const val OFFSET_VISIBILITY_THRESHOLD = 0.0001f
}
// KMK <--
