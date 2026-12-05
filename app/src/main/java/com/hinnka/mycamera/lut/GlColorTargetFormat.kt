package com.hinnka.mycamera.lut

import android.hardware.HardwareBuffer
import android.opengl.GLES30
import com.hinnka.mycamera.utils.PLog

internal enum class GlColorTargetFormat(val internalFormat: Int, val type: Int, val hardwareFormat: Int) {
    RGBA8(GLES30.GL_RGBA8, GLES30.GL_UNSIGNED_BYTE, HardwareBuffer.RGBA_8888),
    RGB10_A2(GLES30.GL_RGB10_A2, GLES30.GL_UNSIGNED_INT_2_10_10_10_REV, HardwareBuffer.RGBA_1010102),
    RGBA16F(GLES30.GL_RGBA16F, GLES30.GL_HALF_FLOAT, HardwareBuffer.RGBA_FP16),
}

/** Probe on the owning GL context before allocating video targets. */
internal class GlColorTargetCapabilities private constructor(val rgb10: Boolean, val float16: Boolean) {
    fun target(prefer10Bit: Boolean): GlColorTargetFormat = when {
        prefer10Bit && rgb10 -> GlColorTargetFormat.RGB10_A2
        prefer10Bit && float16 -> GlColorTargetFormat.RGBA16F
        else -> GlColorTargetFormat.RGBA8
    }

    fun floatWorkTarget(): GlColorTargetFormat =
        if (float16) GlColorTargetFormat.RGBA16F else target(prefer10Bit = true)

    companion object {
        fun probe(): GlColorTargetCapabilities {
            val count = IntArray(1)
            GLES30.glGetIntegerv(GLES30.GL_NUM_EXTENSIONS, count, 0)
            val halfFloat = (0 until count[0]).any {
                val name = GLES30.glGetStringi(GLES30.GL_EXTENSIONS, it)
                name == "GL_EXT_color_buffer_float" || name == "GL_EXT_color_buffer_half_float"
            }
            val rgb10 = probeFormat(GlColorTargetFormat.RGB10_A2)
            val float16 = halfFloat && probeFormat(GlColorTargetFormat.RGBA16F)
            PLog.i("GlColorTargetFormat", "${GLES30.glGetString(GLES30.GL_VENDOR)} " +
                "${GLES30.glGetString(GLES30.GL_RENDERER)} ${GLES30.glGetString(GLES30.GL_VERSION)}: " +
                "float extension=$halfFloat, RGB10_A2=$rgb10, RGBA16F=$float16")
            return GlColorTargetCapabilities(rgb10, float16)
        }

        private fun probeFormat(format: GlColorTargetFormat): Boolean {
            val ids = IntArray(2)
            val bindings = IntArray(3)
            GLES30.glGetIntegerv(GLES30.GL_TEXTURE_BINDING_2D, bindings, 0)
            GLES30.glGetIntegerv(GLES30.GL_DRAW_FRAMEBUFFER_BINDING, bindings, 1)
            GLES30.glGetIntegerv(GLES30.GL_READ_FRAMEBUFFER_BINDING, bindings, 2)
            GLES30.glGenTextures(1, ids, 0)
            GLES30.glGenFramebuffers(1, ids, 1)
            try {
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, ids[0])
                GLES30.glTexStorage2D(GLES30.GL_TEXTURE_2D, 1, format.internalFormat, 16, 16)
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, ids[1])
                GLES30.glFramebufferTexture2D(
                    GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, ids[0], 0,
                )
                val status = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER)
                val error = GLES30.glGetError()
                return ids.all { it != 0 } && status == GLES30.GL_FRAMEBUFFER_COMPLETE && error == GLES30.GL_NO_ERROR
            } finally {
                GLES30.glDeleteFramebuffers(1, ids, 1)
                GLES30.glDeleteTextures(1, ids, 0)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, bindings[0])
                GLES30.glBindFramebuffer(GLES30.GL_DRAW_FRAMEBUFFER, bindings[1])
                GLES30.glBindFramebuffer(GLES30.GL_READ_FRAMEBUFFER, bindings[2])
            }
        }
    }
}
