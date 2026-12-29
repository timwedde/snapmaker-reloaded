package dev.snapmaker.reloaded.touchscreen.machining

import org.json.JSONArray
import org.json.JSONObject

internal data class CameraPoint(val x: Int, val y: Int)

/** A400CameraCalibration10wViewModel.initPoint/process pair image pixels with machine mm. */
internal fun cameraCorners(width: Double, depth: Double): List<CameraPoint> {
    require(width.isFinite() && depth.isFinite() && width >= 100 && depth >= 100)
    val left = (width / 2 - 50).toInt()
    val top = (depth / 2 + 50).toInt()
    return listOf(CameraPoint(left, top), CameraPoint(left + 100, top),
        CameraPoint(left + 100, top - 100), CameraPoint(left, top - 100))
}

internal fun List<CameraPoint>.validCameraPoints(width: Int, height: Int): Boolean {
    if (size != 4 || any { it.x !in 0 until width || it.y !in 0 until height }) return false
    val (tl, tr, br, bl) = this
    if (maxOf(tl.x, bl.x) >= minOf(tr.x, br.x) || maxOf(tl.y, tr.y) >= minOf(bl.y, br.y)) return false
    return indices.all { i ->
        val a = this[i]
        val b = this[(i + 1) % 4]
        val c = this[(i + 2) % 4]
        (b.x - a.x).toLong() * (c.y - b.y) > (b.y - a.y).toLong() * (c.x - b.x)
    }
}

private fun List<CameraPoint>.json() = JSONArray().also { array ->
    for (p in this) array.put(JSONObject().put("x", p.x).put("y", p.y))
}

internal fun cameraReference(points: List<CameraPoint>, corners: List<CameraPoint>): String =
    JSONObject().put("points", points.json()).put("corners", corners.json()).toString()

internal fun readCameraReference(value: String, corners: List<CameraPoint>, width: Int, height: Int) =
    runCatching {
        val reference = JSONObject(value)
        fun read(key: String): List<CameraPoint> {
            val array = reference.getJSONArray(key)
            require(array.length() == 4)
            return List(4) {
                val point = array.getJSONObject(it)
                CameraPoint(point.getInt("x"), point.getInt("y"))
            }
        }
        require(read("corners") == corners)
        read("points").also { require(it.validCameraPoints(width, height)) }
    }.getOrNull()
