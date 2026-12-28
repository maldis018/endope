package dev.aldis.endope.viewer.snapshot

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Shader
import androidx.core.graphics.createBitmap
import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlin.math.min

/** Quality of the JPEG made for a snapshot "as seen". The scope's own JPEGs are lossy already; this keeps them clean. */
private const val OUTPUT_QUALITY = 95

/**
 * Draws a received JPEG as it looks on screen with no zoom or pan: turned about its middle by the roll correction on
 * a black background, and, when masked, only the circle inscribed in the frame. The output size is [snapshotSize].
 */
internal object BitmapSnapshotRenderer : SnapshotRenderer {
    override fun render(jpeg: ByteArray, rotationDegrees: Float, masked: Boolean): ByteArray {
        val source = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: throw IOException("The picture does not decode")
        try {
            val size = snapshotSize(source.width, source.height, rotationDegrees.toDouble(), masked)
            val output = createBitmap(size.width, size.height)
            try {
                draw(Canvas(output), source, size, rotationDegrees, masked)
                val bytes = ByteArrayOutputStream()
                if (!output.compress(Bitmap.CompressFormat.JPEG, OUTPUT_QUALITY, bytes)) {
                    throw IOException("The picture does not encode")
                }
                return bytes.toByteArray()
            } finally {
                output.recycle()
            }
        } finally {
            source.recycle()
        }
    }

    private fun draw(canvas: Canvas, source: Bitmap, size: SnapshotSize, rotationDegrees: Float, masked: Boolean) {
        canvas.drawColor(Color.BLACK)
        // The canvas turns clockwise for a positive angle, the same way as the screen's rotationZ.
        canvas.translate(size.width / 2f, size.height / 2f)
        canvas.rotate(rotationDegrees)
        val left = -source.width / 2f
        val top = -source.height / 2f
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        if (masked) {
            // A shader instead of a clip: a circle drawn with a shader has smooth edges, a clip's edge is jagged.
            paint.shader = BitmapShader(source, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply {
                setLocalMatrix(Matrix().apply { setTranslate(left, top) })
            }
            canvas.drawCircle(0f, 0f, min(source.width, source.height) / 2f, paint)
        } else {
            canvas.drawBitmap(source, left, top, paint)
        }
    }
}
