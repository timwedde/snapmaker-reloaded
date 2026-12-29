package dev.snapmaker.reloaded.simulator

import dev.snapmaker.reloaded.control.*
import dev.snapmaker.reloaded.job.*
import dev.snapmaker.reloaded.jobs.JobArtifact
import dev.snapmaker.reloaded.jobs.JobIdentity
import dev.snapmaker.reloaded.protocol.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger

class FdmSetupSessionTest {
    private class Progress : FdmSetupProgressStore {
        val saved = mutableMapOf<FdmSetupKey, FdmSetupMilestone>()
        val writes = mutableListOf<FdmSetupMilestone>()
        var failWrite = false
        override suspend fun read(key: FdmSetupKey) = saved[key] ?: FdmSetupMilestone.NONE
        override suspend fun write(key: FdmSetupKey, milestone: FdmSetupMilestone) {
            check(!failWrite) { "Persistence failed" }
            saved[key] = milestone
            writes += milestone
        }
    }

    private class Fixture(
        val progress: Progress = Progress(),
        val machineSerial: Long = 123,
        coldBootAmbientCelsius: Double? = null,
    ) : BaseSessionFixture(coldBootAmbientCelsius = coldBootAmbientCelsius) {
        val opens = AtomicInteger()
        @Volatile var changedNozzleIdentity = false
        @Volatile var savedRecovery = false
        @Volatile var rejectJobIntent = false
        val jobActions = mutableListOf<Pair<JobAction, JobIdentity>>()
        private val transport = intercept(
            readBufferSize = 1024,
            onIncoming = { frame ->
                val reply = when {
                    frame.attribute == 1 && frame.isCommand(1, 0x21) -> frame.withMachineSerial(machineSerial)
                    changedNozzleIdentity && frame.attribute == 1 && frame.isCommand(0x10, 1) ->
                        frame.withPayload { it[9] = 1 }
                    savedRecovery && frame.isRecoveryInfoReply() -> frame.withResult(0)
                    else -> frame
                }
                listOf(reply)
            },
        )
        val setup = FdmSetupSession(scope, { opens.incrementAndGet(); transport }, progress, beforeJobAction = { action, identity ->
            jobActions += action to identity
            check(!rejectJobIntent) { "Durable job intent failed" }
        })
        suspend fun finishLoading() {
            setup.loading.prepare()
            peer.simulateNozzleTemperature(0, 205.0)
            setup.loading.load()
            setup.loading.confirmLoaded()
            peer.simulateNozzleTemperature(1, 220.0)
            setup.loading.load()
            setup.loading.confirmLoaded()
        }
        override suspend fun closeResources() { setup.close() }
    }

    @Test fun recoveryAdmissionProtectsSavedGuideHistoryIncludingCompleteAndStartOver() = runBlocking {
        for (startOver in listOf(false, true)) {
            val progress = Progress().also { it.saved[FdmSetupKey(123, 7)] = FdmSetupMilestone.COMPLETE }
            withFixture(Fixture(progress), timeoutMs = 10000) { f ->
                f.savedRecovery = true
                rejects { f.setup.connect(startOver) }
                assertEquals(FdmSetupMilestone.COMPLETE, progress.saved[FdmSetupKey(123, 7)])
                assertTrue(progress.writes.isEmpty())
                assertTrue(f.setup.state.value.uncertain)
                assertFalse(f.setup.state.value.connected)
                assertFalse(f.setup.loading.state.value.connected)
            }
        }
    }

    @Test fun recoveryAtHandoffCannotCommitMilestoneOrAttachNextGuide() = runBlocking {
        withFixture(Fixture()) { f ->
            f.setup.connect()
            f.finishLoading()
            f.savedRecovery = true
            rejects { f.setup.advance() }
            assertTrue(f.setup.state.value.uncertain)
            assertTrue(f.progress.writes.isEmpty())
            assertFalse(f.setup.z.state.value.connected)
            rejects { f.setup.advance() }
        }
    }

    @Test fun xyJobIntentFailureIsForwardedAndPreventsPrintDispatch() = runBlocking {
        val progress = Progress().also { it.saved[FdmSetupKey(123, 7)] = FdmSetupMilestone.Z_AND_BED }
        val directory = Files.createTempDirectory("setup-xy-intent")
        try {
            withFixture(Fixture(progress)) { f ->
                f.setup.connect()
                val artifact = JobArtifact.import("G1 X1\n".byteInputStream(), directory.resolve("calibration"), "calibrationXY_04_04.gcode")
                f.setup.xy.prepare(artifact, XyHeatingTargets.PLA)
                f.peer.simulateNozzleTemperature(0, 210.0)
                f.peer.simulateNozzleTemperature(1, 210.0)
                f.peer.simulateBedTemperature(0, 60.0)
                f.rejectJobIntent = true
                rejects { f.setup.xy.startCalibrationPrint() }
                assertEquals(listOf(JobAction.START to artifact.identity), f.jobActions)
                assertEquals(0, f.count(0xac, 3))
                assertEquals(XyCalibrationPhase.UNKNOWN, f.setup.xy.state.value.phase)
                assertEquals(FdmSetupMilestone.Z_AND_BED, progress.saved[FdmSetupKey(123, 7)])
                assertTrue(progress.writes.isEmpty())
            }
        } finally { deleteRecursively(directory) }
    }

    @Test fun oneConnectionCompletesLoadingZBedAndXyOnlyThroughExplicitAdvances() = runBlocking {
        val directory = Files.createTempDirectory("first-use-fdm")
        // The full four-stage sequence now exceeds30s at native500ms report cadence.
        try {
            withFixture(Fixture(), timeoutMs = 35000) { f ->
                f.setup.connect()
                rejects { f.setup.advance() }
                assertEquals(FdmSetupStage.LOADING, f.setup.state.value.stage)
                f.finishLoading()
                assertEquals(FdmSetupStage.LOADING, f.setup.state.value.stage)
                assertEquals(listOf(150.0, 150.0), f.setup.loading.state.value.fdm!!.extruders.map { it.targetTemperature })
                f.setup.advance()
                assertEquals(FdmSetupStage.Z, f.setup.state.value.stage)
                assertEquals(FdmSetupMilestone.LOADED, f.progress.saved[FdmSetupKey(123, 7)])
                rejects { f.setup.advance() }
                f.peer.simulateZProbeReturn(0, 20.0); f.peer.simulateZProbeReturn(1, 21.5)
                f.setup.z.begin(ZCalibrationProcedure.AUTOMATIC)
                f.setup.z.next(); f.setup.z.save()
                val offsets = f.setup.z.state.value.rightNozzleOffsets
                f.setup.advance()
                assertEquals(FdmSetupStage.BED, f.setup.state.value.stage)
                assertEquals(listOf(FdmSetupMilestone.LOADED), f.progress.writes)
                assertTrue(f.setup.bed.state.value.coordinates!!.homed)
                f.setup.prepareBed(2)
                assertEquals(65, f.setup.bed.state.value.requestedBedTemperature)
                f.peer.simulateNozzleTemperature(0, 150.0)
                f.peer.simulateBedTemperature(0, 65.0); f.peer.simulateBedTemperature(1, 65.0)
                f.setup.bed.refresh(); f.setup.bed.startProbing()
                repeat(4) { assertTrue(f.peer.advanceAutoBedProbe(20.0)) }
                f.setup.bed.state.first { it.phase == AutoBedCalibrationPhase.PROBED }
                rejects { f.setup.advance() }
                f.setup.bed.save(); f.setup.advance()
                assertEquals(FdmSetupStage.XY, f.setup.state.value.stage)
                assertEquals(offsets, f.setup.z.state.value.rightNozzleOffsets)
                val artifact = JobArtifact.import("G1 X1\n".byteInputStream(), directory.resolve("calibration"), "calibrationXY_04_04.gcode")
                f.setup.xy.prepare(artifact, XyHeatingTargets.PLA)
                f.peer.simulateNozzleTemperature(0, 210.0); f.peer.simulateNozzleTemperature(1, 210.0)
                f.peer.simulateBedTemperature(0, 60.0); f.peer.simulateBedTemperature(1, 60.0)
                f.setup.xy.startCalibrationPrint()
                f.setup.xy.state.first { it.job.phase == JobPhase.WORKING }
                assertEquals(listOf(JobAction.START to artifact.identity), f.jobActions)
                assertTrue(f.peer.advance())
                f.peer.state.first { !it.awaitingBatch && it.acceptedBatches == 1 }
                assertTrue(f.peer.advance())
                f.setup.xy.state.first { it.job.phase == JobPhase.COMPLETED }
                f.setup.xy.reviewCalibrationPrint(); f.setup.xy.applyCorrection(); f.setup.xy.exitCalibration()
                rejects { f.setup.advance() }
                f.setup.xy.finish(); f.setup.advance()
                assertEquals(FdmSetupStage.COMPLETE, f.setup.state.value.stage)
                assertEquals(listOf(FdmSetupMilestone.LOADED, FdmSetupMilestone.Z_AND_BED, FdmSetupMilestone.COMPLETE), f.progress.writes)
                assertTrue(f.setup.state.value.connected)
                assertEquals(1, f.opens.get())
                rejects { f.setup.connect() }
            }
        } finally { deleteRecursively(directory) }
    }

    @Test fun changedNozzleIdentityMakesHandoffUnknownAndCannotResumeOrReplay() = runBlocking {
        withFixture(Fixture(), timeoutMs = 20000) { f ->
            f.setup.connect(); f.finishLoading()
            f.changedNozzleIdentity = true
            rejects { f.setup.advance() }
            assertEquals(FdmSetupStage.LOADING, f.setup.state.value.stage)
            assertTrue(f.setup.state.value.uncertain)
            assertTrue(f.progress.writes.isEmpty())
            assertFalse(f.setup.z.state.value.connected)
            f.changedNozzleIdentity = false
            rejects { f.setup.advance() }; rejects { f.setup.connect() }
            assertEquals(1, f.opens.get())
        }
    }

    @Test fun restoredMilestonesAttachGuideWithoutReplayingProcedureCommands() = runBlocking {
        // Recovery eligibility is part of Z admission; AC07 is not flash-erasure proof.
        val admission = setOf(1 to 0, 1 to 7, 4 to 2, 1 to 0x20, 1 to 0x21, 1 to 0x30, 0x10 to 1, 0x10 to 8, 0x14 to 1, 0xac to 7)
        listOf(FdmSetupMilestone.LOADED to FdmSetupStage.Z,
            FdmSetupMilestone.Z_AND_BED to FdmSetupStage.XY,
            FdmSetupMilestone.COMPLETE to FdmSetupStage.COMPLETE).forEach { (milestone, stage) ->
            val progress = Progress().also { it.saved[FdmSetupKey(123, 7)] = milestone }
            withFixture(Fixture(progress, coldBootAmbientCelsius = 25.0), timeoutMs = 10000) { f ->
                f.setup.connect()
                assertEquals(stage, f.setup.state.value.stage)
                assertEquals(milestone, f.setup.state.value.completedMilestone)
                val pairs = f.requests.map { it.commandSet to it.commandId }
                assertTrue("Restore replayed procedure commands: ${pairs.filter { it !in admission }}", pairs.all { it in admission })
                assertTrue(progress.writes.isEmpty())
                if (stage == FdmSetupStage.Z) {
                    assertEquals(ZCalibrationPhase.READY, f.setup.z.state.value.phase)
                    assertFalse(f.setup.z.state.value.coordinates!!.homed)
                }
                if (stage == FdmSetupStage.XY) assertEquals(XyCalibrationPhase.READY, f.setup.xy.state.value.phase)
            }
        }
    }

    @Test fun machineSerialIsolatesHistoryAndStartOverOnlyClearsConnectedMachine() = runBlocking {
        val progress = Progress().also { it.saved[FdmSetupKey(123, 7)] = FdmSetupMilestone.COMPLETE }
        progress.saved[FdmSetupKey(123, 42)] = FdmSetupMilestone.LOADED
        withFixture(Fixture(progress, machineSerial = 456), timeoutMs = 10000) { other ->
            other.setup.connect()
            assertEquals(FdmSetupStage.LOADING, other.setup.state.value.stage)
            assertEquals(FdmSetupMilestone.COMPLETE, progress.saved[FdmSetupKey(123, 7)])
        }
        withFixture(Fixture(progress), timeoutMs = 10000) { restart ->
            restart.setup.connect(startOver = true)
            assertEquals(FdmSetupStage.LOADING, restart.setup.state.value.stage)
            assertEquals(FdmSetupMilestone.NONE, progress.saved[FdmSetupKey(123, 7)])
            assertEquals(FdmSetupMilestone.LOADED, progress.saved[FdmSetupKey(123, 42)])
        }
    }

    @Test fun interruptedZRestoresItsGuideFromLastWholeMilestoneAndNeverBed() = runBlocking {
        val progress = Progress()
        withFixture(Fixture(progress), timeoutMs = 30000) { first ->
            first.setup.connect(); first.finishLoading(); first.setup.advance()
            first.peer.simulateZProbeReturn(0, 20.0)
            first.peer.simulateZProbeReturn(1, 21.5)
            first.setup.z.begin(ZCalibrationProcedure.AUTOMATIC)
            assertEquals(ZCalibrationPhase.ACTIVE, first.setup.z.state.value.phase)
        }
        withFixture(Fixture(progress), timeoutMs = 10000) { restored ->
            restored.setup.connect()
            assertEquals(FdmSetupStage.Z, restored.setup.state.value.stage)
            assertEquals(ZCalibrationPhase.READY, restored.setup.z.state.value.phase)
            assertFalse(restored.setup.bed.state.value.connected)
        }
    }

    @Test fun failedDurableWriteBlocksHandoffAndCannotBeRetriedInSameSession() = runBlocking {
        withFixture(Fixture(), timeoutMs = 30000) { f ->
            f.setup.connect(); f.finishLoading()
            f.progress.failWrite = true
            rejects { f.setup.advance() }
            assertTrue(f.setup.state.value.uncertain)
            assertFalse(f.setup.z.state.value.connected)
            assertTrue(f.progress.saved.isEmpty())
            f.progress.failWrite = false
            rejects { f.setup.advance() }
        }
    }

    @Test fun unknownSerialCannotReadOrWriteSharedGuideHistory() = runBlocking {
        val progress = Progress().also { it.saved[FdmSetupKey(0, 7)] = FdmSetupMilestone.COMPLETE }
        withFixture(Fixture(progress, machineSerial = 0), timeoutMs = 10000) { f ->
            rejects { f.setup.connect(startOver = true) }
            assertFalse(f.setup.state.value.connected)
            assertTrue(f.setup.state.value.uncertain)
            assertEquals(FdmSetupMilestone.COMPLETE, progress.saved[FdmSetupKey(0, 7)])
            assertTrue(progress.writes.isEmpty())
        }
    }
}
