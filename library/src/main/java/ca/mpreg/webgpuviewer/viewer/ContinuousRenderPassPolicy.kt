package ca.mpreg.webgpuviewer.viewer

/** Which pipeline family the continuous shared render pass can legally use. */
internal enum class ContinuousPagePipeline {
    /** The pass has a stencil attachment and draws use stencil-compatible pipelines. */
    MASKED,

    /** No tile blit writes stencil; both the attachment and stencil pipelines are omitted. */
    UNMASKED,
}

/** One answer shared by pass creation and every page/fade draw inside it. */
internal fun continuousPagePipeline(tilesEnabled: Boolean): ContinuousPagePipeline =
    if (tilesEnabled) ContinuousPagePipeline.MASKED else ContinuousPagePipeline.UNMASKED
