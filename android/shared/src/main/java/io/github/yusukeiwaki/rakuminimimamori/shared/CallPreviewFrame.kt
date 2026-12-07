package io.github.yusukeiwaki.rakuminimimamori.shared

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.YuvImage
import org.json.JSONObject
import org.webrtc.VideoFrame
import java.io.ByteArrayOutputStream

internal object CallPreviewFrame {
    const val INTERVAL_MS = 1_000L
    const val LIFETIME_MS = 2_500L
    const val MAX_SEALED_LENGTH = 96_000
    private const val MAX_EDGE = 320
    private const val MAX_JPEG_BYTES = 48_000

    fun encode(frame: VideoFrame): JSONObject? {
        val source = frame.buffer
        val longest = maxOf(source.width, source.height, MAX_EDGE)
        val width = (source.width * MAX_EDGE / longest).and(-2).coerceAtLeast(2)
        val height = (source.height * MAX_EDGE / longest).and(-2).coerceAtLeast(2)
        val scaled = source.cropAndScale(0, 0, source.width, source.height, width, height)
        val i420 = try {
            scaled.toI420()
        } finally {
            scaled.release()
        } ?: return null
        val nv21 = try {
            ByteArray(width * height * 3 / 2).apply {
                val y = i420.dataY
                val u = i420.dataU
                val v = i420.dataV
                for (row in 0 until height) {
                    y.position(row * i420.strideY)
                    y.get(this, row * width, width)
                }
                for (row in 0 until height / 2) {
                    for (column in 0 until width / 2) {
                        val index = width * height + row * width + column * 2
                        this[index] = v[row * i420.strideV + column]
                        this[index + 1] = u[row * i420.strideU + column]
                    }
                }
            }
        } finally {
            i420.release()
        }
        val output = ByteArrayOutputStream()
        val compressed = YuvImage(nv21, ImageFormat.NV21, width, height, null)
            .compressToJpeg(Rect(0, 0, width, height), 60, output)
        if (!compressed || output.size() > MAX_JPEG_BYTES) return null
        return JSONObject().put("jpeg", B64.encode(output.toByteArray())).put("rotation", frame.rotation)
    }

    fun decode(body: JSONObject): Bitmap? {
        val rotation = body.getInt("rotation")
        if (rotation !in setOf(0, 90, 180, 270)) return null
        val jpeg = B64.decode(body.getString("jpeg"))
        if (jpeg.size > MAX_JPEG_BYTES) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, bounds)
        if (bounds.outMimeType != "image/jpeg" || bounds.outWidth !in 1..MAX_EDGE || bounds.outHeight !in 1..MAX_EDGE) return null
        val bitmap = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: return null
        if (rotation == 0) return bitmap
        val matrix = Matrix().apply { postRotate(rotation.toFloat()) }
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    }
}
