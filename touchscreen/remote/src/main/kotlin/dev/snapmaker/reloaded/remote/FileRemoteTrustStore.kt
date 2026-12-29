package dev.snapmaker.reloaded.remote

import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest

/** One instance per private trust file. Calls perform I/O; no stock defaults or migration. */
class FileRemoteTrustStore(file: Path) : RemoteTrustStore {
    private val file = file.toAbsolutePath().normalize()
    private fun fingerprint(token: String) = RemoteFileReceiver.toHex(
        MessageDigest.getInstance("SHA-256").digest(token.toByteArray(Charsets.UTF_8))
    )
    private fun read(): Set<String> {
        if (!Files.exists(file)) return emptySet()
        return Files.readAllLines(file, Charsets.US_ASCII).also { values ->
            check(values.all { value -> value.length == 64 && value.all { it in '0'..'9' || it in 'a'..'f' } }) {
                "Invalid remote trust data"
            }
        }.toSet()
    }
    @Synchronized override fun contains(token: String): Boolean = token.isNotEmpty() && fingerprint(token) in read()
    @Synchronized override fun remember(token: String) {
        require(token.isNotEmpty())
        val values = read().toMutableSet()
        if (!values.add(fingerprint(token))) return
        writeRemoteRecord(file, values.sorted().joinToString("\n", postfix = "\n").toByteArray(Charsets.US_ASCII))
    }
}
