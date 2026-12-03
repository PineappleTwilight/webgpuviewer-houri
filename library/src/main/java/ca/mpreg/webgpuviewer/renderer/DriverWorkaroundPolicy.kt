package ca.mpreg.webgpuviewer.renderer

/**
 * The device configuration a broken driver gets. Currently one answer: PowerVR Vulkan stays in
 * **Compatibility mode**.
 *
 * ## Why Compatibility and not something cleverer
 *
 * Upstream `mpreg-ca/webgpuviewer` (the build Mihon ships, which reads normally on the same
 * PowerVR Rogue GE8322 / Android 11 / 32-bit device this fork kept losing) creates its device with
 * `requiredFeatures = TimestampQuery?` and nothing else - i.e. a plain Compatibility device. This
 * fork added `core-features-and-limits` on top, which upgrades the device to core WebGPU: higher
 * reported limits, different validation tiers, different internal paths in Dawn. On this driver
 * the result was `vkQueueSubmit failed with VK_ERROR_OUT_OF_DEVICE_MEMORY` on nearly every page
 * upload - 179 device losses and 179 generations in one six-minute session.
 *
 * Two earlier answers were wrong and are recorded so they are not tried again:
 *
 * - **"Switch to Dawn's OpenGLES backend"** - there is no such backend in the shipped
 *   `libwebgpu_c_bundled.so` (no libEGL/libGLESv2 linked, only Vulkan backend sources), so every
 *   request fell back to Vulkan and the retry leaked a Dawn instance per recovery.
 * - **Dawn toggles** (`disable_resource_suballocation`,
 *   `disable_sub_allocation_for_2d_texture_with_copy_dst_or_render_attachment`,
 *   `use_blit_for_b2t`) - did not stop the losses, and disabling suballocation is the wrong
 *   direction on a **32-bit** process, where every separate `VkDeviceMemory` mapping spends the
 *   address space the GPU driver shares with the app. Upstream sets no toggles at all.
 *
 * Pure and Android-free so the rule is asserted offline by `DriverWorkaroundPolicyHarness`.
 */
internal object DriverWorkaroundPolicy {

    /**
     * Whether [adapterDescription] names the driver that must not be upgraded out of Compatibility
     * mode: PowerVR *and* Vulkan. Every other adapter, and a PowerVR adapter on any other backend,
     * keeps the core upgrade where the adapter offers it.
     */
    fun needsCompatibilityDevice(adapterDescription: String, backendIsVulkan: Boolean): Boolean =
        backendIsVulkan && TileCachePolicy.isPowerVr(adapterDescription)
}
