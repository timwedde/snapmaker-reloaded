package dev.snapmaker.reloaded.simulator

import dev.snapmaker.reloaded.job.StartJob
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class SimulatedRecoveryStoreTest {
    @Test fun syntheticFlashSurvivesRestartAndRejectsCorruption() {
        val root = Files.createTempDirectory("simulated-recovery-store")
        try {
            val store = SimulatedRecoveryStore(root)
            val data = SimulatedRecoveryRecord(StartJob("0".repeat(32), "part.gcode", 0), 42,
                feedratePercent = listOf(175, 100), flowPercent = listOf(100, 90),
                thermal = SimulatedThermalState(250, 220, 80, 80, 1, 128, 128, 255),
                adjustments = SimulatedAdjustmentState(-500, 375, false), accessoriesPresent = true)
            val first = store.save(data)
            val restarted = SimulatedRecoveryStore(root)
            assertEquals(first, restarted.read())
            assertEquals(data, restarted.read()!!)
            val file = root.resolve("simulated-controller.bin")
            val corrupted = Files.readAllBytes(file)
            corrupted[corrupted.size - 33] = (corrupted[corrupted.size - 33].toInt() xor 1).toByte()
            Files.write(file, corrupted)
            assertThrows(IllegalArgumentException::class.java) { restarted.read() }
            restarted.clear()
            assertNull(restarted.read())
        } finally { Files.walk(root).use { it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) } }
    }
}
