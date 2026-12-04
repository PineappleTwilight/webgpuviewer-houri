package ca.mpreg.webgpuviewer.renderer

/** The continuous page scale at zoom 1; [cropWidth] is positive at the call site. */
internal fun continuousPageScaleAtZoom1(contentWidth: Float, cropWidth: Int): Float =
    contentWidth / cropWidth.toFloat()
