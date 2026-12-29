package dev.snapmaker.reloaded.job

import java.io.DataInputStream
import java.nio.file.Files
import java.nio.file.Path

enum class RecoveryAction { RECOVER, DECLINE }
data class RecoveryIntent(val action: RecoveryAction, val md5: String, val fileName: String)

/** App intent only, never a copy of controller flash. Blocking calls belong on I/O threads. */
class RecoveryIntentStore(private val directory: Path) {
    private val file get() = directory.resolve("recovery-intent.bin")
    private val pending get() = directory.resolve("recovery-intent.pending")

    @Synchronized fun read(): RecoveryIntent? {
        if (!Files.exists(file)) return null
        return DataInputStream(Files.newInputStream(file)).use { input ->
            check(input.readUTF() == "ARTISAN-RECOVERY-INTENT-1") { "Unknown recovery intent format" }
            val intent = RecoveryIntent(RecoveryAction.valueOf(input.readUTF()), input.readUTF(), input.readUTF())
            JobWire.validateIdentity(intent.md5, intent.fileName)
            check(input.read() == -1) { "Trailing recovery intent bytes" }
            intent
        }
    }

    /** Finish this write before sending either recovery or decline. An uncertain attempt cannot be replaced. */
    @Synchronized fun beginAttempt(info: RecoveryInfo, action: RecoveryAction) {
        require(info.result == 0) { "No confirmed controller recovery identity" }
        val md5 = requireNotNull(info.md5)
        val name = requireNotNull(info.fileName)
        JobWire.validateIdentity(md5, name)
        check(read() == null) { "Recovery action was already attempted; its outcome must be resolved first" }
        writeAtomicRecord(directory, file, pending) { output ->
            output.writeUTF("ARTISAN-RECOVERY-INTENT-1")
            output.writeUTF(action.name)
            output.writeUTF(md5)
            output.writeUTF(name)
        }
    }

    /** Caller must establish resolution; closing a connection is not a resolution. */
    @Synchronized fun clear() = deleteAtomicRecord(file, pending)
}
