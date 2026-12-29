package dev.snapmaker.reloaded.jobs

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Test

class ExecutableLinesTest {
    private fun withFile(text: String, test: (Path) -> Unit) {
        val path = Files.createTempFile("progress", ".gcode")
        try {
            Files.write(path, text.toByteArray())
            test(path)
        } finally {
            Files.delete(path)
        }
    }

    @Test fun onlyLfAdvancesTheCursorAndFinalCommandNeedsNoTerminator() = withFile(
        "\uFEFF;色😀\r\n\t \r\nG28; home\r\n;ignore\rG1\nG1 X1\rG1 X2\nM117 café\r"
    ) { path ->
        val index = ExecutableLines.read(path)
        assertEquals(3L, index.total)
        assertEquals(6L, index.lastPhysicalLine)
        assertEquals(listOf(0L, 0L, 0L, 1L, 1L, 2L, 3L), (0L..6L).map(index::consumed))
    }

    @Test fun progressCommandsAndOrcaTailDoNotDelayCompletion() = withFile(
        "  M73 P1 R90; progress\nm73P2\nM730\nM117 M73\nM73;done\n" +
            "; CONFIG_BLOCK_START\n" + "  ; key = G1\n".repeat(10000) + "; CONFIG_BLOCK_END"
    ) { path ->
        val index = ExecutableLines.read(path)
        assertEquals(2L, index.total)
        assertEquals(4L, index.lastPhysicalLine)
        assertEquals(2L, index.consumed(Long.MAX_VALUE))
        assertEquals(1L, index.consumed(3))
    }

    @Test fun startupWaitsAndFinalParkingOverrideTimeButAllowRewinds() = withFile(
        "M73 P0 R2\nG28\nM190 S80\n; waiting\nM109 S250\nG1 X12\nM73 P20 R1\n" +
            "G28\nG01 X5\nM73P80R1\nG28\nM104 S0\nM73 P100 R0\n; config\n"
    ) { path ->
        val index = ExecutableLines.read(path)
        assertTrue(index.preparing(4))
        assertFalse(index.preparing(6))
        assertFalse(index.finishing(8))
        assertTrue(index.finishing(11))
        assertEquals(0, index.remainingMinutes(13))
        assertEquals(1, index.remainingMinutes(10))
        assertEquals(2, index.remainingMinutes(6))
        assertNull(index.remainingMinutes(0))
    }

    @Test fun rewindAcrossWordsAndBlocksMatchesPhysicalPrefixes() {
        val lines = List(4099) { if (it % 5 == 0) "; skip" else "G1" }
        val expected = lines.runningFold(0L) { count, line -> count + if (line == "G1") 1 else 0 }
        withFile(lines.joinToString("\n")) { path ->
            val index = ExecutableLines.read(path)
            for (i in expected.indices.reversed()) assertEquals(expected[i], index.consumed(i.toLong()))
            assertEquals(0L, index.consumed(-1))
        }
    }

    @Test fun largeMetadataAllowsCancellationWithinOneLine() = withFile(
        ";" + "😀".repeat(100000) + "\nM73 P100\n\r"
    ) { path ->
        var checks = 0
        assertThrows(CancellationException::class.java) {
            ExecutableLines.read(path) { if (++checks == 4) throw CancellationException() }
        }
        val index = ExecutableLines.read(path)
        assertEquals(0L, index.lastPhysicalLine)
        assertEquals(0L, index.consumed(100))
    }
}
