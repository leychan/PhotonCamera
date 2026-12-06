package com.hinnka.mycamera.raw

import android.opengl.GLES30

/** Exact-sized RGBA16F preview texture and its owning framebuffer. GL thread only. */
internal class PreviewColorTarget(private val label: String) {
    var texture = 0
        private set
    var framebuffer = 0
        private set
    private var width = 0
    private var height = 0

    fun matches(width: Int, height: Int) = texture != 0 && this.width == width && this.height == height

    fun ensure(width: Int, height: Int) {
        if (matches(width, height)) return
        release()
        val color = MgcGlesSurfaces.texture(GLES30.GL_RGBA16F, width, height, label, GLES30.GL_LINEAR)
        try {
            framebuffer = MgcGlesSurfaces.framebuffer(label, color)
        } catch (failure: RuntimeException) {
            MgcGlesSurfaces.deleteTextures(color)
            throw failure
        }
        texture = color
        this.width = width
        this.height = height
    }

    fun release() {
        MgcGlesSurfaces.deleteFramebuffers(framebuffer)
        MgcGlesSurfaces.deleteTextures(texture)
        texture = 0
        framebuffer = 0
    }
}
