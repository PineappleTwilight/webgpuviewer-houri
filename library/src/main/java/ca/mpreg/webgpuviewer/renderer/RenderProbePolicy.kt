package ca.mpreg.webgpuviewer.renderer

/**
 * KMK --> Whether the one-shot page-texture readback may run on an adapter.
 *
 * The probe exists to tell a black *texture* from a black *composite*: it copies one texel of the
 * first drawn page into a mappable buffer and reports the RGBA in the session diagnostics. That is
 * worth a single 256-byte copy per session on a working driver, and it is worth nothing on a driver
 * whose transfer engine treats a 1x1 `copyTextureToBuffer` as a device fault.
 *
 * PowerVR Rogue GE8320/GE8322 is that driver. The 2026-11-26 M8_4G report lost its device during
 * page upload (`VK_ERROR_OUT_OF_DEVICE_MEMORY`), and the copy was moved to the texture origin
 * because non-zero offsets were documented to fail. The 2026-11-28 M8_4G dump proves the origin
 * copy is no safer: the session's only device loss lands on the exact frame that resolves the first
 * sample (`tex=map failed 4: [Device] is lost. t=1752ms`), 22 ms after the page upload finished
 * cleanly, and the reader never draws again - the recovery rebuilds the device but the session
 * churns decoded pages until it closes.
 *
 * So the rule is per adapter, not per offset: **a diagnostic may never be the thing that costs the
 * session its device.** On PowerVR the probe answers `skipped` and no copy is encoded.
 * KMK <--
 */
object RenderProbePolicy {
    /** True when the page-texture readback is safe to encode on [adapterDescription]. */
    fun textureReadbackAllowed(adapterDescription: String): Boolean =
        !TileCachePolicy.isPowerVr(adapterDescription)
}
