package ca.mpreg.webgpuviewer.viewer

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class ContinuousRenderPassPolicyTest {
    @Test
    fun `tile rendering uses a masked pass and compatible pipelines`() {
        assertEquals(ContinuousPagePipeline.MASKED, continuousPagePipeline(true))
    }

    @Test
    fun `cache-free rendering omits both stencil attachment and masked pipelines`() {
        assertEquals(ContinuousPagePipeline.UNMASKED, continuousPagePipeline(false))
    }
}
