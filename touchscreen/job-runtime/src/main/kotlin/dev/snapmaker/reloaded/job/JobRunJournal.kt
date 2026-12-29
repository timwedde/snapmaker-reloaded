package dev.snapmaker.reloaded.job

import dev.snapmaker.reloaded.jobs.JobIdentity
import dev.snapmaker.reloaded.jobs.WorkType
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

data class JobRunRecord(val artifactId: String, val identity: JobIdentity, val phase: JobPhase, val action: JobAction?,
    val observedMillis: Long? = null) {
    /** Process restart is not evidence of controller completion or permission to repeat an action. */
    fun restoredState(): JobState = JobState(identity = identity,
        phase = if (phase in setOf(JobPhase.READY, JobPhase.COMPLETED, JobPhase.STOPPED)) phase else JobPhase.UNKNOWN,
        error = "Previous session is disconnected. No operation has been replayed.")
}

internal fun writeAtomicRecord(directory: Path, target: Path, pending: Path, write: (DataOutputStream) -> Unit) {
    Files.createDirectories(directory)
    FileOutputStream(pending.toFile()).use { file ->
        val output = DataOutputStream(file)
        write(output)
        output.flush()
        file.fd.sync()
    }
    Files.move(pending, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
}

internal fun deleteAtomicRecord(target: Path, pending: Path) {
    Files.deleteIfExists(target)
    Files.deleteIfExists(pending)
}

/** One app-private session checkpoint. All methods are blocking and must run off the UI thread. */
class JobRunJournal(private val directory: Path) {
    private val record get() = directory.resolve("job-run.bin")
    private val pending get() = directory.resolve("job-run.pending")

    @Synchronized
    fun write(value: JobRunRecord) {
        require(value.artifactId.isNotEmpty() && value.artifactId !in setOf(".", "..") && value.artifactId.none { it in "/\\\u0000" })
        require(WorkType.fromFileName(value.identity.fileName) == value.identity.workType) { "Filename and job type disagree" }
        require(value.observedMillis == null || value.observedMillis >= 0)
        writeAtomicRecord(directory, record, pending) { output ->
            output.writeUTF("ARTISAN-JOB-RUN-2")
            output.writeUTF(value.artifactId)
            output.writeUTF(value.identity.fileName)
            output.writeUTF(value.identity.originalMd5)
            output.writeUTF(value.identity.originalSha256)
            output.writeLong(value.identity.originalBytes)
            output.writeLong(value.identity.physicalLineCount)
            output.writeUTF(value.phase.name)
            output.writeUTF(value.action?.name ?: "")
            output.writeLong(value.observedMillis ?: -1L)
        }
    }

    @Synchronized
    fun read(): JobRunRecord? {
        if (!Files.exists(record)) return null
        return DataInputStream(Files.newInputStream(record)).use { input ->
            require(input.readUTF() == "ARTISAN-JOB-RUN-2") { "Unsupported simulator session record; close the old simulation to discard it" }
            val id = input.readUTF()
            require(id.isNotEmpty() && id !in setOf(".", "..") && id.none { it in "/\\\u0000" }) { "Invalid artifact reference" }
            val name = input.readUTF(); val md5 = input.readUTF(); val sha = input.readUTF()
            require(md5.length == 32 && sha.length == 64 && (md5 + sha).all { it in '0'..'9' || it in 'a'..'f' }) { "Invalid recorded file identity" }
            val size = input.readLong(); val lines = input.readLong()
            require(size >= 0 && lines in 0..0xffffffffL) { "Invalid recorded size" }
            val phase = JobPhase.valueOf(input.readUTF())
            val action = input.readUTF().takeIf { it.isNotEmpty() }?.let(JobAction::valueOf)
            val observedMillis = input.readLong()
            require(observedMillis >= -1) { "Invalid observed time" }
            require(input.read() == -1) { "Trailing job record bytes" }
            // The immutable controller filename determines the work type, independent of display renames.
            val type = requireNotNull(WorkType.fromFileName(name)) { "Unsupported recorded job filename" }
            JobRunRecord(id, JobIdentity(name, type, md5, sha, size, lines), phase, action, observedMillis.takeIf { it >= 0 })
        }
    }

    @Synchronized
    fun clear() = deleteAtomicRecord(record, pending)
}
