package dev.snapmaker.reloaded.touchscreen.machining

import android.graphics.Bitmap
import androidx.core.graphics.createBitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint

internal fun detectCameraPoints(bitmap: Bitmap): List<CameraPoint>? {
    var buffer = IntArray(0)
    return detectCameraPoints(bitmap.width, bitmap.height) { x, y, w, h, crop ->
        val count = w * h
        if (buffer.size < count) buffer = IntArray(count)
        bitmap.getPixels(buffer, 0, w, x, y, w, h)
        for (i in 0 until count) {
            val argb = buffer[i]
            val r = (argb ushr 16) and 0xFF
            val g = (argb ushr 8) and 0xFF
            val b = argb and 0xFF
            crop[i] = ((213 * r + 715 * g + 72 * b + 500) / 1000).coerceIn(0, 255)
        }
    }
}

/** Pixel indices to bed millimetres. Stock stores the four pairs, not the derived matrix. */
internal fun CameraPhoto.calibration(points: List<CameraPoint>): Matrix? {
    if (!points.validCameraPoints(bitmap.width, bitmap.height)) return null
    fun coordinates(values: List<CameraPoint>) = FloatArray(8) { i ->
        val p = values[i / 2]
        (if (i % 2 == 0) p.x else p.y).toFloat()
    }
    val matrix = Matrix()
    if (!matrix.setPolyToPoly(coordinates(points), 0, coordinates(corners), 0, 4)) return null
    return matrix.takeIf { it.invert(Matrix()) }
}

/** Show the calibrated square with a 10 mm margin on each side at 5 px/mm. */
internal fun CameraPhoto.correctedPreview(calibration: Matrix): Bitmap {
    val transform = Matrix(calibration).apply {
        preTranslate(-.5f, -.5f) // Bitmap pixel centres to pixel indices.
        postTranslate(10f - corners.first().x, -10f - corners.first().y)
        postScale(5f, -5f)
    }
    val result = createBitmap(600, 600, Bitmap.Config.ARGB_8888)
    Canvas(result).drawBitmap(bitmap, transform, Paint(Paint.FILTER_BITMAP_FLAG))
    return result
}
