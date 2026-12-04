package ca.mpreg.webgpuviewer.viewer

import kotlin.math.round

/** What one forward page-walk iteration must do before it may change the current page. */
internal enum class ContinuousForwardPageAction {
    HOLD_POSITION,
    ADVANCE_PAGE,
    WAIT_FOR_SIZE,
}

/**
 * Decide whether [scrollY] crosses the current page's slot.
 *
 * An unmeasured or invalid content height is a hard boundary: advancing there consumes no distance,
 * so a single fling can otherwise walk every later page and chapter. The caller answers
 * [ContinuousForwardPageAction.WAIT_FOR_SIZE] by resting at that page's top and discarding the
 * unconsumed delta; carrying it would jump again when the page gets its real size.
 */
internal fun continuousForwardPageAction(
    scrollY: Double,
    contentHeight: Float,
    slotHeight: Float,
): ContinuousForwardPageAction {
    return when {
        !contentHeight.isFinite() || contentHeight <= 0f || !slotHeight.isFinite() ->
            ContinuousForwardPageAction.WAIT_FOR_SIZE
        scrollY <= slotHeight -> ContinuousForwardPageAction.HOLD_POSITION
        else -> ContinuousForwardPageAction.ADVANCE_PAGE
    }
}

/**
 * Resolve the current-page offset after its measured slot height changes.
 *
 * A viewport resize preserves the reader's fractional position. A decode correcting placeholder
 * geometry instead preserves the absolute offset: multiplying it by a long strip's growth ratio
 * teleports the reader past content it never saw. Shrinking decoded geometry stops at its new bottom;
 * the caller's ordinary document-end clamp still applies afterwards.
 */
internal fun continuousScrollAfterPageHeightChange(
    scrollY: Double,
    previousSlotHeight: Float,
    newSlotHeight: Float,
    viewportResized: Boolean,
): Double {
    if (
        !scrollY.isFinite() ||
        previousSlotHeight <= 0f || !previousSlotHeight.isFinite() ||
        newSlotHeight <= 0f || !newSlotHeight.isFinite() ||
        newSlotHeight == previousSlotHeight
    ) {
        return scrollY
    }
    if (!viewportResized) return scrollY.coerceAtMost(newSlotHeight.toDouble())
    return scrollY * (newSlotHeight.toDouble() / previousSlotHeight.toDouble())
}

/** Only a real viewport resize carries an at-end pin into changed page geometry. */
internal fun shouldHoldDocumentEndAfterPageHeightChange(
    viewportResized: Boolean,
    wasAtDocumentEnd: Boolean,
): Boolean = viewportResized && wasAtDocumentEnd

/** Left edge of a Compose page centered on the resolved content column, not the whole surface. */
internal fun continuousComposeLeft(anchorX: Float, scale: Float, contentWidth: Float): Float =
    round(anchorX - scale * contentWidth / 2f)
