package dev.snapmaker.reloaded.job

import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RecoveryIntentStoreTest {
    @Rule @JvmField val tmp = TemporaryFolder()
    private val identity = RecoveryInfo(0, "a".repeat(32), "part.gcode")

    @Test fun recreatedStoreRejectsBothReplayAndReplacementUntilResolved() {
        val directory = tmp.newFolder().toPath()
        RecoveryIntentStore(directory).beginAttempt(identity, RecoveryAction.RECOVER)
        val restored = RecoveryIntentStore(directory)
        val original = restored.read()
        assertEquals(RecoveryIntent(RecoveryAction.RECOVER, identity.md5!!, identity.fileName!!), original)
        for (action in RecoveryAction.entries) assertThrows(IllegalStateException::class.java) {
            restored.beginAttempt(identity.copy(fileName = "other.gcode"), action)
        }
        assertEquals(original, restored.read())
        restored.clear()
        restored.beginAttempt(identity, RecoveryAction.DECLINE)
        assertEquals(RecoveryAction.DECLINE, RecoveryIntentStore(directory).read()!!.action)
    }

    @Test fun corruptOrUnconfirmedIdentityNeverBecomesPermissionForANewAttempt() {
        val directory = tmp.newFolder().toPath()
        val store = RecoveryIntentStore(directory)
        assertThrows(IllegalArgumentException::class.java) {
            store.beginAttempt(RecoveryInfo(1, null, null), RecoveryAction.DECLINE)
        }
        assertNull(store.read())
        store.beginAttempt(identity, RecoveryAction.DECLINE)
        val file = directory.resolve("recovery-intent.bin")
        val truncated = Files.readAllBytes(file).dropLast(1).toByteArray()
        Files.write(file, truncated)
        assertThrows(Exception::class.java) { RecoveryIntentStore(directory).read() }
        assertThrows(Exception::class.java) { store.beginAttempt(identity, RecoveryAction.RECOVER) }
        assertArrayEquals(truncated, Files.readAllBytes(file))
    }
}
