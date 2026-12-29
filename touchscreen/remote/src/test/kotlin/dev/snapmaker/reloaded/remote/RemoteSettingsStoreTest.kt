package dev.snapmaker.reloaded.remote

import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class RemoteSettingsStoreTest {
    @Test fun settingsRoundTripWithoutDefaultsOnCorruptOrTrailingData() {
        val root = Files.createTempDirectory("remote-settings")
        val file = root.resolve("settings")
        try {
            val store = RemoteSettingsStore(file)
            assertEquals(RemoteSettings(), store.read())
            val configured = RemoteSettings(false, RemoteVerification.EVERY_CONNECTION, false)
            store.write(configured)
            assertEquals(configured, RemoteSettingsStore(file).read())
            for (bad in listOf(byteArrayOf(), byteArrayOf(1, 2, 1), byteArrayOf(1, 0, 1, 0))) {
                Files.write(file, bad)
                assertTrue(runCatching { store.read() }.isFailure)
            }
        } finally { root.toFile().deleteRecursively() }
    }
}
