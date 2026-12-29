package dev.snapmaker.reloaded.remote

import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class FileRemoteTrustStoreTest {
    @Test fun trustSurvivesReopeningWithoutPersistingBearerTokens() {
        val root = Files.createTempDirectory("remote-trust")
        val file = root.resolve("clients")
        try {
            val first = FileRemoteTrustStore(file)
            assertFalse(first.contains("client-one"))
            first.remember("client-one")
            val second = FileRemoteTrustStore(file)
            assertTrue(second.contains("client-one"))
            second.remember("client-two")
            assertTrue(first.contains("client-two"))
            assertFalse(first.contains(""))
            for (stored in Files.readAllLines(file)) {
                assertFalse(first.contains(stored)) // A leaked stored fingerprint is not the bearer token.
                assertFalse(stored.contains("client-"))
            }
        } finally { root.toFile().deleteRecursively() }
    }
    @Test fun corruptOrUnwritableStorageCannotSilentlyGrantTrust() {
        val root = Files.createTempDirectory("remote-trust-failure")
        try {
            val corrupt = root.resolve("corrupt")
            Files.writeString(corrupt, "invalid record")
            assertThrows(IllegalStateException::class.java) { FileRemoteTrustStore(corrupt).contains("client") }
            val blocker = root.resolve("not-a-directory")
            Files.writeString(blocker, "preserve")
            val store = FileRemoteTrustStore(blocker.resolve("clients"))
            assertTrue(runCatching { store.remember("client") }.isFailure)
            assertFalse(store.contains("client"))
            assertEquals("preserve", Files.readString(blocker))
        } finally { root.toFile().deleteRecursively() }
    }
}
