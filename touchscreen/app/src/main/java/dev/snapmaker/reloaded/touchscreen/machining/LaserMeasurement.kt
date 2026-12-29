package dev.snapmaker.reloaded.touchscreen.machining

import dev.snapmaker.reloaded.controller.FixedPoint
import dev.snapmaker.reloaded.controller.MotionAxis
import dev.snapmaker.reloaded.protocol.CoordinateInfo
import dev.snapmaker.reloaded.protocol.LaserStatus

internal val crosslightHeads = setOf(19, 20, 23)
internal val cameraHeads = setOf(2, 14)
internal fun LaserStatus.outputZero() = status == 2 && currentPower == 0.0 && targetPower == 0.0

internal fun String.laserInput(range: IntRange): FixedPoint? {
    val decimal = toBigDecimalOrNull() ?: return null
    val scaled = runCatching { decimal.movePointRight(3).intValueExact() }.getOrNull() ?: return null
    return scaled.takeIf { it in range }?.let(::FixedPoint)
}

// TouchPlatform{,40W,2W}ViewModel subtracts the work offset and a 10 mm gauge.
// CalibrationCentralAxisViewModel uses machine coordinates and the stock radius.
internal fun laserHeight(headId: Int, position: CoordinateInfo, rotary: Boolean, diameter: String): FixedPoint? {
    if (!position.homed || !position.validFrame()) return null
    val z = position.machinePosition(MotionAxis.Z)
    if (z !in 0.0..420.0) return null
    val surface = FixedPoint.fromUnits(z).milliunits
    val adjustment = when {
        rotary && (headId in crosslightHeads || headId in cameraHeads) ->
            // Round positive half-thousandth results up, like stock FloatProp.
            (diameter.laserInput(1000..300000)?.milliunits ?: return null) / 2
        headId == 14 || headId in crosslightHeads -> 10000
        else -> return null
    }
    return (surface - adjustment).takeIf { it > 0 }?.let(::FixedPoint)
}

internal fun LaserStatus.focusEstimate(headId: Int, rotary: Boolean, stockSize: String): FixedPoint? {
    // PrintReadyViewModel.moveToZWithLaser*Module[AndRotary]. This is a preview
    // only: 12:01 can return cached focal length after a failed CAN request.
    val focus = when (headId) {
        14 -> focalLengthWord.takeIf { it in 1..65000 } ?: return null
        in crosslightHeads -> 0
        else -> return null
    }
    val base = if (rotary) rotaryHeight else platformHeight
    if (base !in 0.001..420.0) return null
    val material = stockSize.laserInput(if (rotary) 1000..300000 else 1..420000) ?: return null
    val thickness = if (rotary) (material.milliunits + 1) / 2 else material.milliunits
    return (FixedPoint.fromUnits(base).milliunits + thickness + focus)
        .takeIf { it <= 420000 }?.let(::FixedPoint)
}
