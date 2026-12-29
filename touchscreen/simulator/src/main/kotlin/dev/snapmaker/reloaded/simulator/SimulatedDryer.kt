package dev.snapmaker.reloaded.simulator

import dev.snapmaker.reloaded.protocol.DryerReadings
import dev.snapmaker.reloaded.protocol.PayloadReader
import dev.snapmaker.reloaded.protocol.PayloadWriter
import dev.snapmaker.reloaded.protocol.SacpFrame
import dev.snapmaker.reloaded.protocol.payload

/** Explicit feedback fixture, never a claim about boot, thermal response or elapsed time. */
data class SimulatedDryerState(
    val readings: DryerReadings,
    val moduleStatus: Int = 2,
    /** Last requested module operation; acceptance does not establish reported heating. */
    val requestedHeating: Int? = null,
) {
    init {
        require(moduleStatus in 0..255 && (requestedHeating == null || requestedHeating in 0..255))
        require(readings.heating in 0..255 && readings.cover in 0..255 && readings.heaterPower in 0..255)
        require(listOf(readings.chamberTemperature, readings.targetTemperature, readings.heaterTemperature)
            .all { it in Short.MIN_VALUE..Short.MAX_VALUE })
        require(readings.humidity in 0..65535 && readings.targetHumidity in 0..65535)
        require(listOf(readings.remainingSeconds, readings.targetSeconds, readings.accumulatedSeconds)
            .all { it in 0..0xffffffffL })
    }
}

internal class SimulatedDryer(initial: SimulatedDryerState) {
    var state = initial
        private set
    var canResult: Int = 0
        set(value) { require(value in 0..255); field = value }

    fun feedback(readings: DryerReadings) { state = state.copy(readings = readings) }
    fun moduleStatus(status: Int) { state = state.copy(moduleStatus = status) }
    fun report(): ByteArray = payload { u8(0); readings(state.readings) }

    fun response(frame: SacpFrame): ByteArray {
        val expected = when (frame.commandId) { 1 -> 1; 2 -> 3; 3 -> 5; 4 -> 2; else -> error("Unknown dryer command") }
        if (frame.payload.size != expected) return byteArrayOf(6)
        // Native callbacks use their registered object and ignore the supplied module key.
        if (frame.commandId == 1) return payload {
            u8(0); u8(11); u8(state.moduleStatus); readings(state.readings)
        }
        val reader = PayloadReader(frame.payload)
        reader.u8()
        when (frame.commandId) {
            // drybox.cpp:343 ORs bytes without shifting the high byte.
            2 -> state = state.copy(readings = state.readings.copy(targetTemperature = reader.u8() or reader.u8()))
            3 -> state = state.copy(readings = state.readings.copy(targetSeconds = reader.u32()))
            4 -> state = state.copy(requestedHeating = reader.u8())
        }
        // Native target caches change before CAN validation/send; failures are not rollback.
        // The broken native fault mask supplies no effective cover/power interlock here.
        return byteArrayOf(canResult.toByte())
    }

    private fun PayloadWriter.readings(value: DryerReadings) {
        u8(value.heating); i16(value.chamberTemperature); i16(value.targetTemperature)
        i16(value.heaterTemperature); u16(value.humidity); u16(value.targetHumidity)
        u32(value.remainingSeconds); u32(value.targetSeconds); u32(value.accumulatedSeconds)
        u8(value.cover); u8(value.heaterPower)
    }
}
