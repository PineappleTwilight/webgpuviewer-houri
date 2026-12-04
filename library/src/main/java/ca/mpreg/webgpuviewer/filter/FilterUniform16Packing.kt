package ca.mpreg.webgpuviewer.filter

import java.nio.ByteBuffer

internal const val FILTER_UNIFORM_BYTES = 16

/** Clear, write the filter's leading floats, zero-pad to 16 bytes, then flip for the GPU write. */
internal inline fun packFilterUniform16(buffer: ByteBuffer, writeValues: ByteBuffer.() -> Unit) {
    buffer.clear()
    buffer.writeValues()
    while (buffer.position() < FILTER_UNIFORM_BYTES) buffer.putFloat(0f)
    buffer.flip()
}

internal fun packBrightnessContrast(buffer: ByteBuffer, brightness: Float, contrast: Float) =
    packFilterUniform16(buffer) {
        putFloat(brightness)
        putFloat(contrast)
    }

internal fun packGrayscale(buffer: ByteBuffer, saturation: Float) =
    packFilterUniform16(buffer) {
        putFloat(saturation)
    }

internal fun packHlg(buffer: ByteBuffer, exposure: Float, gamma: Float) =
    packFilterUniform16(buffer) {
        putFloat(exposure)
        putFloat(gamma)
    }

internal fun packSharpen(buffer: ByteBuffer, amount: Float) =
    packFilterUniform16(buffer) {
        putFloat(amount)
    }
