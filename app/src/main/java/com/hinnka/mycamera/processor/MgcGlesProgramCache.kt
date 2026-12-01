package com.hinnka.mycamera.processor

import android.opengl.EGL14
import android.opengl.EGLContext
import android.opengl.GLES30
import android.opengl.GLES31
import com.hinnka.mycamera.utils.PLog

/**
 * Context-scoped GLES program cache for persistent background EGL contexts (such as
 * [com.hinnka.mycamera.raw.RawDemosaicProcessor]'s persistent context).
 *
 * Only contexts explicitly registered via [registerPersistentContext] are cached; ephemeral
 * standalone contexts compile and delete programs locally without retaining entries here.
 */
internal object MgcGlesProgramCache {
    private const val TAG = "MgcGlesProgramCache"

    private data class ProgramKey(
        val type: Int,
        val vertexSource: String?,
        val primarySource: String,
    )

    internal data class CachedProgram(
        val program: Int,
        val isCached: Boolean,
    )

    private const val TYPE_GRAPHICS = 1
    private const val TYPE_COMPUTE = 2

    private val lock = Any()
    private val contexts = HashMap<Long, HashMap<ProgramKey, Int>>()

    fun registerPersistentContext(context: EGLContext) {
        if (context == EGL14.EGL_NO_CONTEXT) return
        val handle = context.nativeHandle
        if (handle == 0L) return
        synchronized(lock) {
            contexts.getOrPut(handle) { HashMap() }
        }
    }

    /**
     * Deletes all cached programs belonging to [context]. Must be invoked while [context] is
     * current and before [EGL14.eglDestroyContext].
     */
    fun clearContext(context: EGLContext) {
        if (context == EGL14.EGL_NO_CONTEXT) return
        val handle = context.nativeHandle
        val removed = synchronized(lock) {
            contexts.remove(handle)
        } ?: return
        if (removed.isEmpty()) return
        val currentHandle = EGL14.eglGetCurrentContext().takeIf { it != EGL14.EGL_NO_CONTEXT }?.nativeHandle
        if (currentHandle == handle) {
            for (program in removed.values) {
                if (program != 0) {
                    GLES30.glDeleteProgram(program)
                }
            }
        }
        PLog.d(TAG, "Cleared ${removed.size} cached MGC GLES programs for context=$handle")
    }

    fun getOrCreateGraphics(
        vertexSource: String,
        fragmentSource: String,
        name: String,
        compile: () -> Int,
    ): CachedProgram {
        return getOrCreate(
            key = ProgramKey(
                type = TYPE_GRAPHICS,
                vertexSource = vertexSource,
                primarySource = fragmentSource,
            ),
            name = name,
            compile = compile,
        )
    }

    fun getOrCreateCompute(
        source: String,
        name: String,
        compile: () -> Int,
    ): CachedProgram {
        return getOrCreate(
            key = ProgramKey(
                type = TYPE_COMPUTE,
                vertexSource = null,
                primarySource = source,
            ),
            name = name,
            compile = compile,
        )
    }

    private fun getOrCreate(
        key: ProgramKey,
        name: String,
        compile: () -> Int,
    ): CachedProgram {
        val currentContext = EGL14.eglGetCurrentContext()
        if (currentContext == EGL14.EGL_NO_CONTEXT) {
            return CachedProgram(compile(), isCached = false)
        }
        val handle = currentContext.nativeHandle
        val cachedId = synchronized(lock) {
            val map = contexts[handle] ?: return@synchronized -1
            map[key] ?: 0
        }
        if (cachedId == -1) {
            return CachedProgram(compile(), isCached = false)
        }
        if (cachedId > 0) {
            return CachedProgram(cachedId, isCached = true)
        }
        val compiled = compile()
        var duplicateToDelete = 0
        val finalProgram = synchronized(lock) {
            val map = contexts[handle]
            if (map == null) {
                return CachedProgram(compiled, isCached = false)
            }
            val existing = map[key]
            if (existing != null && existing > 0) {
                duplicateToDelete = compiled
                existing
            } else {
                map[key] = compiled
                compiled
            }
        }
        if (duplicateToDelete != 0) {
            GLES30.glDeleteProgram(duplicateToDelete)
            PLog.w(TAG, "Discarded duplicate compiled program for $name")
        }
        return CachedProgram(finalProgram, isCached = true)
    }

    internal fun prewarmComputeProgram(source: String, name: String): Boolean {
        if (!isCurrentContextRegistered()) return false
        GlesComputeWorkGroup.requireBaselineCompatible(source, name)
        val existed = isCached(
            ProgramKey(type = TYPE_COMPUTE, vertexSource = null, primarySource = source),
        )
        if (existed) return false
        getOrCreateCompute(source, name) {
            compileAndLinkCompute(source, name)
        }
        return true
    }

    internal fun prewarmGraphicsProgram(fragmentSource: String, name: String): Boolean {
        if (!isCurrentContextRegistered()) return false
        val vertexSource = GlesGraphicsShaderSources.fullscreenVertexFor(fragmentSource)
        val existed = isCached(
            ProgramKey(type = TYPE_GRAPHICS, vertexSource = vertexSource, primarySource = fragmentSource),
        )
        if (existed) return false
        getOrCreateGraphics(vertexSource, fragmentSource, name) {
            compileAndLinkGraphics(vertexSource, fragmentSource, name)
        }
        return true
    }

    /**
     * Precompiles core MGC Sabre, alignment, and base-frame selection shaders into the current
     * registered persistent EGL context so the first RAW capture avoids shader compilation stalls.
     */
    fun prewarmMgcShaders(): Int {
        if (!isCurrentContextRegistered()) return 0
        val startMs = System.currentTimeMillis()
        val version = GLES30.glGetString(GLES30.GL_VERSION).orEmpty()
        val supportsCompute = version.contains("OpenGL ES 3.1") || version.contains("OpenGL ES 3.2")
        var compiledCount = 0

        if (supportsCompute) {
            val computeShaders = listOf(
                GlesMgcRawBaseFrameShaders.MEASURE to "MGC RAW sharpness measurement",
                GlesMgcRawBaseFrameShaders.REDUCE to "MGC RAW sharpness reduction",
                GlesMgcRawSpatialShaders.blockLucasKanadeCompute to "mgc_sabre_block_lucas_kanade_compute",
                GlesMgcRawSpatialShaders.copyRgb16ToFloat to "mgc_sabre_rgb16_to_rgba16f",
            )
            for ((source, name) in computeShaders) {
                runCatching {
                    if (prewarmComputeProgram(source, name)) compiledCount++
                }.onFailure { error ->
                    PLog.w(TAG, "MGC compute shader prewarm skipped for $name: ${error.message}")
                }
            }
            runCatching {
                compiledCount += GlesSpatialGlobalAlignment.prewarmShaders()
            }.onFailure { error ->
                PLog.w(TAG, "Global alignment shader prewarm failed: ${error.message}")
            }
        }

        val graphicsShaders = listOf(
            GlesMgcRawSabreShaders.extractBayer to "mgc_sabre_extract_bayer",
            GlesMgcRawSabreShaders.guideAndCovariance to "mgc_sabre_guide_covariance",
            GlesMgcRawSabreShaders.baseFrameReferenceColor to "mgc_sabre_base_frame_reference_color",
            GlesMgcRawSpatialShaders.rawToGray to "mgc_sabre_raw_to_gray",
            GlesMgcRawSpatialShaders.grayDownsample to "mgc_sabre_gray_downsample",
            GlesMgcRawSpatialShaders.grayDownsample4 to "mgc_sabre_gray_downsample_4x",
            GlesMgcRawSpatialShaders.alignmentGradientProducts to "mgc_sabre_alignment_gradient_products",
            GlesMgcRawSpatialShaders.rawUpsampleAlignment to "mgc_upsample_alignment_gpu_candidate",
            GlesMgcRawSpatialShaders.convertAlignment to "mgc_sabre_convert_alignment",
            GlesMgcRawSpatialShaders.unblocker to "mgc_sabre_unblocker",
            GlesMgcRawSpatialShaders.unblockerBlur to "mgc_sabre_unblocker_blur",
            GlesMgcRawSabreShaders.rejection to "mgc_sabre_rejection",
            GlesMgcRawSpatialShaders.dilateRejection to "mgc_sabre_dilate_rejection",
            GlesMgcRawSabreShaders.merge to "mgc_sabre_merge",
            GlesMgcRawSabreShaders.copyMask to "mgc_sabre_copy_mask",
            GlesMgcRawSabreShaders.copyAlpha to "mgc_sabre_copy_alpha",
            GlesMgcRawSabreShaders.dehomogenize to "mgc_sabre_dehomogenize",
            GlesMgcSabreResolveShaders.convertToInt to "mgc_sabre_resolve_convert_to_int",
            GlesMgcGreenDemosaicShaders.greenBalance to "mgc_sabre_resolve_green_balance",
            GlesMgcGreenDemosaicShaders.greenAtColor to "mgc_sabre_resolve_green_at_color",
            GlesMgcSabreResolveShaders.resolveOutput to "mgc_sabre_resolve_output",
            GlesMgcRawChromaReconstructionShaders.sabreQuads to "mgc_sabre_chroma_quads",
            GlesMgcRawChromaReconstructionShaders.sabreHorizontal to "mgc_sabre_chroma_horizontal",
            GlesMgcRawChromaReconstructionShaders.sabreVertical to "mgc_sabre_chroma_vertical",
        )
        for ((fragmentSource, name) in graphicsShaders) {
            runCatching {
                if (prewarmGraphicsProgram(fragmentSource, name)) compiledCount++
            }.onFailure { error ->
                PLog.w(TAG, "MGC graphics shader prewarm skipped for $name: ${error.message}")
            }
        }

        // Drain any GL error left by a skipped prewarm shader so caller's GL error state stays clean.
        while (GLES30.glGetError() != GLES30.GL_NO_ERROR) {
            // no-op
        }

        PLog.i(
            TAG,
            "Prewarmed MGC/Sabre shaders: newlyCompiled=$compiledCount " +
                "supportsCompute=$supportsCompute took=${System.currentTimeMillis() - startMs}ms",
        )
        return compiledCount
    }

    private fun isCurrentContextRegistered(): Boolean {
        val currentContext = EGL14.eglGetCurrentContext()
        if (currentContext == EGL14.EGL_NO_CONTEXT) return false
        val handle = currentContext.nativeHandle
        return synchronized(lock) { contexts.containsKey(handle) }
    }

    private fun isCached(key: ProgramKey): Boolean {
        val currentContext = EGL14.eglGetCurrentContext()
        if (currentContext == EGL14.EGL_NO_CONTEXT) return false
        val handle = currentContext.nativeHandle
        return synchronized(lock) { (contexts[handle]?.get(key) ?: 0) > 0 }
    }

    private fun compileAndLinkGraphics(
        vertexSource: String,
        fragmentSource: String,
        name: String,
    ): Int {
        val vertex = compileShader(GLES30.GL_VERTEX_SHADER, vertexSource, "$name vertex")
        val fragment = try {
            compileShader(GLES30.GL_FRAGMENT_SHADER, fragmentSource, "$name fragment")
        } catch (error: Throwable) {
            GLES30.glDeleteShader(vertex)
            throw error
        }
        val program = GLES30.glCreateProgram()
        GLES30.glAttachShader(program, vertex)
        GLES30.glAttachShader(program, fragment)
        GLES30.glLinkProgram(program)
        GLES30.glDeleteShader(vertex)
        GLES30.glDeleteShader(fragment)
        val status = IntArray(1)
        GLES30.glGetProgramiv(program, GLES30.GL_LINK_STATUS, status, 0)
        if (status[0] == 0) {
            val log = GLES30.glGetProgramInfoLog(program)
            GLES30.glDeleteProgram(program)
            throw IllegalStateException("$name link failed: $log")
        }
        return program
    }

    private fun compileAndLinkCompute(source: String, name: String): Int {
        val shader = compileShader(GLES31.GL_COMPUTE_SHADER, source, "$name compute")
        val program = GLES31.glCreateProgram()
        GLES31.glAttachShader(program, shader)
        GLES31.glLinkProgram(program)
        GLES31.glDeleteShader(shader)
        val status = IntArray(1)
        GLES31.glGetProgramiv(program, GLES31.GL_LINK_STATUS, status, 0)
        if (status[0] == 0) {
            val log = GLES31.glGetProgramInfoLog(program)
            GLES31.glDeleteProgram(program)
            throw IllegalStateException("$name link failed: $log")
        }
        return program
    }

    private fun compileShader(type: Int, source: String, name: String): Int {
        val shader = GLES30.glCreateShader(type)
        GLES30.glShaderSource(shader, source)
        GLES30.glCompileShader(shader)
        val status = IntArray(1)
        GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            val log = GLES30.glGetShaderInfoLog(shader)
            GLES30.glDeleteShader(shader)
            throw IllegalStateException("$name compile failed: $log")
        }
        return shader
    }
}
