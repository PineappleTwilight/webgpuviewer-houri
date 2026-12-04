package ca.mpreg.webgpuviewer.filter

import java.nio.ByteBuffer

class FilterBrightnessContrast(
    brightness: Float = 0f,
    contrast: Float = 1f,
) : FilterUniform16() {

    @Volatile var brightness: Float = brightness
        set(value) {
            field = value.coerceIn(-1f, 1f)
            markUniformsDirty()
            invalidate()
        }

    @Volatile var contrast: Float = contrast
        set(value) {
            field = value.coerceIn(0f, 3f)
            markUniformsDirty()
            invalidate()
        }

    override val active: Boolean get() = enabled && (brightness != 0f || contrast != 1f)
    override val code: String get() = FRAGMENT

    override fun packUniforms(buffer: ByteBuffer) {
        packBrightnessContrast(buffer, brightness, contrast)
    }

    companion object {
        const val FRAGMENT = """
struct Params {
    brightness: f32,
    contrast: f32,
    _pad0: f32,
    _pad1: f32,
}
@group(0) @binding(0) var<uniform> params: Params;
@group(0) @binding(1) var src: texture_2d<f32>;

@fragment
fn fs_main(in: VertexOutput) -> @location(0) vec4<f32> {
    let texel = textureLoad(src, vec2<i32>(in.position.xy), 0);
    if (texel.a <= 0.0) { return texel; }
    let c = texel.rgb / texel.a;
    let adjusted = (c - 0.5) * params.contrast + 0.5 + params.brightness;
    let clamped = clamp(adjusted, vec3<f32>(0.0), vec3<f32>(1.0));
    return vec4<f32>(clamped * texel.a, texel.a);
}
"""
    }
}
