package ca.mpreg.webgpuviewer.viewer

/** The presentation stage used by hold-until-final rendering. */
internal enum class HoldStage { Loading, Fast, Final }

/**
 * Whether a frame at rest repeats fast content already on screen.
 *
 * Loading placeholders are live content: progress, stage text, animation and streaming previews can
 * change on every invalidation, so holding a repeated Loading stage freezes or blanks the loader.
 */
internal fun shouldHoldUntilFinal(stage: HoldStage, shown: HoldStage?): Boolean {
    return stage == HoldStage.Fast && shown == HoldStage.Fast
}
