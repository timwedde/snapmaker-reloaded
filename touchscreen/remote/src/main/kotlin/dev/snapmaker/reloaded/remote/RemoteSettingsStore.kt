package dev.snapmaker.reloaded.remote

import java.io.DataInputStream
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

data class RemoteSettings(val enabled: Boolean = true,
    val verification: RemoteVerification = RemoteVerification.REMEMBER_CLIENTS, val safeMode: Boolean = true)

/** Private replacement-app settings. No stock-data import or format migration. */
class RemoteSettingsStore(file: Path) {
    private val file = file.toAbsolutePath().normalize()
    @Synchronized fun read(): RemoteSettings {
        if (!Files.exists(file)) return RemoteSettings()
        return DataInputStream(Files.newInputStream(file)).use { input ->
            val enabled = input.readUnsignedByte()
            val verification = input.readUnsignedByte()
            val safe = input.readUnsignedByte()
            check(enabled in 0..1 && verification in 0..1 && safe in 0..1 && input.read() == -1) { "Invalid remote settings" }
            RemoteSettings(enabled == 1, if (verification == 0) RemoteVerification.REMEMBER_CLIENTS else RemoteVerification.EVERY_CONNECTION, safe == 1)
        }
    }
    @Synchronized fun write(settings: RemoteSettings) = writeRemoteRecord(file, byteArrayOf(
        if (settings.enabled) 1 else 0,
        if (settings.verification == RemoteVerification.REMEMBER_CLIENTS) 0 else 1,
        if (settings.safeMode) 1 else 0))
}

internal fun writeRemoteRecord(file: Path, bytes: ByteArray) {
    Files.createDirectories(file.parent)
    val temporary = Files.createTempFile(file.parent, ".remote-", ".pending")
    try {
        FileOutputStream(temporary.toFile()).use { output -> output.write(bytes); output.fd.sync() }
        Files.move(temporary, file, ATOMIC_MOVE, REPLACE_EXISTING)
    } finally { Files.deleteIfExists(temporary) }
}
