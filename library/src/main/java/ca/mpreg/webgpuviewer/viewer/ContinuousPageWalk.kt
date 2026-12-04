package ca.mpreg.webgpuviewer.viewer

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
