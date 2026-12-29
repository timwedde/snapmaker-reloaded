package dev.snapmaker.reloaded.job

import dev.snapmaker.reloaded.jobs.JobIdentity
import dev.snapmaker.reloaded.jobs.WorkType
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class JobRunJournalTest {
    @Rule @JvmField val tmp = TemporaryFolder()
    private val identity = JobIdentity("test.gcode", WorkType.FDM, "0".repeat(32), "1".repeat(64), 10, 2)

    @Test fun inFlightRecordRestoresUnknownWithoutReplayingAndAtomicReplacementKeepsLatestIdentity() {
        val directory = tmp.newFolder().toPath()
        val journal = JobRunJournal(directory)
        journal.write(JobRunRecord("one", identity, JobPhase.STARTING, JobAction.START))
        val restored = JobRunJournal(directory).read()!!.restoredState()
        assertEquals(JobPhase.UNKNOWN, restored.phase)
        assertFalse(restored.connected)
        assertNull(restored.consumedLines)
        journal.write(JobRunRecord("one", identity, JobPhase.STOPPED, JobAction.STOP, 12345))
        assertEquals(JobPhase.STOPPED, JobRunJournal(directory).read()!!.restoredState().phase)
        assertEquals(12345L, JobRunJournal(directory).read()!!.observedMillis)
        // A crash leaving an incomplete replacement must not supersede the last complete checkpoint.
        Files.write(directory.resolve("job-run.pending"), byteArrayOf(0))
        assertEquals(JobPhase.STOPPED, journal.read()!!.phase)
        journal.clear()
        assertNull(journal.read())
    }

    @Test fun restoreUsesTheControllerFilenameAndRejectsAnInconsistentCheckpoint() {
        val directory = tmp.newFolder().toPath()
        val journal = JobRunJournal(directory)
        for ((file, type) in listOf("mill.cnc" to WorkType.CNC, "cut.NC" to WorkType.LASER)) {
            val job = identity.copy(fileName = file, workType = type)
            val record = JobRunRecord("one", job, JobPhase.WORKING, JobAction.START)
            journal.write(record)
            assertThrows(IllegalArgumentException::class.java) {
                journal.write(record.copy(identity = job.copy(workType = WorkType.FDM)))
            }
            assertEquals(job, JobRunJournal(directory).read()!!.restoredState().identity)
        }
        journal.clear()
    }

    @Test fun corruptRecordCannotBeTreatedAsReadyToRestart() {
        val directory = tmp.newFolder().toPath()
        val journal = JobRunJournal(directory)
        journal.write(JobRunRecord("one", identity, JobPhase.WORKING, JobAction.START))
        Files.write(directory.resolve("job-run.bin"), byteArrayOf(0, 1, 1))
        assertThrows(Exception::class.java) { journal.read() }
    }
}
