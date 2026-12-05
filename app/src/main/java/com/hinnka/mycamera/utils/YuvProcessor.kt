package com.hinnka.mycamera.utils

import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.media.Image
import com.hinnka.mycamera.camera.AspectRatio
import java.nio.ByteBuffer
import androidx.core.graphics.createBitmap
import com.hinnka.mycamera.model.SafeImage
import com.hinnka.mycamera.lut.GlesYuvColorContract

/**
 * YUV 图像处理器
 * 
 * 使用 libyuv 原生库进行 YUV 图像的旋转、裁切和转换
 */
object YuvProcessor {

    private const val TAG = "YuvProcessor"

    init {
        try {
            System.loadLibrary("my-native-lib")
        } catch (e: UnsatisfiedLinkError) {
            PLog.e(TAG, "Failed to load native library", e)
        }
    }

    /**
     * 处理 YUV Image 并返回用于预览的 8-bit Bitmap
     */
    fun processAndToBitmap(
        image: Image,
        aspectRatio: AspectRatio?,
        rotation: Int,
        mirrorHorizontal: Boolean = false,
        dataSpace: Int = GlesYuvColorContract.dataSpace(image),
        colorSpace: ColorSpace = ColorSpace.get(ColorSpace.Named.SRGB),
    ): Bitmap {
        val normalizedRotation = ((rotation % 360) + 360) % 360
        val planes = image.planes
        val width = image.width
        val height = image.height
        val color = GlesYuvColorContract(image.format, dataSpace)
        val sampleBytes = if (color.isP010) 2 else 1
        val buffers = planes.take(3).mapIndexed { index, plane ->
            val w = if (index == 0) width else (width + 1) / 2
            val h = if (index == 0) height else (height + 1) / 2
            plane.buffer.duplicate().apply {
                position(0)
                require(plane.pixelStride >= sampleBytes &&
                    (h - 1L) * plane.rowStride + (w - 1L) * plane.pixelStride + sampleBytes <= limit()
                ) { "Invalid YUV plane $index layout" }
            }
        }
        val dimensions = BitmapUtils.calculateProcessedRect(width, height, aspectRatio, null, normalizedRotation)
        val bitmap = createBitmap(dimensions.width(), dimensions.height(), colorSpace = colorSpace)
        try {
            check(processToBitmap(
                buffers[0], buffers[1], buffers[2], width, height,
                planes[0].rowStride, planes[0].pixelStride,
                planes[1].rowStride, planes[1].pixelStride,
                planes[2].rowStride, planes[2].pixelStride,
                normalizedRotation, mirrorHorizontal, color.isP010, color.codeMax, color.matrix, color.offset, bitmap,
            )) { "Native YUV bitmap conversion failed" }
            return bitmap
        } catch (error: Throwable) {
            bitmap.recycle()
            throw error
        }
    }

    fun processAndSave(
        image: SafeImage,
        rotation: Int,
        outputPath: String,
    ): Boolean {
        val planes = image.planes

        val yBuffer = planes[0].buffer
        val uBuffer = planes[1].buffer
        val vBuffer = planes[2].buffer

        yBuffer.rewind()
        uBuffer.rewind()
        vBuffer.rewind()

        val width = image.width
        val height = image.height
        val yRowStride = planes[0].rowStride
        val uvRowStride = planes[1].rowStride
        val uvPixelStride = planes[1].pixelStride
        val format = image.format

        return processToFile(
            yBuffer, uBuffer, vBuffer,
            width, height,
            yRowStride, uvRowStride, uvPixelStride,
            rotation, format,
            outputPath
        )
    }

    /**
     * Native 预览处理方法
     */
    private external fun processToBitmap(
        yBuffer: ByteBuffer,
        uBuffer: ByteBuffer,
        vBuffer: ByteBuffer,
        width: Int,
        height: Int,
        yRowStride: Int,
        yPixelStride: Int,
        uRowStride: Int,
        uPixelStride: Int,
        vRowStride: Int,
        vPixelStride: Int,
        rotation: Int,
        mirrorHorizontal: Boolean,
        isP010: Boolean,
        codeMax: Float,
        matrix: FloatArray,
        offset: FloatArray,
        previewBitmap: Bitmap,
    ): Boolean

    /** Reports whether the Cb/Cr views share storage and which byte is first. */
    internal fun interleavedChromaOrder(u: ByteBuffer, v: ByteBuffer) = getInterleavedChromaOrder(u, v)

    private external fun getInterleavedChromaOrder(u: ByteBuffer, v: ByteBuffer): Int

    private external fun processToFile(
        yBuffer: ByteBuffer,
        uBuffer: ByteBuffer,
        vBuffer: ByteBuffer,
        width: Int,
        height: Int,
        yRowStride: Int,
        uvRowStride: Int,
        uvPixelStride: Int,
        rotation: Int,
        format: Int,
        outputPath: String
    ): Boolean

}
