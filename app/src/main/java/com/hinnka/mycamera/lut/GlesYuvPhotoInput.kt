package com.hinnka.mycamera.lut

import android.graphics.ImageFormat
import android.graphics.Rect
import android.hardware.DataSpace
import android.opengl.GLES11Ext.GL_TEXTURE_EXTERNAL_OES
import android.opengl.GLES30.*
import android.opengl.GLES31
import android.os.Build
import com.hinnka.mycamera.camera.AspectRatio
import com.hinnka.mycamera.model.SafeImage
import com.hinnka.mycamera.processor.GlesComputeWorkGroup
import com.hinnka.mycamera.processor.GlesGpuCompletion
import com.hinnka.mycamera.processor.GlesYuvHardwareBufferInput
import com.hinnka.mycamera.utils.BitmapUtils
import com.hinnka.mycamera.utils.LargeDirectBuffer
import com.hinnka.mycamera.utils.PLog
import com.hinnka.mycamera.utils.YuvProcessor
import java.nio.ByteBuffer

/** The CPU fallback consumes the same coefficients as the shaders. */
internal class GlesYuvColorContract(format: Int, val dataSpace: Int) {
    val isP010 = format == ImageFormat.YCBCR_P010
    private val standard = if (Build.VERSION.SDK_INT >= 33) DataSpace.getStandard(dataSpace) else 0
    private val limited = Build.VERSION.SDK_INT >= 33 && DataSpace.getRange(dataSpace) == DataSpace.RANGE_LIMITED
    private val primaries = when (standard) {
        DataSpace.STANDARD_BT601_625, DataSpace.STANDARD_BT601_525 -> 0.299f to 0.114f
        DataSpace.STANDARD_BT709 -> 0.2126f to 0.0722f
        DataSpace.STANDARD_BT2020, DataSpace.STANDARD_BT2020_CONSTANT_LUMINANCE -> 0.2627f to 0.0593f
        else -> if (isP010) 0.2627f to 0.0593f else 0.299f to 0.114f
    }

    val codeMax = if (isP010) 1023f else 255f
    private val codeScale = if (isP010) 4f else 1f
    private val yScale = if (limited) codeMax / (219f * codeScale) else 1f
    private val chromaScale = if (limited) codeMax / (224f * codeScale) else 1f
    val offset = floatArrayOf(if (limited) 16f * codeScale / codeMax else 0f, 128f * codeScale / codeMax, 128f * codeScale / codeMax)
    val matrix: FloatArray
        get() {
            val (kr, kb) = primaries
            val kg = 1f - kr - kb
            val red = 2f * (1f - kr) * chromaScale
            val blue = 2f * (1f - kb) * chromaScale
            return floatArrayOf(yScale, yScale, yScale, 0f, -kb * blue / kg, blue, red, -kr * red / kg, 0f)
        }

    fun describe() = "dataSpace=$dataSpace standard=$standard limited=$limited p010=$isP010"

    companion object {
        fun dataSpace(image: android.media.Image): Int = if (Build.VERSION.SDK_INT >= 33) image.dataSpace else 0
    }
}

/** Runs entirely on LutImageProcessor's GL thread. All imports survive until final readback. */
internal class GlesYuvPhotoInput {
    data class Geometry(val width: Int, val height: Int, val x: Int, val y: Int, val rotation: Int, val mirror: Boolean)
    data class Target(val texture: Int, val framebuffer: Int, val width: Int, val height: Int)

    private val hardware = GlesYuvHardwareBufferInput()
    private var externalUsable = hardware.isSupported()
    private val maxTextureSize = capability(GL_MAX_TEXTURE_SIZE)
    private val gl31 = capability(GL_MAJOR_VERSION) > 3 || capability(GL_MINOR_VERSION) >= 1
    private var hasCompute = gl31 && capability(GLES31.GL_MAX_IMAGE_UNITS) >= 2 &&
        capability(GLES31.GL_MAX_COMPUTE_IMAGE_UNIFORMS) >= 2 &&
        capability(GLES31.GL_MAX_COMPUTE_WORK_GROUP_INVOCATIONS) >= 64
    private val programs = mutableMapOf<String, Int>()
    private val loggedPaths = mutableSetOf<Pair<Int, String>>()
    private var intermediate: Target? = null
    private var layerTarget: Target? = null
    private var p010FragmentValidated = false

    init {
        PLog.i(TAG, "GL vendor=${glGetString(GL_VENDOR)} renderer=${glGetString(GL_RENDERER)} version=${glGetString(GL_VERSION)} " +
            "maxTexture=$maxTextureSize external=$externalUsable compute=$hasCompute")
        if (gl31) {
            val groupSize = IntArray(3) { axis ->
                IntArray(1).also { GLES31.glGetIntegeri_v(GLES31.GL_MAX_COMPUTE_WORK_GROUP_SIZE, axis, it, 0) }[0]
            }
            val invocations = capability(GLES31.GL_MAX_COMPUTE_WORK_GROUP_INVOCATIONS)
            hasCompute = hasCompute && groupSize[0] >= GlesComputeWorkGroup.IMAGE_TILE_SIZE &&
                groupSize[1] >= GlesComputeWorkGroup.IMAGE_TILE_SIZE
            PLog.i(TAG, "computeWorkGroup=${groupSize.contentToString()} invocations=$invocations " +
                "ssboBindings=${capability(GLES31.GL_MAX_SHADER_STORAGE_BUFFER_BINDINGS)} " +
                "imageUnits=${capability(GLES31.GL_MAX_IMAGE_UNITS)}")
        }
    }

    fun geometry(image: SafeImage, aspectRatio: AspectRatio?, rotation: Int, mirror: Boolean): Geometry {
        val normalizedRotation = ((rotation % 360) + 360) % 360
        val rect: Rect = BitmapUtils.calculateProcessedRect(image.width, image.height, aspectRatio, null, normalizedRotation)
        val swapped = normalizedRotation == 90 || normalizedRotation == 270
        val rotatedWidth = if (swapped) image.height else image.width
        val rotatedHeight = if (swapped) image.width else image.height
        check(maxOf(image.width, image.height, rect.width(), rect.height()) <= maxTextureSize)
        return Geometry(rect.width(), rect.height(), (rotatedWidth - rect.width()) / 4 * 2,
            (rotatedHeight - rect.height()) / 4 * 2, normalizedRotation, mirror)
    }

    fun floatTarget(size: Geometry, second: Boolean = false): Target {
        val existing = if (second) layerTarget else intermediate
        if (existing?.width == size.width && existing.height == size.height) return existing
        if (second) layerTarget = null else intermediate = null
        existing?.let(::deleteTarget)
        return createTarget(size.width, size.height, GL_RGBA16F).also {
            if (second) layerTarget = it else intermediate = it
        }
    }

    fun draw(image: SafeImage, size: Geometry, framebuffer: Int) {
        val color = GlesYuvColorContract(image.format, GlesYuvColorContract.dataSpace(image.image))
        if (externalUsable) {
            try {
                val program = graphics("HWBUF", EXTERNAL_DECLARATIONS, EXTERNAL_SAMPLE, external = true)
                val texture = hardware.import(image)
                if (texture != 0) {
                    try {
                        glActiveTexture(GL_TEXTURE0)
                        glBindTexture(GL_TEXTURE_EXTERNAL_OES, texture)
                        glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MIN_FILTER, GL_LINEAR)
                        glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MAG_FILTER, GL_LINEAR)
                        setupDraw(program, framebuffer, image.width, image.height, size, color)
                        glUniform1i(uniform(program, "uInput"), 0)
                        glUniform1i(uniform(program, "uP010"), if (color.isP010) 1 else 0)
                        drawTriangle()
                        checkError("HWBUF draw")
                    } finally {
                        glActiveTexture(GL_TEXTURE0)
                        glBindTexture(GL_TEXTURE_EXTERNAL_OES, 0)
                    }
                    barrier()
                    logPath(image, color, "HWBUF")
                    return
                }
            } catch (error: RuntimeException) {
                PLog.w(TAG, "YUV hardware input unavailable, using planes", error)
                finishImports(readbackComplete = false)
                clearErrors()
            }
            externalUsable = false
        }
        try {
            drawPlanes(image, size, framebuffer, color)
        } catch (error: RuntimeException) {
            if (!color.isP010 || !hasCompute) throw error
            PLog.w(TAG, "P010 compute path unavailable, testing integer-sampler fallback", error)
            hasCompute = false
            clearErrors()
            drawPlanes(image, size, framebuffer, color)
        }
        barrier()
        logPath(image, color, "PLANE")
    }

    fun barrier() {
        glBindFramebuffer(GL_FRAMEBUFFER, 0)
        if (gl31) GLES31.glMemoryBarrier(
            GLES31.GL_FRAMEBUFFER_BARRIER_BIT or GLES31.GL_TEXTURE_FETCH_BARRIER_BIT or
                GLES31.GL_SHADER_IMAGE_ACCESS_BARRIER_BIT,
        )
    }

    fun finishImports(readbackComplete: Boolean) {
        if (!hardware.hasImports) return
        if (!readbackComplete) {
            try {
                GlesGpuCompletion.awaitSubmittedWork("YUV photo import", ::checkError)
            } catch (_: RuntimeException) {
                glFinish()
            }
        }
        hardware.release()
    }

    fun release() {
        finishImports(readbackComplete = false)
        intermediate?.let(::deleteTarget)
        layerTarget?.let(::deleteTarget)
        intermediate = null
        layerTarget = null
        programs.values.forEach(::glDeleteProgram)
        programs.clear()
    }

    private fun drawPlanes(image: SafeImage, size: Geometry, framebuffer: Int, color: GlesYuvColorContract) {
        val packedP010 = color.isP010 && hasCompute
        val rawP010 = color.isP010 && !packedP010
        if (rawP010 && !p010FragmentValidated) validateP010Fragment()
        val planes = image.planes
        check(planes.size >= 3) { "Missing YUV planes" }
        val cw = (image.width + 1) / 2
        val ch = (image.height + 1) / 2
        val interleaved = if (color.isP010) null else interleavedChroma(planes[1], planes[2], cw, ch)
        val program = when {
            rawP010 -> graphics("P010 GLES30", P010_DECLARATIONS, P010_SAMPLE)
            packedP010 -> graphics("P010 packed planes", PACKED_P010_DECLARATIONS, P010_SAMPLE)
            interleaved != null -> graphics("interleaved planes", INTERLEAVED_DECLARATIONS, INTERLEAVED_SAMPLE)
            else -> graphics("float planes", PLANE_DECLARATIONS, PLANE_SAMPLE)
        }
        val textures = IntArray(if (interleaved == null) 3 else 2)
        glGenTextures(textures.size, textures, 0)
        try {
            if (interleaved == null) {
                for (index in textures.indices) {
                    val w = if (index == 0) image.width else cw
                    val h = if (index == 0) image.height else ch
                    if (packedP010) convertP010(planes[index], textures[index], w, h)
                    else uploadPlane(planes[index], textures[index], w, h, rawP010)
                }
            } else {
                uploadPlane(planes[0], textures[0], image.width, image.height, p010 = false)
                glActiveTexture(GL_TEXTURE0)
                allocateTexture(textures[1], cw, ch, GL_RG8, linear = true)
                upload(cw, ch, GL_RG, GL_UNSIGNED_BYTE, planes[1].rowStride / 2, interleaved.first)
            }
            setupDraw(program, framebuffer, image.width, image.height, size, color)
            val names = if (interleaved == null) listOf("uY", "uCb", "uCr") else listOf("uY", "uChroma")
            for ((unit, name) in names.withIndex()) {
                glActiveTexture(GL_TEXTURE0 + unit)
                glBindTexture(GL_TEXTURE_2D, textures[unit])
                glUniform1i(uniform(program, name), unit)
            }
            if (interleaved != null) glUniform1i(uniform(program, "uSwapChroma"), if (interleaved.second) 1 else 0)
            glUniform2i(uniform(program, "uChromaSize"), cw, ch)
            drawTriangle()
            checkError("plane draw")
        } finally {
            for (unit in textures.indices) {
                glActiveTexture(GL_TEXTURE0 + unit)
                glBindTexture(GL_TEXTURE_2D, 0)
            }
            glActiveTexture(GL_TEXTURE0)
            glDeleteTextures(textures.size, textures, 0)
        }
    }

    private fun interleavedChroma(
        cb: SafeImage.Plane,
        cr: SafeImage.Plane,
        w: Int,
        h: Int,
    ): Pair<ByteBuffer, Boolean>? {
        if (cb.pixelStride != 2 || cr.pixelStride != 2 || cb.rowStride != cr.rowStride ||
            cb.rowStride % 2 != 0 || cb.rowStride < w * 2
        ) return null
        val u = cb.buffer.duplicate().apply { position(0) }
        val v = cr.buffer.duplicate().apply { position(0) }
        val order = YuvProcessor.interleavedChromaOrder(u, v)
        if (order == 0) return null
        val first = if (order < 0) v else u
        val requiredBytes = (h - 1L) * cb.rowStride + w * 2L
        return if (requiredBytes <= first.limit()) first to (order < 0) else null
    }

    private fun uploadPlane(plane: SafeImage.Plane, texture: Int, w: Int, h: Int, p010: Boolean) {
        val bytes = if (p010) 2 else 1
        val storage = if (p010) GL_R16UI else GL_R8
        val format = if (p010) GL_RED_INTEGER else GL_RED
        val type = if (p010) GL_UNSIGNED_SHORT else GL_UNSIGNED_BYTE
        val buffer = plane.buffer.duplicate().apply { position(0) }
        check((h - 1L) * plane.rowStride + (w - 1L) * plane.pixelStride + bytes <= buffer.limit())
        val direct = plane.pixelStride == bytes && plane.rowStride % bytes == 0
        val packed = if (direct) null else checkNotNull(LargeDirectBuffer.allocate(w.toLong() * h * bytes, "photo YUV plane"))
        try {
            if (packed != null) {
                for (y in 0 until h) {
                    for (x in 0 until w) {
                        val offset = y * plane.rowStride + x * plane.pixelStride
                        for (byte in 0 until bytes) packed.put(buffer.get(offset + byte))
                    }
                }
                packed.flip()
            }
            glActiveTexture(GL_TEXTURE0)
            allocateTexture(texture, w, h, storage, linear = !p010)
            upload(w, h, format, type, if (direct) plane.rowStride / bytes else w, packed ?: buffer)
            checkError("upload plane storage=$storage")
        } finally {
            LargeDirectBuffer.free(packed)
        }
    }

    private fun convertP010(plane: SafeImage.Plane, output: Int, w: Int, h: Int) {
        // RGBA16UI is a legal imageLoad format. Pack four adjacent samples per texel
        // to keep the staging footprint close to that of the original 16-bit plane.
        val packedWidth = (w + 3) / 4
        val buffer = plane.buffer.duplicate().apply { position(0) }
        check((h - 1L) * plane.rowStride + (w - 1L) * plane.pixelStride + 2 <= buffer.limit())
        val direct = w % 4 == 0 && plane.pixelStride == 2 && plane.rowStride % 8 == 0
        val packed = if (direct) null else checkNotNull(
            LargeDirectBuffer.allocate(packedWidth.toLong() * h * 8, "P010 compute staging"),
        )
        val textures = IntArray(1)
        glGenTextures(1, textures, 0)
        try {
            if (packed != null) {
                for (y in 0 until h) {
                    for (x in 0 until packedWidth * 4) {
                        val offset = y * plane.rowStride + minOf(x, w - 1) * plane.pixelStride
                        packed.put(buffer.get(offset)).put(buffer.get(offset + 1))
                    }
                }
                packed.flip()
            }
            glActiveTexture(GL_TEXTURE0)
            allocateTexture(textures[0], packedWidth, h, GL_RGBA16UI, linear = false)
            upload(packedWidth, h, GL_RGBA_INTEGER, GL_UNSIGNED_SHORT,
                if (direct) plane.rowStride / 8 else packedWidth, packed ?: buffer)
            // Keep the four samples packed in the float texture too. GLES 3.1 does not
            // expose r16f/rg16f imageStore formats, and unpacking would quadruple memory.
            allocateTexture(output, packedWidth, h, GL_RGBA16F, linear = false)
            val program = programs.getOrPut("P010 compute") {
                GlesComputeWorkGroup.requireBaselineCompatible(P010_COMPUTE, "P010 photo")
                link("P010 compute", GLES31.GL_COMPUTE_SHADER to P010_COMPUTE)
            }
            glUseProgram(program)
            glUniform2i(uniform(program, "uSize"), packedWidth, h)
            GLES31.glBindImageTexture(0, textures[0], 0, false, 0, GLES31.GL_READ_ONLY, GL_RGBA16UI)
            GLES31.glBindImageTexture(1, output, 0, false, 0, GLES31.GL_WRITE_ONLY, GL_RGBA16F)
            GLES31.glDispatchCompute(GlesComputeWorkGroup.imageGroupCount(packedWidth), GlesComputeWorkGroup.imageGroupCount(h), 1)
            GLES31.glMemoryBarrier(GLES31.GL_TEXTURE_FETCH_BARRIER_BIT or GLES31.GL_SHADER_IMAGE_ACCESS_BARRIER_BIT)
            checkError("P010 compute RGBA16UI readonly binding 0 / RGBA16F writeonly binding 1")
        } finally {
            GLES31.glBindImageTexture(0, 0, 0, false, 0, GLES31.GL_READ_ONLY, GL_RGBA16UI)
            GLES31.glBindImageTexture(1, 0, 0, false, 0, GLES31.GL_WRITE_ONLY, GL_RGBA16F)
            glDeleteTextures(1, textures, 0)
            LargeDirectBuffer.free(packed)
        }
    }

    private fun validateP010Fragment() {
        // Probe the actual integer sampler conversion at zero, adjacent codes and
        // the FP16 overflow boundary, including dirty low bits as seen in real buffers.
        val words = intArrayOf(0, 64, 16320, 16384, 16448, 65472, 65504, 65505, 65535)
        val width = words.size
        val target = createTarget(width, 1, GL_RGBA8)
        val textures = IntArray(1)
        glGenTextures(1, textures, 0)
        try {
            val input = ByteBuffer.allocateDirect(width * 2).order(java.nio.ByteOrder.nativeOrder())
            words.forEach { input.putShort(it.toShort()) }
            input.flip()
            val expected = words.joinToString(", ") { "${it shr 6}.0" }
            val program = graphics("P010 GLES30 probe", P010_DECLARATIONS, """
                float value = code(uY, p);
                const float expected[$width] = float[$width]($expected);
                bool valid = !isnan(value) && !isinf(value) &&
                    abs(value - expected[p.x] / 1023.0) < 0.0002;
                oColor = vec4(valid ? 1.0 : 0.0);
                return;
            """.trimIndent())
            glActiveTexture(GL_TEXTURE0)
            allocateTexture(textures[0], width, 1, GL_R16UI, linear = false)
            upload(width, 1, GL_RED_INTEGER, GL_UNSIGNED_SHORT, width, input)
            setupDraw(program, target.framebuffer, width, 1, Geometry(width, 1, 0, 0, 0, false),
                GlesYuvColorContract(ImageFormat.YCBCR_P010, 0))
            glUniform1i(uniform(program, "uY"), 0)
            drawTriangle()
            val output = ByteBuffer.allocateDirect(width * 4)
            glBindBuffer(GL_PIXEL_PACK_BUFFER, 0)
            glReadPixels(0, 0, width, 1, GL_RGBA, GL_UNSIGNED_BYTE, output)
            checkError("P010 GLES30 probe")
            check(words.indices.all { output.get(it * 4) == 0xff.toByte() }) { "P010 sampler conversion failed" }
            p010FragmentValidated = true
        } finally {
            glBindTexture(GL_TEXTURE_2D, 0)
            glDeleteTextures(1, textures, 0)
            deleteTarget(target)
        }
    }

    private fun setupDraw(program: Int, framebuffer: Int, w: Int, h: Int, size: Geometry, color: GlesYuvColorContract) {
        glUseProgram(program)
        glBindFramebuffer(GL_FRAMEBUFFER, framebuffer)
        check(glCheckFramebufferStatus(GL_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE) { "YUV framebuffer incomplete" }
        glViewport(0, 0, size.width, size.height)
        glUniform2i(uniform(program, "uInputSize"), w, h)
        glUniform1i(uniform(program, "uOutputWidth"), size.width)
        glUniform2i(uniform(program, "uCropOrigin"), size.x, size.y)
        glUniform1i(uniform(program, "uRotation"), size.rotation)
        glUniform1i(uniform(program, "uMirrorHorizontal"), if (size.mirror) 1 else 0)
        glUniformMatrix3fv(uniform(program, "uYuvToRgb"), 1, false, color.matrix, 0)
        glUniform3fv(uniform(program, "uYuvOffset"), 1, color.offset, 0)
    }

    private fun createTarget(w: Int, h: Int, format: Int): Target {
        val ids = IntArray(2)
        glGenTextures(1, ids, 0)
        glGenFramebuffers(1, ids, 1)
        val target = Target(ids[0], ids[1], w, h)
        try {
            glActiveTexture(GL_TEXTURE0)
            allocateTexture(target.texture, w, h, format, linear = true)
            glBindFramebuffer(GL_FRAMEBUFFER, target.framebuffer)
            glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, target.texture, 0)
            checkError("attach YUV target storage=$format")
            check(glCheckFramebufferStatus(GL_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE) { "Unsupported YUV target format $format" }
            return target
        } catch (error: RuntimeException) {
            deleteTarget(target)
            throw error
        } finally {
            glBindFramebuffer(GL_FRAMEBUFFER, 0)
        }
    }

    private fun deleteTarget(target: Target) {
        glDeleteFramebuffers(1, intArrayOf(target.framebuffer), 0)
        glDeleteTextures(1, intArrayOf(target.texture), 0)
    }

    private fun allocateTexture(texture: Int, w: Int, h: Int, format: Int, linear: Boolean) {
        glBindTexture(GL_TEXTURE_2D, texture)
        glTexStorage2D(GL_TEXTURE_2D, 1, format, w, h)
        val filter = if (linear) GL_LINEAR else GL_NEAREST
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, filter)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, filter)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
    }

    private fun upload(w: Int, h: Int, format: Int, type: Int, rowLength: Int, buffer: ByteBuffer) {
        glBindBuffer(GL_PIXEL_UNPACK_BUFFER, 0)
        glPixelStorei(GL_UNPACK_ALIGNMENT, 1)
        glPixelStorei(GL_UNPACK_ROW_LENGTH, rowLength)
        try {
            glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, w, h, format, type, buffer)
        } finally {
            glPixelStorei(GL_UNPACK_ROW_LENGTH, 0)
            glPixelStorei(GL_UNPACK_ALIGNMENT, 4)
        }
    }

    private fun graphics(name: String, declarations: String, sample: String, external: Boolean = false): Int =
        programs.getOrPut(name) {
            val extension = if (external) "#extension GL_EXT_YUV_target : require\n" else ""
            val source = "#version 300 es\n" + extension + PRECISION + "\n" + declarations + "\n" +
                GEOMETRY + "\nvoid main() {\nvec3 yuv = vec3(0.0);\nivec2 p = sourcePixel();\n" +
                sample + "\noColor = vec4(clamp(uYuvToRgb * (yuv - uYuvOffset), 0.0, 1.0), 1.0);\n}"
            link(name, GL_VERTEX_SHADER to VERTEX, GL_FRAGMENT_SHADER to source)
        }

    private fun link(name: String, vararg sources: Pair<Int, String>): Int {
        val program = glCreateProgram()
        check(program != 0) { "Unable to create $name program" }
        try {
            for ((type, source) in sources) {
                check(source.startsWith("#version "))
                val shader = glCreateShader(type)
                check(shader != 0) { "Unable to create $name shader $type" }
                try {
                    glShaderSource(shader, source)
                    glCompileShader(shader)
                    val status = IntArray(1)
                    glGetShaderiv(shader, GL_COMPILE_STATUS, status, 0)
                    check(status[0] == GL_TRUE) { "$name shader $type: ${glGetShaderInfoLog(shader)}" }
                    glAttachShader(program, shader)
                } finally {
                    glDeleteShader(shader)
                }
            }
            glLinkProgram(program)
            val status = IntArray(1)
            glGetProgramiv(program, GL_LINK_STATUS, status, 0)
            check(status[0] == GL_TRUE) { "$name link: ${glGetProgramInfoLog(program)}" }
            return program
        } catch (error: RuntimeException) {
            glDeleteProgram(program)
            throw error
        }
    }

    private fun drawTriangle() {
        glDisable(GL_BLEND)
        glDisable(GL_SCISSOR_TEST)
        glDrawArrays(GL_TRIANGLES, 0, 3)
    }

    private fun logPath(image: SafeImage, color: GlesYuvColorContract, path: String) {
        if (loggedPaths.add(image.format to path)) PLog.i(TAG, "format=${image.format} ${color.describe()} path=$path")
    }

    companion object {
        private const val TAG = "GlesYuvPhotoInput"
        private fun uniform(program: Int, name: String) = glGetUniformLocation(program, name)
        private fun capability(parameter: Int): Int = IntArray(1).also { glGetIntegerv(parameter, it, 0) }[0]

        fun checkError(label: String) {
            val error = glGetError()
            check(error == GL_NO_ERROR) { "$label GL error 0x${error.toString(16)} (${glGetString(GL_VERSION)})" }
        }

        fun clearErrors() {
            repeat(16) {
                if (glGetError() == GL_NO_ERROR) return
            }
            error("Unable to clear YUV renderer GL errors")
        }

        private val VERTEX = """
            #version 300 es
            precision highp float;
            precision highp int;
            void main() {
                vec2 p = vec2(float((gl_VertexID << 1) & 2), float(gl_VertexID & 2));
                gl_Position = vec4(p * 2.0 - 1.0, 0.0, 1.0);
            }
        """.trimIndent()

        private val PRECISION = """
            precision highp float;
            precision highp int;
            precision highp sampler2D;
        """.trimIndent()

        private val GEOMETRY = """
            uniform ivec2 uInputSize;
            uniform ivec2 uCropOrigin;
            uniform int uOutputWidth;
            uniform int uRotation;
            uniform int uMirrorHorizontal;
            uniform mat3 uYuvToRgb;
            uniform vec3 uYuvOffset;
            out vec4 oColor;

            ivec2 sourcePixel() {
                ivec2 p = ivec2(gl_FragCoord.xy);
                if (uMirrorHorizontal != 0) p.x = uOutputWidth - 1 - p.x;
                p += uCropOrigin;
                if (uRotation == 90) return ivec2(p.y, uInputSize.y - 1 - p.x);
                if (uRotation == 180) return uInputSize - 1 - p;
                if (uRotation == 270) return ivec2(uInputSize.x - 1 - p.y, p.x);
                return p;
            }
        """.trimIndent()

        private val EXTERNAL_DECLARATIONS = """
            uniform highp __samplerExternal2DY2YEXT uInput;
            uniform int uP010;
        """.trimIndent()

        private val EXTERNAL_SAMPLE = """
            yuv = texture(uInput, (vec2(p) + 0.5) / vec2(uInputSize)).rgb;
            if (uP010 != 0) yuv = floor(yuv * 1023.0 + 0.5) / 1023.0;
        """.trimIndent()

        private val PLANE_DECLARATIONS = """
            uniform sampler2D uY;
            uniform sampler2D uCb;
            uniform sampler2D uCr;
            uniform ivec2 uChromaSize;
        """.trimIndent()

        private val PLANE_SAMPLE = """
            vec2 uv = ((vec2(p) - 0.5) * 0.5 + 0.5) / vec2(uChromaSize);
            yuv = vec3(texelFetch(uY, p, 0).r, texture(uCb, uv).r, texture(uCr, uv).r);
        """.trimIndent()

        private val INTERLEAVED_DECLARATIONS = """
            uniform sampler2D uY;
            uniform sampler2D uChroma;
            uniform ivec2 uChromaSize;
            uniform int uSwapChroma;
        """.trimIndent()

        private val INTERLEAVED_SAMPLE = """
            vec2 uv = ((vec2(p) - 0.5) * 0.5 + 0.5) / vec2(uChromaSize);
            vec2 cbcr = texture(uChroma, uv).rg;
            yuv = vec3(texelFetch(uY, p, 0).r, uSwapChroma != 0 ? cbcr.gr : cbcr);
        """.trimIndent()

        private fun p010Declarations(sampler: String, code: String) = """
            precision highp $sampler;
            uniform $sampler uY;
            uniform $sampler uCb;
            uniform $sampler uCr;
            uniform ivec2 uChromaSize;

            float code($sampler plane, ivec2 p) {
                return $code;
            }

            float chroma($sampler plane, vec2 p) {
                vec2 uv = clamp(p, vec2(0.0), vec2(uChromaSize - 1));
                ivec2 a = ivec2(uv);
                ivec2 b = min(a + 1, uChromaSize - 1);
                vec2 t = fract(uv);
                return mix(mix(code(plane, a), code(plane, ivec2(b.x, a.y)), t.x),
                           mix(code(plane, ivec2(a.x, b.y)), code(plane, b), t.x), t.y);
            }
        """.trimIndent()

        private val P010_DECLARATIONS =
            p010Declarations("usampler2D", "float(texelFetch(plane, p, 0).r >> 6u) / 1023.0")

        private val PACKED_P010_DECLARATIONS =
            p010Declarations("sampler2D", "texelFetch(plane, ivec2(p.x / 4, p.y), 0)[p.x % 4]")

        private val P010_SAMPLE = """
            vec2 uv = (vec2(p) - 0.5) * 0.5;
            yuv = vec3(code(uY, p), chroma(uCb, uv), chroma(uCr, uv));
        """.trimIndent()

        private val P010_COMPUTE = """
            #version 310 es
            precision highp float;
            precision highp int;
            layout(local_size_x = ${GlesComputeWorkGroup.IMAGE_TILE_SIZE}, local_size_y = ${GlesComputeWorkGroup.IMAGE_TILE_SIZE}) in;
            layout(rgba16ui, binding = 0) readonly uniform highp uimage2D uCodes;
            layout(rgba16f, binding = 1) writeonly uniform highp image2D uPlane;
            uniform ivec2 uSize;

            void main() {
                ivec2 p = ivec2(gl_GlobalInvocationID.xy);
                if (any(greaterThanEqual(p, uSize))) return;
                uvec4 codes = imageLoad(uCodes, p);
                imageStore(uPlane, p, vec4(codes >> 6u) / 1023.0);
            }
        """.trimIndent()
    }
}
