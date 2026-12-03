package ca.mpreg.webgpuviewer.renderer

/** Android-free ArtCNN geometry shared by the filter and its offline harness. */
internal const val ARTCNN_SCALE = 2f
internal const val ARTCNN_HALO = 8

internal fun artCnnOutputSize(size: Int): Int = size * ARTCNN_SCALE.toInt()

internal fun artCnnFits(size: Int, maxTextureDimension: Int): Boolean =
    size > 0 && maxTextureDimension > 0 && artCnnOutputSize(size) <= maxTextureDimension
