package dev.snapmaker.reloaded.simulator

import dev.snapmaker.reloaded.machine.ByteTransport
import dev.snapmaker.reloaded.protocol.FaultNotifications
import dev.snapmaker.reloaded.protocol.SacpCodec
import dev.snapmaker.reloaded.protocol.SacpFrame
import dev.snapmaker.reloaded.protocol.SacpStreamDecoder
import dev.snapmaker.reloaded.protocol.PayloadReader
import dev.snapmaker.reloaded.protocol.PayloadWriter
import dev.snapmaker.reloaded.protocol.payload
import java.io.IOException
import kotlin.math.roundToInt
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean

internal class ChunkedFrameQueue(private val maxChunk: Int = 4096) {
    private val closed = AtomicBoolean()
    private val input = LinkedBlockingQueue<ByteArray>()
    private var pending = byteArrayOf()
    private var offset = 0

    val isClosed: Boolean get() = closed.get()

    fun enqueue(bytes: ByteArray) { input.put(bytes) }
    fun offer(frame: SacpFrame) { input.offer(SacpCodec.encode(frame)) }

    fun read(buffer: ByteArray): Int {
        require(buffer.isNotEmpty())
        if (offset == pending.size) {
            if (closed.get()) return -1
            pending = input.take()
            offset = 0
            if (pending.isEmpty()) return -1
        }
        val count = minOf(buffer.size, pending.size - offset, maxChunk)
        pending.copyInto(buffer, startIndex = offset, endIndex = offset + count)
        offset += count
        return count
    }

    fun close(): Boolean {
        if (!closed.compareAndSet(false, true)) return false
        input.clear()
        input.offer(byteArrayOf())
        return true
    }
}

/** Source-derived synthetic fixtures. No device paths, native code, sockets, or captured data. */
enum class Scenario { DUAL_EXTRUDER, PRINTING, FDM_WITH_ACCESSORIES, LASER, CNC, OFFLINE_MODULE, UNKNOWN_MODULE, CONTROLLER_FAULT, REJECTED_QUERY, SILENT_CONTROLLER }

/** Immutable synthetic setpoints; currents remain independent fixtures. */
data class SimulatedThermalState(
    val nozzle0: Int = 200, val nozzle1: Int = 0,
    val bed0: Int = 60, val bed1: Int = 60, val bedMode: Int = 0,
    val fan0: Int = 0, val fan1: Int = 0, val fan2: Int = 0,
) {
    init {
        require(nozzle0 in 0..300 && nozzle1 in 0..300)
        require(bed0 in 0..110 && bed1 in 0..110 && (bed0 == 0 || bed1 == 0 || maxOf(bed0, bed1) <= 80))
        require(bedMode in 0..1 && fan0 in 0..255 && fan1 == fan0 && fan2 in 0..255)
    }
}

/** Requested milliunits retain the exact native float reconstruction across synthetic recovery.
 * No physical movement or runout events are inferred from these values.
 */
data class SimulatedAdjustmentState(
    val liveZ0: Int = 0, val liveZ1: Int = 0, val filamentSensorEnabled: Boolean = true,
) {
    init { require(liveZ0 in -500..500 && liveZ1 in -500..500) }
    internal fun liveZReadback(extruder: Int): Int {
        require(extruder in 0..1)
        val requested = if (extruder == 0) liveZ0 else liveZ1
        // bed_level.cpp stores int32 / 1000 as float, then truncates float * 1000.
        return (requested.toFloat() / 1000f * 1000f).toInt()
    }
}

/** Module feedback fixtures; these controls have no controller EEPROM or recovery fields. */
internal data class SimulatedAccessoryState(
    val lightPercent: Int = 75, val enclosureFanPercent: Int = 25,
    val purifierWorking: Boolean = true, val purifierGear: Int = 2,
) {
    init { require(lightPercent in 0..100 && enclosureFanPercent in 0..100 && purifierGear in 0..3) }
}

/** Exercises the real session and wire decoder instead of bypassing them with UI-only values. */
class SimulatedController(private val scenario: Scenario, private val fdmDeviceId: Int = 13,
    hotendIds: List<Int> = listOf(0, 0),
    coldBootAmbientCelsius: Double? = null,
    dryer: SimulatedDryerState? = null,
    private var emergencyButtonPressed: Boolean? = null,
    private val rotary: Boolean = false,
    machiningDeviceId: Int? = when (scenario) { Scenario.CNC -> 15; Scenario.LASER -> 20; else -> null },
    laserLocked: Boolean = true,
    private val stockInventory: Boolean = false,
) : ByteTransport {
    internal val machining = machiningDeviceId?.let { SimulatedMachining(it, laserLocked) }
    init {
        require(if (scenario == Scenario.CNC || scenario == Scenario.LASER) machining?.scenario == scenario else machining == null)
        require(!rotary || machining != null)
        require(fdmDeviceId == 0 || fdmDeviceId == 13)
        require(hotendIds.size == 2 && hotendIds.all { it in 0..255 })
        require(coldBootAmbientCelsius == null || coldBootAmbientCelsius in 0.0..110.0)
    }
    @Synchronized fun simulateEmergencyButton(pressed: Boolean) {
        check(emergencyButtonPressed != null) { "Emergency button fixture is absent" }
        emergencyButtonPressed = pressed
    }
    private val dryerFixture = dryer?.let(::SimulatedDryer)
    @Synchronized internal fun dryerState(): SimulatedDryerState? = dryerFixture?.state
    @Synchronized internal fun simulateDryerFeedback(readings: dev.snapmaker.reloaded.protocol.DryerReadings) {
        checkNotNull(dryerFixture) { "No dryer fixture" }.feedback(readings)
    }
    @Synchronized internal fun simulateDryerModuleStatus(status: Int) { checkNotNull(dryerFixture).moduleStatus(status) }
    @Synchronized internal fun simulateDryerCanResult(result: Int) { checkNotNull(dryerFixture).canResult = result }
    @Synchronized internal fun dryerReport(): ByteArray = checkNotNull(dryerFixture).report()

    private val hotendIds = hotendIds.toList()
    private val extruderCount = if (fdmDeviceId == 13) 2 else 1
    private val queue = ChunkedFrameQueue()
    private val decoder = SacpStreamDecoder()
    // A declared cold fixture supplies synthetic currents, not modeled cooling or boot timing.
    private var thermal = if (coldBootAmbientCelsius == null) SimulatedThermalState()
        else SimulatedThermalState(nozzle0 = 0, nozzle1 = 0, bed0 = 0, bed1 = 0)
    private val nozzleTemperatures = coldBootAmbientCelsius?.let { doubleArrayOf(it, it) }
        ?: doubleArrayOf(195.0, 24.5)
    private val bedTemperatures = coldBootAmbientCelsius?.let { doubleArrayOf(it, it) }
        ?: doubleArrayOf(59.0, 58.75)
    private val filamentPresent = booleanArrayOf(true, true)
    private val nozzleOffsets = floatArrayOf(26f, 0f, -1.5f)
    private var headOnline = true
    private var enclosureOnline = true
    private var purifierOnline = true
    private var activeNozzle = 0
    private var homedAxes = if (coldBootAmbientCelsius == null) 0b111 else 0
    private var coordinateSystem = if (machining == null) 0 else 1
    // Explicit synthetic XYZ profile: zero offsets and the configured native maxima.
    // These are not inferred live-machine or collision-free bounds.
    private val positions = doubleArrayOf(42.5, 100.0, 12.25, 0.0, 0.0)
    private val shifts = DoubleArray(5)
    private val axes = if (machining == null) 0..2 else 0..4
    internal fun supportsAxis(axis: Int) = axis in 0..2 || (axis == 4 && rotary)
    private fun shift(axis: Int) = if (coordinateSystem == 1) shifts[axis] else 0.0

    private fun origin(bytes: ByteArray): ByteArray {
        if (machining == null || coordinateSystem != 1) return byteArrayOf(13)
        val count = bytes.firstOrNull()?.toInt() ?: return byteArrayOf(6)
        if (count !in 1..4 || bytes.size != 1 + 5 * count) return byteArrayOf(6)
        val reader = PayloadReader(bytes)
        reader.u8()
        val updates = List(count) { reader.u8() to reader.fixed() }
        if (updates.any { !supportsAxis(it.first) } || updates.distinctBy { it.first }.size != count) return byteArrayOf(6)
        for ((axis, value) in updates) shifts[axis] = value - positions[axis]
        return byteArrayOf(0)
    }
    companion object {
        private val XYZ_LIMITS = listOf(0.0..407.0, 0.0..407.0, 0.0..420.0)
    }
    @Synchronized internal fun position(axis: Int): Double = positions[axis] + shift(axis)
    @Synchronized internal fun moveXYZ(targets: List<dev.snapmaker.reloaded.protocol.AxisValue>) {
        for ((axis, value) in targets) {
            val native = value - shift(axis)
            positions[axis] = if (axis == 4) native else native.coerceIn(XYZ_LIMITS[axis])
        }
    }
    @Synchronized internal fun coordinatesReport(): ByteArray = payload {
        u8(0); u8(if (isHomed()) 0 else 1); u8(coordinateSystem); u8(1)
        u8(axes.count())
        for (axis in axes) {
            u8(axis)
            if (machining == null) fixed(position(axis)) else i32((position(axis) * 1000).roundToInt())
        }
        u8(axes.count())
        for (axis in axes) { u8(axis); i32((shift(axis) * 1000).roundToInt()) }
    }

    /** Explicit homing fixture; changing it never moves the synthetic coordinates. */
    @Synchronized fun simulateHomed(value: Boolean) { homedAxes = if (value) 0b111 else 0 }
    @Synchronized internal fun isHomed(): Boolean = homedAxes == 0b111

    /** Synthetic flags only; coordinates remain independent of a home result. */
    @Synchronized internal fun applyHomeResult(axis: Int, result: Int) {
        require(axis in 0..3 && result in 0..2)
        val mask = if (axis == 0) 0b111 else 1 shl (axis - 1)
        when (result) {
            0 -> homedAxes = homedAxes or mask
            2 -> homedAxes = homedAxes and mask.inv()
        }
    }

    /** Explicit module feedback input; this does not execute a tool-change command. */
    @Synchronized internal fun simulateActiveNozzle(extruder: Int) {
        require(extruder in 0..1)
        activeNozzle = extruder
    }
    @Synchronized internal fun activeNozzle(): Int = activeNozzle

    /** Explicit sensor input; it does not generate a job pause. */
    @Synchronized internal fun simulateFilamentPresence(extruder: Int, present: Boolean) {
        require(extruder in 0..1)
        filamentPresent[extruder] = present
    }

    @Synchronized internal fun isFilamentPresent(extruder: Int): Boolean = filamentPresent[extruder]

    /** Explicit test input; target writes never imply heating. */
    @Synchronized internal fun simulateNozzleTemperature(extruder: Int, celsius: Double) {
        require(extruder in 0..1 && celsius in 0.0..300.0)
        nozzleTemperatures[extruder] = celsius
    }
    private var adjustments = SimulatedAdjustmentState()
    private var accessories = SimulatedAccessoryState()
    private var enclosureChecks = if (scenario == Scenario.CNC) 0b110 else 0b010
    private var purifierAutoStart = 1 shl 1
    private val purifierStopDelays = intArrayOf(0, 300, 0)
    private var modulePurifierWorking = accessories.purifierWorking
    private var modulePurifierGear = accessories.purifierGear
    /** Synthetic successful module feedback at the source purifier's 500 ms sampling cadence. */
    @Synchronized internal fun samplePurifierModule() {
        if (!purifierOnline) return
        accessories = accessories.copy(purifierWorking = modulePurifierWorking, purifierGear = modulePurifierGear)
    }
    /** Native deinit retains inventory/handlers and FDM caches. This is not power/thermal physics. */
    @Synchronized internal fun deinitializeForReplacement(keepEnclosure: Boolean) {
        headOnline = false
        thermal = thermal.copy(bed0 = 0, bed1 = 0)
        purifierOnline = false
        modulePurifierWorking = false
        accessories = accessories.copy(purifierWorking = false)
        if (!keepEnclosure) {
            enclosureOnline = false
            accessories = accessories.copy(lightPercent = 0, enclosureFanPercent = 0)
        }
    }

    @Synchronized internal fun simulateBedTemperature(zone: Int, celsius: Double) {
        require(zone in 0..1 && celsius in 0.0..110.0)
        bedTemperatures[zone] = celsius
    }
    @Synchronized internal fun enclosureReport(): ByteArray = payload {
        u8(0); u8(9); u8(if (enclosureOnline) 2 else 5); u8(accessories.lightPercent); u8(3)
        repeat(3) { type -> u8(type); u8(if (enclosureChecks and (1 shl type) != 0) 1 else 0) }
        u8(0); u8(accessories.enclosureFanPercent)
    }
    @Synchronized internal fun bedReport(): ByteArray = payload { u8(0); bedInfo() }
    @Synchronized internal fun fanReport(): ByteArray = payload { u8(0); u8(7); fans() }
    private fun PayloadWriter.bedInfo() {
        u8(8); u8(2)
        u8(0); fixed(bedTemperatures[0]); u16(thermal.bed0)
        u8(1); fixed(bedTemperatures[1]); u16(thermal.bed1)
        u8(thermal.bedMode)
    }
    private fun PayloadWriter.fans() {
        val values = if (extruderCount == 2) listOf(thermal.fan0, thermal.fan1, thermal.fan2) else listOf(thermal.fan0, thermal.fan2)
        u8(values.size)
        values.forEachIndexed { index, speed -> u8(index); u8(if (index == values.lastIndex) 2 else index); u8(speed) }
    }
    @Synchronized internal fun adjustmentState(): SimulatedAdjustmentState = adjustments
    @Synchronized internal fun restoreAdjustmentState(saved: SimulatedAdjustmentState) { adjustments = saved }
    @Synchronized internal fun clearLiveZ() { adjustments = adjustments.copy(liveZ0 = 0, liveZ1 = 0) }
    @Synchronized internal fun thermalState(): SimulatedThermalState = thermal
    @Synchronized internal fun restoreThermalState(saved: SimulatedThermalState) { thermal = saved }
    @Synchronized internal fun extruderReport(): ByteArray = payload {
        u8(0); u8(7); extruders(adjustments.filamentSensorEnabled)
    }
    private fun PayloadWriter.extruders(sensorEnabled: Boolean) {
        u8(extruderCount)
        repeat(extruderCount) { index ->
            extruder(index, nozzleTemperatures[index], (if (index == 0) thermal.nozzle0 else thermal.nozzle1).toDouble(),
                sensorEnabled, filamentPresent[index], activeNozzle, hotendIds[index])
        }
    }
    private var stateEmitted = false
    @Volatile private var faultEmitted = false

    override fun read(buffer: ByteArray): Int = queue.read(buffer)

    @Synchronized internal fun handleRequest(request: SacpFrame): SacpFrame {
        require(request.receiverId == 1 && (request.senderId == 0 || request.senderId == 2) && request.attribute == 0)
        val payload = if (scenario == Scenario.REJECTED_QUERY) byteArrayOf(17) else response(request)
        return request.copy(receiverId = request.senderId, senderId = request.receiverId, attribute = 1, payload = payload)
    }

    @Synchronized override fun write(bytes: ByteArray) {
        if (queue.isClosed) throw IOException("Simulator is closed")
        val request = decoder.feed(bytes).singleOrNull()
            ?: throw IOException("Simulator received an invalid frame")
        require(request.receiverId == 1 && (request.senderId == 0 || request.senderId == 2))
        if (request.senderId == 0) require(request.attribute == 0 && supportsRemoteQuery(request)) {
            "Simulator does not model remote command ${request.commandSet}:${request.commandId}"
        }
        if (request.attribute == 1) {
            require(faultEmitted && request.commandSet == 4 && request.commandId == 0 && request.sequence == 500 && request.payload.contentEquals(byteArrayOf(0)))
            return
        }
        if (scenario == Scenario.SILENT_CONTROLLER) return
        queue.offer(handleRequest(request))
        if (scenario == Scenario.PRINTING && !stateEmitted) {
            stateEmitted = true
            queue.offer(SacpFrame(2, 1, 1, 500, 1, 0xa0, byteArrayOf(0, 2, 1)))
        }
        if (scenario == Scenario.CONTROLLER_FAULT && !faultEmitted) {
            faultEmitted = true
            queue.offer(SacpFrame(2, 1, 0, 500, 4, 0, byteArrayOf(0, 5, 2, 1, 1, 3)))
        }
    }

    internal fun supportsRemoteQuery(request: SacpFrame): Boolean =
        (request.commandSet to request.commandId) in REMOTE_QUERIES

    override fun close() { queue.close() }

    /** Source float-to-int truncation; undefined nonfinite conversion is deliberately not guessed. */
    @Synchronized internal fun nozzleOffsetsReport(): ByteArray {
        check(fdmDeviceId == 13) { "Nozzle offset fixture requires a dual head" }
        val values = nozzleOffsets.map { value ->
            val scaled = value * 1000f
            check(scaled.isFinite() && scaled.toDouble() in Int.MIN_VALUE.toDouble()..Int.MAX_VALUE.toDouble()) {
                "Cannot model native nonfinite or overflowing nozzle-offset conversion"
            }
            scaled.toInt()
        }
        return payload {
            u8(0); u8(3)
            values.forEachIndexed { axis, value -> u8(1); u8(axis); i32(value) }
        }
    }

    /** Native setter changes RAM before attempting module persistence, which is not modeled. */
    @Synchronized internal fun applyNozzleOffset(axis: Int, value: Float): Int {
        if (axis !in 0..2) return 6
        nozzleOffsets[axis] = value
        return 0
    }

    private fun setNozzleOffsets(bytes: ByteArray): Int {
        if (fdmDeviceId != 13) return 6
        val reader = PayloadReader(bytes)
        reader.u8() // Native ignores module key and extruder index.
        val records = List(reader.u8()) {
            reader.u8()
            reader.u8() to reader.u32().toInt().toFloat() / 1000f
        }
        // Reject malformed framing before effects; native out-of-bounds reads are not modeled.
        reader.finish()
        var result = 0
        for ((axis, value) in records) {
            val range = when (axis) {
                0 -> (26.0 - 1.8)..(26.0 + 1.8)
                1 -> -1.8..1.8
                2 -> (-1.5 - 1.2)..(-1.5 + 1.2)
                else -> null
            }
            if (range != null && value.toDouble() !in range) return 6
            // Unknown axes fail but do not stop the loop; later records can mask the error.
            result = applyNozzleOffset(axis, value)
        }
        return result
    }

    private fun response(request: SacpFrame): ByteArray {
        if (request.commandSet == 4 && request.commandId == 2) {
            // Stock ignores the selector and returns an unmarked, counted response.
            if (stockInventory) return byteArrayOf(0, 0, 0)
            val version = FaultNotifications.INVENTORY_VERSION.toByte()
            require(request.payload.contentEquals(byteArrayOf(version)))
            return byteArrayOf(0, version, 0, 0)
        }
        // This query-only peer has no timers; native peer-wide removal also succeeds when empty.
        if (request.commandSet == 1 && request.commandId == 7)
            return byteArrayOf(if (request.payload.isEmpty()) 6 else 0)
        if (request.commandSet == 0x11 || request.commandSet == 0x12)
            return machining?.response(request) ?: byteArrayOf(9)
        if (machining != null && (request.commandSet == 0x10 || request.commandSet == 0x14)) return byteArrayOf(9)
        if (request.commandSet == 1 && request.commandId == 0x32) return origin(request.payload)
        if (request.commandSet == 1 && request.commandId == 0x31) {
            require(request.payload.size == 1 && request.payload[0].toInt() in 0..1)
            coordinateSystem = request.payload[0].toInt()
            return byteArrayOf(0)
        }
        if (request.commandSet == 0x18 && request.commandId in 1..4)
            return (dryerFixture ?: throw IOException("Simulator dryer command has no registered module")).response(request)
        if (request.commandSet == 0x10 && request.commandId == 7)
            return byteArrayOf(setNozzleOffsets(request.payload).toByte())
        if (request.commandSet == 0x10 && request.commandId == 8) {
            require(request.payload.size == 1)
            return nozzleOffsetsReport()
        }
        when (request.commandSet to request.commandId) {
            0x10 to 2, 0x10 to 4, 0x10 to 6, 0x14 to 2, 0x14 to 3, 0x14 to 4 ->
                return byteArrayOf(setTarget(request).toByte())
        }
        if ((request.commandSet == 0x15 && request.commandId in 1..4) ||
            (request.commandSet == 0x17 && request.commandId in 1..7))
            return accessoryResponse(request)
        if (request.commandSet == 1 && request.commandId == 0x3b) {
            require(request.payload.isEmpty())
            return emergencyButtonPressed?.let { byteArrayOf(0, if (it) 1 else 0) } ?: byteArrayOf(1)
        }
        if (request.commandSet == 1 && request.commandId == 0x30) return coordinatesReport()
        return payload {
            u8(0) // successful result
            when (request.commandSet to request.commandId) {
                1 to 0x21 -> { u8(3); u8(1); u32(123); string("2.8.0 · SIMULATED"); string("SIMULATOR") }
                1 to 0x22 -> {
                    u8(3)
                    XYZ_LIMITS.forEachIndexed { axis, bounds ->
                        u8(axis); fixed(bounds.endInclusive)
                    }
                    u8(3)
                    repeat(3) { u8(it); i32(0) }
                }
                1 to 0x20 -> {
                    val accessoryCount = (if (rotary) 1 else 0) + (if (dryerFixture == null) 0 else 1) + (if (emergencyButtonPressed == null) 0 else 1)
                    when (scenario) {
                        Scenario.FDM_WITH_ACCESSORIES -> { u8(4 + accessoryCount); module(7, fdmDeviceId, if (headOnline) 2 else 5); module(8, 515); module(9, 16, if (enclosureOnline) 2 else 5); module(10, 7, if (purifierOnline) 2 else 5) }
                        Scenario.LASER -> { u8(3 + accessoryCount); module(7, checkNotNull(machining).id, if (headOnline) 2 else 5); module(9, 16, if (enclosureOnline) 2 else 5); module(10, 7, if (purifierOnline) 2 else 5) }
                        Scenario.CNC -> { u8(2 + accessoryCount); module(7, checkNotNull(machining).id, if (headOnline) 2 else 5); module(9, 16, if (enclosureOnline) 2 else 5) }
                        Scenario.OFFLINE_MODULE -> { u8(2 + accessoryCount); module(7, fdmDeviceId, 5); module(8, 515) }
                        Scenario.UNKNOWN_MODULE -> { u8(3 + accessoryCount); module(7, fdmDeviceId, if (headOnline) 2 else 5); module(8, 515); module(10, 400) }
                        else -> { u8(2 + accessoryCount); module(7, fdmDeviceId, if (headOnline) 2 else 5); module(8, 515) }
                    }
                    if (rotary) module(13, 6)
                    dryerFixture?.let { module(11, 17, it.state.moduleStatus) }
                    if (emergencyButtonPressed != null) module(12, 517)
                }
                0x10 to 1 -> {
                    require(request.payload.contentEquals(byteArrayOf(7)))
                    u8(7); u8(if (headOnline) 2 else 5); u8(1)
                    // Source 10:01 uses a never-updated mask; only 10:a0 reports expose the global setting.
                    extruders(true)
                    fans()
                }
                0x14 to 1 -> {
                    require(request.payload.contentEquals(byteArrayOf(8)))
                    bedInfo()
                }
                else -> throw IOException("Simulator does not implement query ${request.commandSet}:${request.commandId}")
            }
        }
    }

    private fun accessoryResponse(request: SacpFrame): ByteArray {
        val enclosure = request.commandSet == 0x15
        val present = scenario == Scenario.FDM_WITH_ACCESSORIES || scenario == Scenario.LASER ||
            (enclosure && scenario == Scenario.CNC)
        if (!present) throw IOException("Simulator accessory command has no registered module")
        val expected = when {
            request.commandId == 1 -> 1
            enclosure && request.commandId == 3 || !enclosure && request.commandId == 4 -> 3
            !enclosure && request.commandId == 6 -> 4
            else -> 2
        }
        if (request.payload.size != expected) return byteArrayOf(6)
        val expectedKey = if (enclosure) 9 else 10
        if ((request.payload[0].toInt() and 255) != expectedKey) return byteArrayOf(7)
        val requiresOnline = if (enclosure) request.commandId != 3 else request.commandId < 4
        if (requiresOnline && !(if (enclosure) enclosureOnline else purifierOnline)) return byteArrayOf(13)
        if (request.commandId == 1) return if (enclosure) enclosureReport() else payload {
            u8(0); u8(10); u8(2); u8(1); u8(if (accessories.purifierWorking) 1 else 0)
            u8(accessories.purifierGear); u8(3); u8(1)
        }
        val value = request.payload[1].toInt() and 255
        if (!enclosure && request.commandId >= 4) {
            if (value !in 0..2) return byteArrayOf(6)
            val bit = 1 shl value
            when (request.commandId) {
                4 -> purifierAutoStart = if (request.payload[2].toInt() != 0) purifierAutoStart or bit else purifierAutoStart and bit.inv()
                5 -> return payload { u8(0); u8(if (purifierAutoStart and bit != 0) 1 else 0) }
                6 -> purifierStopDelays[value] = (request.payload[2].toInt() and 255) or ((request.payload[3].toInt() and 255) shl 8)
                7 -> return payload { u8(0); u16(purifierStopDelays[value]) }
            }
            return byteArrayOf(0) // Settings readback only; lifecycle automation and M500 execution are not modeled.
        }
        if (enclosure && request.commandId == 3) {
            if (value !in 0..2 || (value == 1 && request.payload[2].toInt() == 0)) return byteArrayOf(6)
            val bit = 1 shl value
            enclosureChecks = if (request.payload[2].toInt() != 0) enclosureChecks or bit else enclosureChecks and bit.inv()
            // RAM readback only. Native save_settings dispatches M500 without waiting for flash completion.
            return byteArrayOf(0)
        }
        if (enclosure) {
            // The controller updates this cache only after a successful CAN send; that send is synthetic here.
            accessories = if (request.commandId == 2) accessories.copy(lightPercent = value.coerceAtMost(100))
                else accessories.copy(enclosureFanPercent = value.coerceAtMost(100))
        } else {
            // Setter ACK is not module feedback. Keep the reported fields until the next synthetic module sample.
            if (request.commandId == 2) modulePurifierGear = value.coerceAtMost(3)
            else modulePurifierWorking = value != 0
        }
        return byteArrayOf(0)
    }

    private fun setTarget(request: SacpFrame): Int {
        val bed = request.commandSet == 0x14
        val expected = if (bed && request.commandId == 3) 2 else if (!bed && (request.commandId == 4 || request.commandId == 6)) 3 else 4
        // Native nozzle/combined-bed handlers accept extension bytes; fixed bed handlers require exact lengths.
        if (request.payload.size < expected || (bed && request.commandId != 4 && request.payload.size != expected)) return 6
        val reader = PayloadReader(request.payload)
        val key = reader.u8(); val index = reader.u8()
        if (bed && key != 8) return 7
        if (!bed && request.commandId == 4) {
            if (index !in 0..1) return 6
            adjustments = adjustments.copy(filamentSensorEnabled = reader.u8() == 0)
            return 0
        }
        if (!bed && request.commandId == 6) {
            val speed = reader.u8()
            if (index !in 0..2) return 6
            thermal = if (index == 2) thermal.copy(fan2 = speed) else thermal.copy(fan0 = speed, fan1 = speed)
            return 0
        }
        if (bed && request.commandId == 3) {
            if (index !in 0..1) return 6
            setBedZone(1, if (index == 1) thermal.bed0 else 0)
            thermal = thermal.copy(bedMode = index)
            return 0
        }
        val target = reader.i16()
        if (!bed) {
            if (index !in 0..1) return 6
            thermal = if (index == 0) thermal.copy(nozzle0 = target.coerceIn(0, 300)) else thermal.copy(nozzle1 = target.coerceIn(0, 300))
            return 0
        }
        if (target < 0) return 6
        if (request.commandId == 4) {
            if (index != 0 && index != 1 && index != 255) return 6
            if (index != 255) thermal = thermal.copy(bedMode = index)
            setBedZone(1, if (thermal.bedMode == 1) target else 0)
            setBedZone(0, target)
        } else {
            if (index != 1) setBedZone(0, target)
            if (index != 0) setBedZone(1, target)
        }
        return 0
    }

    /** temperature.h clamps each zone to 110 and both positive zones to 80, including the existing zone. */
    private fun setBedZone(index: Int, target: Int) {
        var inner = if (index == 0) target.coerceAtMost(110) else thermal.bed0
        var outer = if (index == 1) target.coerceAtMost(110) else thermal.bed1
        if (inner > 0 && outer > 0) { inner = inner.coerceAtMost(80); outer = outer.coerceAtMost(80) }
        thermal = thermal.copy(bed0 = inner, bed1 = outer)
    }
}

private val REMOTE_QUERIES = setOf(
    1 to 0x20, 1 to 0x21, 1 to 0x22, 1 to 0x30, 1 to 0x3b,
    0x10 to 1, 0x10 to 8, 0x11 to 1, 0x12 to 0x0a, 0x14 to 1,
    0x15 to 1, 0x17 to 1, 0x18 to 1,
)

private fun PayloadWriter.fixed(value: Double) = i32((value * 1000).toInt())
private fun PayloadWriter.module(key: Int, id: Int, status: Int = 2) {
    u8(key); u16(id); u8(0); u8(status); u32(key.toLong()); u8(1); string("SIM 2.8.0")
}
private fun PayloadWriter.extruder(index: Int, current: Double, target: Double, sensorEnabled: Boolean, filamentPresent: Boolean, activeNozzle: Int, hotendId: Int) {
    // set_hotend_type maps the raw CAN identifier to a model and diameter before SACP reports it.
    val model = when (hotendId) { 0 -> 2; in 1..4 -> 1; else -> 255 }
    val diameter = when (hotendId) { 0, 3 -> 0.4; 1 -> 0.6; 2 -> 0.8; 4 -> 0.2; else -> 0.0 }
    u8(index); u8(if (filamentPresent) 0 else 1); u8(if (sensorEnabled) 0 else 1); u8(if (index == activeNozzle) 1 else 0); u8(model); fixed(diameter); fixed(current); fixed(target)
}
