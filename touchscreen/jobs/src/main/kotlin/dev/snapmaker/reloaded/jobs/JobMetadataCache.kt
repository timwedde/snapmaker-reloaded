package dev.snapmaker.reloaded.jobs

import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/** Persists parsed descriptive metadata per artifact so library reloads avoid re-scanning G-code files. */
object JobMetadataCache {
    private const val MAGIC = 0x4D455432 // "MET2"
    private const val FILE_NAME = "metadata.bin"

    fun write(directory: Path, metadata: JobMetadata) {
        val staged = directory.resolve(".$FILE_NAME")
        DataOutputStream(Files.newOutputStream(staged).buffered()).use { out ->
            out.writeInt(MAGIC)
            out.writeString(metadata.declaredType)
            out.writeString(metadata.machine)
            out.writeString(metadata.toolhead)
            out.writeLongOpt(metadata.estimatedSeconds)
            out.writeLongOpt(metadata.layers)
            out.writeDoubleOpt(metadata.layerHeightMm)
            out.writeDoubleOpt(metadata.materialGrams)
            val thumb = metadata.thumbnail
            out.writeBoolean(thumb != null)
            if (thumb != null) { out.writeLong(thumb.offset); out.writeLong(thumb.length) }
            out.writeDoubleOpt(metadata.nozzle0DiameterMm)
            out.writeDoubleOpt(metadata.nozzle1DiameterMm)
            out.writeDoubleOpt(metadata.extruder0RetractionMm)
            out.writeDoubleOpt(metadata.extruder1RetractionMm)
            out.writeIntOpt(metadata.declaredToolheadId)
            out.writeLongOpt(metadata.declaredLines)
            out.writeString(metadata.filament0)
            out.writeString(metadata.filament1)
            out.writeDoubleOpt(metadata.nozzle0TargetC)
            out.writeDoubleOpt(metadata.nozzle1TargetC)
            out.writeDoubleOpt(metadata.bedTargetC)
            out.writeDoubleOpt(metadata.materialMeters)
            out.writeByte(when (metadata.isRotate) { null -> 2; true -> 1; false -> 0 })
            out.writeDoubleOpt(metadata.diameterMm)
            out.writeRangeOpt(metadata.xBounds)
            out.writeRangeOpt(metadata.yBounds)
            out.writeRangeOpt(metadata.zBounds)
            out.writeRangeOpt(metadata.bBounds)
            out.writeDoubleOpt(metadata.powerPercent)
            out.writeDoubleOpt(metadata.workSpeedMmMin)
            out.writeDoubleOpt(metadata.jogSpeedMmMin)
            out.writeDoubleOpt(metadata.spindleSpeed)
            out.writeBoolean(metadata.conflictingDeclarations)
            for (axis in "XYZB") out.writeRangeOpt(metadata.inferredBounds[axis])
            out.writeDoubleOpt(metadata.inferredLaserPowerPercent)
            out.writeBoolean(metadata.inferredTime)
        }
        Files.move(staged, directory.resolve(FILE_NAME), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    fun read(directory: Path): JobMetadata? {
        val path = directory.resolve(FILE_NAME)
        if (!Files.isRegularFile(path)) return null
        return try {
            DataInputStream(Files.newInputStream(path).buffered()).use { input ->
                if (input.readInt() != MAGIC) return null
                val meta = JobMetadata(
                    declaredType = input.readString(),
                    machine = input.readString(),
                    toolhead = input.readString(),
                    estimatedSeconds = input.readLongOpt(),
                    layers = input.readLongOpt(),
                    layerHeightMm = input.readDoubleOpt(),
                    materialGrams = input.readDoubleOpt(),
                    thumbnail = if (input.readBoolean()) EncodedThumbnail(input.readLong(), input.readLong()) else null,
                    nozzle0DiameterMm = input.readDoubleOpt(),
                    nozzle1DiameterMm = input.readDoubleOpt(),
                    extruder0RetractionMm = input.readDoubleOpt(),
                    extruder1RetractionMm = input.readDoubleOpt(),
                    declaredToolheadId = input.readIntOpt(),
                    declaredLines = input.readLongOpt(),
                    filament0 = input.readString(),
                    filament1 = input.readString(),
                    nozzle0TargetC = input.readDoubleOpt(),
                    nozzle1TargetC = input.readDoubleOpt(),
                    bedTargetC = input.readDoubleOpt(),
                    materialMeters = input.readDoubleOpt(),
                    isRotate = when (input.readByte().toInt()) { 1 -> true; 0 -> false; 2 -> null; else -> return null },
                    diameterMm = input.readDoubleOpt(),
                    xBounds = input.readRangeOpt(),
                    yBounds = input.readRangeOpt(),
                    zBounds = input.readRangeOpt(),
                    bBounds = input.readRangeOpt(),
                    powerPercent = input.readDoubleOpt(),
                    workSpeedMmMin = input.readDoubleOpt(),
                    jogSpeedMmMin = input.readDoubleOpt(),
                    spindleSpeed = input.readDoubleOpt(),
                    conflictingDeclarations = input.readBoolean(),
                    inferredBounds = buildMap {
                        for (axis in "XYZB") input.readRangeOpt()?.let { put(axis, it) }
                    },
                    inferredLaserPowerPercent = input.readDoubleOpt(),
                    inferredTime = input.readBoolean(),
                )
                if (input.read() != -1) null else meta
            }
        } catch (_: Exception) { null }
    }

    private fun DataOutputStream.writeString(v: String?) { writeBoolean(v != null); if (v != null) writeUTF(v) }
    private fun DataOutputStream.writeLongOpt(v: Long?) { writeBoolean(v != null); if (v != null) writeLong(v) }
    private fun DataOutputStream.writeIntOpt(v: Int?) { writeBoolean(v != null); if (v != null) writeInt(v) }
    private fun DataOutputStream.writeDoubleOpt(v: Double?) { writeBoolean(v != null); if (v != null) writeDouble(v) }
    private fun DataOutputStream.writeRangeOpt(v: ClosedFloatingPointRange<Double>?) {
        writeBoolean(v != null); if (v != null) { writeDouble(v.start); writeDouble(v.endInclusive) }
    }

    private fun DataInputStream.readString(): String? = if (readBoolean()) readUTF() else null
    private fun DataInputStream.readLongOpt(): Long? = if (readBoolean()) readLong() else null
    private fun DataInputStream.readIntOpt(): Int? = if (readBoolean()) readInt() else null
    private fun DataInputStream.readDoubleOpt(): Double? = if (readBoolean()) readDouble() else null
    private fun DataInputStream.readRangeOpt(): ClosedFloatingPointRange<Double>? =
        if (readBoolean()) readDouble()..readDouble() else null
}
