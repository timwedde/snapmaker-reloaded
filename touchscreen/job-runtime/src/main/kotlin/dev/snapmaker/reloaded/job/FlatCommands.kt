package dev.snapmaker.reloaded.job

import java.nio.file.Files
import java.nio.file.Path

// JobArtifact strips semicolon comments before streaming. Reject even compact
// G1X1B0 words, since B0 can move an axis whose current angle is nonzero.
internal fun requireFlatCommands(canonical: Path) {
    Files.newInputStream(canonical).use { input ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) return
            for (index in 0 until count) {
                val byte = buffer[index].toInt()
                check(byte != 'B'.code && byte != 'b'.code) { "Flat job contains a possible B-axis command" }
            }
        }
    }
}
