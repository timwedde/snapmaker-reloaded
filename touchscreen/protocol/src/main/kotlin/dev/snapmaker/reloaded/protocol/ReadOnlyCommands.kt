package dev.snapmaker.reloaded.protocol

data class ModuleInfo(val key: Int, val deviceId: Int, val subIndex: Int, val status: Int,
    val serialNumber: Long, val hardwareVersion: Int, val firmwareVersion: String)
data class ProductInfo(val model: Int, val hardwareVersion: Int, val serialNumber: Long,
    val firmwareVersion: String, val productSerialNumber: String)
data class AxisValue(val axis: Int, val value: Double)
/** Native size lengths are thousandths; home offsets are unscaled float-to-int assignments.
 * Preserve those words: zero cannot establish that a fractional home offset was absent.
 */
data class MachineDimensions(val lengths: List<AxisValue>, val homeOffsetWords: Map<Int, Int>)
data class CoordinateInfo(val homed: Boolean, val coordinateSystem: Int, val offsetAligned: Boolean,
    val coordinates: List<AxisValue>, val originOffsets: List<AxisValue>)
data class ExtruderInfo(val index: Int, val filamentStatus: Int, val filamentDetectionStatus: Int,
    val activeStatus: Int, val nozzleType: Int, val nozzleDiameter: Double,
    val currentTemperature: Double, val targetTemperature: Double)
data class FanInfo(val index: Int, val type: Int, val speed: Int)
data class FdmStatus(val key: Int, val status: Int, val extruderStatus: Int,
    val extruders: List<ExtruderInfo>, val fans: List<FanInfo>)
data class BedZone(val index: Int, val currentTemperature: Double, val targetTemperature: Int)
data class BedStatus(val key: Int, val zones: List<BedZone>, val workMode: Int)

data class CncStatus(val key: Int, val status: Int, val active: Boolean, val runState: Int,
    val controlMode: Int, val currentPower: Int, val targetPower: Int,
    val currentRpm: Long, val targetRpm: Long)
data class EnclosureDoorCheck(val workType: Int, val enabled: Boolean)
data class EnclosureStatus(val key: Int, val status: Int, val lightLevel: Int,
    val doorChecks: List<EnclosureDoorCheck>, val doorOpen: Boolean, val fanSpeed: Int)
data class PurifierStatus(val key: Int, val status: Int, val externalPower: Boolean,
    val fanWorking: Boolean, val fanGear: Int, val filterLifetimeLevel: Int, val filterPresent: Boolean)
data class LaserSafetyLock(val enabled: Boolean)

/** Only these audited queries are exposed to the initial runtime. */
class ReadOnlyRequest<T> internal constructor(
    val commandSet: Int,
    val commandId: Int,
    val payload: ByteArray,
    private val parser: (PayloadReader) -> T,
) {
    fun decodeResponse(payload: ByteArray): T = readPayload(payload) { reader ->
        val result = reader.u8()
        if (result != 0) throw ProtocolException("Controller rejected query $commandSet:$commandId (result $result)")
        parser(reader)
    }
}

object ReadOnlyCommands {
    /** A400 virtual module517 registers 01:3b. This reads the GPIO, not restart readiness. */
    fun emergencyStopPressed(): ReadOnlyRequest<Boolean> = ReadOnlyRequest(1, 0x3b, byteArrayOf()) { r ->
        when (r.u8()) {
            0 -> false
            1 -> true
            else -> throw ProtocolException("Invalid emergency-stop button state")
        }
    }

    fun modules(): ReadOnlyRequest<List<ModuleInfo>> = ReadOnlyRequest(1, 0x20, byteArrayOf()) { r ->
        r.array { ModuleInfo(r.u8(), r.u16(), r.u8(), r.u8(), r.u32(), r.u8(), r.string()) }
    }

    fun productInfo(): ReadOnlyRequest<ProductInfo> = ReadOnlyRequest(1, 0x21, byteArrayOf()) { r ->
        ProductInfo(r.u8(), r.u8(), r.u32(), r.string(), r.string())
    }

    fun machineDimensions(): ReadOnlyRequest<MachineDimensions> = ReadOnlyRequest(1, 0x22, byteArrayOf()) { r ->
        val lengths = r.array { AxisValue(r.u8(), r.fixed()) }
        val offsets = r.array { r.u8() to r.u32().toInt() }
        if (lengths.map { it.axis }.sorted() != listOf(0, 1, 2) || lengths.any { it.value <= 0 } ||
            offsets.map { it.first }.sorted() != listOf(0, 1, 2))
            throw ProtocolException("Machine dimensions require positive XYZ lengths and unique XYZ offset words")
        MachineDimensions(lengths, offsets.toMap())
    }

    fun dryerStatus(moduleKey: Int): ReadOnlyRequest<DryerStatus> = ReadOnlyRequest(0x18, 1, key(moduleKey)) { r ->
        val result = DryerStatus(r.u8(), r.u8(), r.dryerReadings())
        if (result.key != moduleKey) throw ProtocolException("Dryer response module key mismatch")
        result
    }

    fun coordinates(): ReadOnlyRequest<CoordinateInfo> = ReadOnlyRequest(1, 0x30, byteArrayOf(0)) { r ->
        CoordinateInfo(r.u8() == 0, r.u8(), r.u8() != 0,
            r.array { AxisValue(r.u8(), r.fixed()) }, r.array { AxisValue(r.u8(), r.fixed()) })
    }

    // The source query's filamentDetectionStatus uses a stale mask; use 10:a0 reports for enablement.
    fun fdmStatus(moduleKey: Int): ReadOnlyRequest<FdmStatus> = ReadOnlyRequest(0x10, 1, key(moduleKey)) { r ->
        val result = FdmStatus(r.u8(), r.u8(), r.u8(), r.array { r.extruderInfo() },
            r.array { r.fanInfo() })
        if (result.key != moduleKey) throw ProtocolException("FDM response module key mismatch")
        result
    }

    /** Dual-head controller RAM offsets for the right nozzle relative to the left.
     * The source ignores the request key and does not echo it; inventory/ownership is caller-owned.
     */
    fun rightNozzleOffsets(moduleKey: Int): ReadOnlyRequest<List<AxisValue>> = ReadOnlyRequest(0x10, 8, key(moduleKey)) { r ->
        val offsets = r.array {
            if (r.u8() != 1) throw ProtocolException("Offset response is not for the right nozzle")
            AxisValue(r.u8(), r.fixed())
        }
        if (offsets.map { it.axis }.sorted() != listOf(0, 1, 2)) throw ProtocolException("Offset response must contain XYZ once each")
        offsets
    }

    fun bedStatus(moduleKey: Int): ReadOnlyRequest<BedStatus> = ReadOnlyRequest(0x14, 1, key(moduleKey)) { r ->
        val result = r.bedStatus()
        if (result.key != moduleKey) throw ProtocolException("Bed response module key mismatch")
        result
    }

    // toolhead_cnc.h CNCToolHeadInfo is packed; run_state precedes control_mode on the wire.
    fun cncStatus(moduleKey: Int): ReadOnlyRequest<CncStatus> = ReadOnlyRequest(0x11, 1, key(moduleKey)) { r ->
        val result = CncStatus(r.u8(), r.u8(), r.bool(), r.u8(), r.u8(), r.u8(), r.u8(), r.u32(), r.u32())
        if (result.key != moduleKey) throw ProtocolException("CNC response module key mismatch")
        result
    }

    fun enclosureStatus(moduleKey: Int): ReadOnlyRequest<EnclosureStatus> = ReadOnlyRequest(0x15, 1, key(moduleKey)) { r ->
        val result = r.enclosureStatus()
        if (result.key != moduleKey) throw ProtocolException("Enclosure response module key mismatch")
        result
    }

    fun purifierStatus(moduleKey: Int): ReadOnlyRequest<PurifierStatus> = ReadOnlyRequest(0x17, 1, key(moduleKey)) { r ->
        val result = PurifierStatus(r.u8(), r.u8(), r.bool(), r.bool(), r.u8(), r.u8(), r.bool())
        if (result.key != moduleKey) throw ProtocolException("Purifier response module key mismatch")
        result
    }

    // hmi_cb_get_safety_lock returns only result + safety_lock, without an echoed module key.
    fun laserSafetyLock(moduleKey: Int): ReadOnlyRequest<LaserSafetyLock> = ReadOnlyRequest(0x12, 0x0a, key(moduleKey)) { r ->
        LaserSafetyLock(r.bool())
    }

    private fun key(value: Int): ByteArray = moduleKeyPayload(value)
}

internal fun PayloadReader.extruderInfo() =
    ExtruderInfo(u8(), u8(), u8(), u8(), u8(), fixed(), fixed(), fixed())

internal fun PayloadReader.fanInfo() = FanInfo(u8(), u8(), u8())

internal fun PayloadReader.bedStatus() =
    BedStatus(u8(), array { BedZone(u8(), fixed(), u16()) }, u8())

internal fun PayloadReader.enclosureStatus() = EnclosureStatus(u8(), u8(), u8(),
    array { EnclosureDoorCheck(u8(), bool()) }, bool(), u8())
