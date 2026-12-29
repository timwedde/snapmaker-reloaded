package dev.snapmaker.reloaded.simulator

import dev.snapmaker.reloaded.protocol.PayloadReader
import dev.snapmaker.reloaded.protocol.SacpFrame
import dev.snapmaker.reloaded.protocol.payload
import java.io.IOException

private val LASER_SAFETY_IDS = setOf(14, 19, 20, 23)
private val CROSSLIGHT_COMMANDS = setOf(11, 12, 0x10, 0x11)
private val CROSSLIGHT_LASER_IDS = setOf(19, 20, 23)

/** A400 toolhead_cnc.cpp and toolhead_laser.cpp. Synthetic feedback settles immediately. */
internal class SimulatedMachining(val id: Int, var locked: Boolean) {
    val scenario = scenarioFor(id)
    companion object {
        fun scenarioFor(id: Int) = when (id) {
            1, 15 -> Scenario.CNC
            2, 14, 19, 20, 23 -> Scenario.LASER
            else -> error("Unsupported machining head $id")
        }
    }
    val workType = if (scenario == Scenario.CNC) 1 else 2
    private var mode = 0
    private var power = 0
    private var rpm = 0L
    private var running = false
    val supportsLaserSafety = id in LASER_SAFETY_IDS
    private var focalLength = 30000
    private var weakPower = when (id) { 2 -> 500; 14 -> 1000; else -> 200 }
    private var platformHeight = 0
    private var rotaryHeight = 0
    private var crosslight = false
    private var offsetX = 0
    private var offsetY = 0
    var safetyState = 0
        set(value) { require(value in 0..255); field = value }

    /** Explicit G-code observation fixture. No parser or motion physics are inferred. */
    fun reportJobSpindle(target: Int) {
        check(scenario == Scenario.CNC)
        if (target != 0) {
            if (id == 15) {
                require(target in 8000..18000)
                mode = 1
                rpm = target.toLong()
            } else {
                require(target in 1..100)
                mode = 0
                power = target
            }
        }
        running = target != 0
    }

    fun safetyReport(): ByteArray = payload {
        check(supportsLaserSafety)
        u8(0); u8(7); u8(safetyState); i32(24000); i32(0); i32(0)
    }

    fun response(frame: SacpFrame): ByteArray {
        val cnc = scenario == Scenario.CNC
        if (frame.commandSet != (if (cnc) 0x11 else 0x12)) return byteArrayOf(9)
        val command = frame.commandId
        val length = if (cnc) when (command) {
            1 -> 1
            2, 4, 5 -> 2
            3 -> 5
            else -> throw IOException("Unsupported simulator CNC command $command")
        } else when (command) {
            1, 10, 12, 14, 0x11, 0x13 -> 1
            3, 7, 11 -> 2
            2, 4, 8, 9, 0x14 -> 5
            0x10 -> 9
            else -> throw IOException("Unsupported simulator laser command $command")
        }
        if (frame.payload.size != length) return byteArrayOf(6)
        val reader = PayloadReader(frame.payload)
        if (reader.u8() != 7) return byteArrayOf(7)
        if (length == 2 && !(cnc && command == 2) && frame.payload[1].toInt() !in 0..1) return byteArrayOf(6)
        return if (cnc) spindle(command, reader) else laser(command, reader)
    }

    private fun spindle(command: Int, reader: PayloadReader): ByteArray {
        when (command) {
            1 -> return payload {
                u8(0); u8(7); u8(2); u8(0); u8(if (running) 1 else 0); u8(mode)
                u8(if (running && mode == 0) power else 0); u8(power)
                u32(if (running && mode == 1) rpm else 0L); u32(rpm)
            }
            2 -> power = reader.u8().coerceAtMost(100)
            3 -> {
                if (id != 15) return byteArrayOf(200.toByte())
                val target = reader.u32()
                rpm = if (target == 0L) 0L else target.coerceIn(8000L, 18000L)
            }
            4 -> {
                if (id != 15) return byteArrayOf(200.toByte())
                if (running) return byteArrayOf(13)
                mode = reader.u8()
            }
            5 -> running = reader.bool() && (if (mode == 1) rpm > 0 else power > 0)
        }
        return byteArrayOf(0)
    }

    private fun laser(command: Int, reader: PayloadReader): ByteArray {
        if (command in CROSSLIGHT_COMMANDS && id !in CROSSLIGHT_LASER_IDS) return byteArrayOf(9)
        if (command in 0x13..0x14 && id == 23) return byteArrayOf(9)
        when (command) {
            1 -> return payload {
                u8(0); u8(7); u8(2); i32(focalLength); i32(platformHeight); i32(rotaryHeight)
                i32(power); i32(power); u8(1); u8(0); u8(2); u8(0)
            }
            2 -> {
                val requested = reader.u32().toInt()
                if (requested != 0 && (locked || id == 23 || safetyState != 0 || requested != weakPower))
                    return byteArrayOf(6)
                power = requested
            }
            // A400 registers 12:03 on more heads but the handler also requires a camera.
            // There is no separate lamp readback.
            3 -> if (id != 14) return byteArrayOf(9)
            4 -> {
                val value = reader.u32()
                if (value > 65535) return byteArrayOf(6)
                focalLength = value.toInt()
            }
            7 -> locked = reader.bool()
            8 -> platformHeight = reader.u32().toInt()
            9 -> rotaryHeight = reader.u32().toInt()
            10 -> return byteArrayOf(0, if (locked) 1 else 0)
            11 -> crosslight = reader.bool()
            12 -> return byteArrayOf(0, if (crosslight) 1 else 0)
            14 -> return if (id == 19 || id == 20) payload { u8(0); u16(65535) } else byteArrayOf(9)
            0x10 -> {
                val x = reader.u32().toInt()
                val y = reader.u32().toInt()
                if (x !in -50000..50000 || y !in -50000..50000) return byteArrayOf(6)
                offsetX = x
                offsetY = y
            }
            0x11 -> return payload { u8(0); i32(offsetX); i32(offsetY) }
            0x13 -> return payload { u8(0); i32(weakPower) }
            0x14 -> weakPower = reader.u32().toInt().coerceIn(200, 3000)
        }
        return byteArrayOf(0)
    }
}
