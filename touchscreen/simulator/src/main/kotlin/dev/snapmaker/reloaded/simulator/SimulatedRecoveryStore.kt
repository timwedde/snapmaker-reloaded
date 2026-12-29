package dev.snapmaker.reloaded.simulator

import dev.snapmaker.reloaded.job.StartJob
import java.io.DataInputStream
import java.security.DigestInputStream
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.io.DataOutputStream
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/** Synthetic controller flash only; app action intent belongs to RecoveryIntentStore. */
class SimulatedRecoveryStore(private val directory: Path) {
    private val file get() = directory.resolve("simulated-controller.bin")
    private val temporary get() = directory.resolve("simulated-controller.pending")

    @Synchronized fun save(checkpoint: SimulatedRecoveryRecord): SimulatedRecoveryRecord {
        write(checkpoint)
        return checkpoint
    }
    @Synchronized fun read(): SimulatedRecoveryRecord? {
        if (!Files.exists(file)) return null
        val hash = MessageDigest.getInstance("SHA-256")
        val stream = DigestInputStream(Files.newInputStream(file), hash)
        return DataInputStream(stream).use { input ->
            require(input.readUTF() == "ARTISAN-SIMULATED-RECOVERY-8") { "Unsupported simulator checkpoint; discard only the synthetic checkpoint files as documented in the README" }
            val md5 = input.readUTF(); val name = input.readUTF()
            val checkpoint = SimulatedRecoveryRecord(StartJob(md5, name, input.readInt()), input.readLong(), input.readInt(),
                List(2) { input.readShort().toInt() }, List(2) { input.readShort().toInt() },
                SimulatedThermalState(input.readUnsignedShort(), input.readUnsignedShort(),
                    input.readUnsignedShort(), input.readUnsignedShort(), input.readUnsignedByte(),
                    input.readUnsignedByte(), input.readUnsignedByte(), input.readUnsignedByte()),
                SimulatedAdjustmentState(input.readInt(), input.readInt(), input.readBoolean()), input.readBoolean())
            validate(checkpoint)
            stream.on(false)
            val expected = ByteArray(32).also(input::readFully)
            require(hash.digest().contentEquals(expected)) { "Simulated checkpoint checksum mismatch" }
            require(input.read() == -1) { "Trailing simulated checkpoint bytes" }
            checkpoint
        }
    }
    @Synchronized fun clear() { Files.deleteIfExists(temporary); Files.deleteIfExists(file) }

    private fun write(record: SimulatedRecoveryRecord) {
        validate(record)
        Files.createDirectories(directory)
        FileOutputStream(temporary.toFile()).use { stream ->
            val hash = MessageDigest.getInstance("SHA-256")
            val digest = DigestOutputStream(stream, hash)
            val output = DataOutputStream(digest)
            output.writeUTF("ARTISAN-SIMULATED-RECOVERY-8")
            output.writeUTF(record.identity.md5); output.writeUTF(record.identity.fileName)
            output.writeInt(record.identity.workType); output.writeLong(record.nextLine)
            output.writeInt(record.toolheadId)
            record.feedratePercent.forEach(output::writeShort)
            record.flowPercent.forEach(output::writeShort)
            with(record.thermal) {
                output.writeShort(nozzle0); output.writeShort(nozzle1)
                output.writeShort(bed0); output.writeShort(bed1); output.writeByte(bedMode)
                output.writeByte(fan0); output.writeByte(fan1); output.writeByte(fan2)
            }
            with(record.adjustments) {
                output.writeInt(liveZ0); output.writeInt(liveZ1); output.writeBoolean(filamentSensorEnabled)
            }
            output.writeBoolean(record.accessoriesPresent)
            output.flush()
            digest.on(false)
            output.write(hash.digest())
            output.flush(); stream.fd.sync()
        }
        Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }
    private fun validate(record: SimulatedRecoveryRecord) {
        val identity = record.identity
        require(identity.workType == 0 && record.toolheadId in setOf(0, 13))
        require(identity.md5.length == 32 && identity.md5.all { it in '0'..'9' || it in 'a'..'f' })
        require(Charsets.UTF_8.newEncoder().canEncode(identity.fileName) && identity.fileName.isNotEmpty() && '\u0000' !in identity.fileName && identity.fileName.toByteArray(Charsets.UTF_8).size <= 127)
        require(record.nextLine in 0..0xffffffffL)
        require(record.feedratePercent.size == 2 && record.flowPercent.size == 2)
        require((record.feedratePercent + record.flowPercent).all { it in Short.MIN_VALUE..Short.MAX_VALUE })
    }
}
