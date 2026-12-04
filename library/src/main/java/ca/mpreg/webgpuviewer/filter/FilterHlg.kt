package ca.mpreg.webgpuviewer.filter

import java.nio.ByteBuffer

class FilterHlg(
    exposure: Float = 0f,
    gamma: Float = 1f,
) : FilterUniform16() {
    @Volatile var exposure: Float = exposure
        set(value) {
            field = value.coerceIn(-4f, 4f)
            markUniformsDirty()
            invalidate()
        }

    @Volatile var gamma: Float = gamma
        set(value) {
            field = value.coerceIn(0.5f, 3f)
            markUniformsDirty()
            invalidate()
        }

    override val active: Boolean get() = enabled && (exposure != 0f || gamma != 1f)
    override val code: String get() = FRAGMENT
    override fun packUniforms(buffer: ByteBuffer) {
        packHlg(buffer, exposure, gamma)
    }

    companion object {
        const val FRAGMENT = """
struct Params { exposure: f32, gamma: f32, _pad0: f32, _pad1: f32, }
@group(0) @binding(0) var<uniform> params: Params;
@group(0) @binding(1) var src: texture_2d<f32>;
@fragment
fn fs_main(in: VertexOutput) -> @location(0) vec4<f32> {
    let texel = textureLoad(src, vec2<i32>(in.position.xy), 0);
    if (texel.a <= 0.0) { return texel; }
    let c = texel.rgb / texel.a;
    let ev = pow(2.0, params.exposure);
    let lin = c * ev;
    let oetf = pow(clamp(lin, vec3<f32>(0.0), vec3<f32>(10.0)) / 12.0, vec3<f32>(1.0 / params.gamma));
    let hlg = clamp(oetf, vec3<f32>(0.0), vec3<f32>(1.0));
    return vec4<f32>(hlg * texel.a, texel.a);
}
"""
    }
}
