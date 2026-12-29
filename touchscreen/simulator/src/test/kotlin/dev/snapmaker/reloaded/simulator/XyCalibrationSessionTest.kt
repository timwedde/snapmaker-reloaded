package dev.snapmaker.reloaded.simulator

import dev.snapmaker.reloaded.control.ControllerSession
import dev.snapmaker.reloaded.controller.BedCommands
import dev.snapmaker.reloaded.controller.BedHeatMode
import dev.snapmaker.reloaded.controller.Extruder
import dev.snapmaker.reloaded.controller.CoordinateSystem
import dev.snapmaker.reloaded.controller.MotionCommands
import dev.snapmaker.reloaded.control.XyOffsetPhase
import dev.snapmaker.reloaded.job.FilamentRefillStep
import dev.snapmaker.reloaded.job.JobPhase
import dev.snapmaker.reloaded.job.XyCalibrationPhase
import dev.snapmaker.reloaded.job.XyCalibrationSession
import dev.snapmaker.reloaded.job.XyHeatingTargets
import dev.snapmaker.reloaded.jobs.JobArtifact
import dev.snapmaker.reloaded.protocol.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class XyCalibrationSessionTest {
    private class Fixture(scenario: JobScenario = JobScenario.NORMAL) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val reportScope = SimulationReportClock(scope).scope
        val peer = SimulatedJobController(scenario, subscriptionScope = reportScope)
        val requests = CopyOnWriteArrayList<SacpFrame>()
        val opens = AtomicInteger()
        private val directory = Files.createTempDirectory("xy-calibration-session")
        val calibration = JobArtifact.import("G1 X1\nG1 X2\n".byteInputStream(),
            directory.resolve("calibration"), "calibrationXY_04_04.gcode")
        val verification = JobArtifact.import("G1 X3\n".byteInputStream(),
            directory.resolve("verification"), "calibrationXY.gcode")
        @Volatile var nativeOriginOffset = 0.0
        @Volatile var invalidCoordinateAxes = false
        @Volatile var savedRecovery = false
        @Volatile var rejectOffsetReply = false
        @Volatile var mismatchNozzleTarget = false
        @Volatile var interruptFirstHeater = false
        @Volatile var suppressFilamentCompletion = false
        val filamentCompletionSuppressed = CompletableDeferred<Unit>()
        @Volatile var suppressExitCompletion = false
        val exitCompletionSuppressed = CompletableDeferred<Unit>()
        private val transport = InterceptingTransport(
            peer = peer,
            readBufferSize = 1024,
            onOutgoing = { frame ->
                if (frame.attribute == 0) {
                    requests.add(frame)
                    if (interruptFirstHeater && frame.commandSet == 0x10 && frame.commandId == 2) {
                        interruptFirstHeater = false
                        val fault = MachineFault(0, 13, 1)
                        peer.reportFault(FaultNotification.Raised(fault, listOf(5)))
                        peer.reportFault(FaultNotification.Cleared(listOf(fault), emptyList()))
                    }
                }
                frame
            },
            onIncoming = { frame ->
                if (suppressFilamentCompletion && frame.attribute == 0 &&
                    frame.commandSet == 0x10 && frame.commandId == 0x0c) {
                    filamentCompletionSuppressed.complete(Unit)
                    return@InterceptingTransport emptyList()
                }
                if (suppressExitCompletion && frame.attribute == 0 &&
                    frame.commandSet == 0xa0 && frame.commandId == 0x0c) {
                    exitCompletionSuppressed.complete(Unit)
                    return@InterceptingTransport emptyList()
                }
                val reply = if (rejectOffsetReply && frame.attribute == 1 &&
                    frame.commandSet == 0x10 && frame.commandId == 7)
                    frame.copy(payload = byteArrayOf(1))
                else if (frame.attribute == 1 && frame.commandSet == 0xac && frame.commandId == 7 && savedRecovery)
                    frame.copy(payload = byteArrayOf(0))
                else if (frame.attribute == 1 && frame.commandSet == 1 && frame.commandId == 0x30) {
                    val bytes = frame.payload.copyOf()
                    payload { i32((nativeOriginOffset * 1000).toInt()) }.copyInto(bytes, 22)
                    if (invalidCoordinateAxes) bytes[10] = 0 // Duplicate X replaces Y.
                    frame.copy(payload = bytes)
                }
                else if (mismatchNozzleTarget && frame.attribute == 1 &&
                    frame.commandSet == 0x10 && frame.commandId == 1) {
                    // 10:01 header + array count + first extruder's five bytes/diameter/current.
                    val bytes = frame.payload.copyOf()
                    payload { i32(211000) }.copyInto(bytes, 18)
                    frame.copy(payload = bytes)
                } else frame
                listOf(reply)
            },
        )
        val controller = ControllerSession(scope, { opens.incrementAndGet(); transport })
        val session = XyCalibrationSession(scope, controller)
        fun count(set: Int, id: Int) = requests.count { it.commandSet == set && it.commandId == id }
        fun heat() {
            peer.simulateNozzleTemperature(0, 210.0)
            peer.simulateNozzleTemperature(1, 210.0)
            peer.simulateBedTemperature(0, 60.0)
        }
        suspend fun attach() { controller.connect(); session.attach() }
        suspend fun start() {
            attach()
            session.prepare(calibration, XyHeatingTargets.PLA)
            heat()
            session.startCalibrationPrint()
            session.state.first { it.job.phase == JobPhase.WORKING }
        }
        suspend fun completePrint() {
            assertTrue(peer.advance())
            peer.state.first { !it.awaitingBatch && it.acceptedBatches == 1 }
            assertTrue(peer.advance())
            session.state.first { it.job.phase == JobPhase.COMPLETED }
        }
        suspend fun adjusting() { start(); completePrint(); session.reviewCalibrationPrint() }
        suspend fun close() {
            try { session.detach() } finally {
                controller.close()
                scope.coroutineContext[Job]!!.cancelAndJoin()
                Files.walk(directory).use { paths ->
                    paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
                }
            }
        }
    }
    private suspend fun fixture(scenario: JobScenario = JobScenario.NORMAL, block: suspend (Fixture) -> Unit) {
        val f = Fixture(scenario)
        try { withTimeout(30000) { block(f) } } finally { f.close() }
    }

    @Test fun workingAndPausedPrintTemperatureChangesUseReadbackAndNativeBedLimits() = runBlocking {
        fixture { f ->
            f.start()
            f.session.setNozzleTemperature(Extruder.LEFT, 0)
            assertEquals(0.0, f.session.state.value.fdm!!.extruders.single { it.index == 0 }.targetTemperature, 0.0)
            f.session.setNozzleTemperature(Extruder.RIGHT, 300)
            assertEquals(300.0, f.session.state.value.fdm!!.extruders.single { it.index == 1 }.targetTemperature, 0.0)
            f.session.setBedTemperature(110)
            assertEquals(listOf(110, 0), f.session.state.value.bed!!.zones.sortedBy { it.index }.map { it.targetTemperature })
            val whole = BedCommands.heatMode(f.session.state.value.bed!!.key, BedHeatMode.GLOBAL)
            assertEquals(0, whole.decodeImmediateResult(f.controller.request(whole.commandSet, whole.commandId, whole.payload)))
            f.session.pausePrint()
            f.session.state.first { it.job.phase == JobPhase.PAUSED }
            f.session.setBedTemperature(110)
            assertEquals(1, f.session.state.value.bed!!.workMode)
            assertEquals(listOf(80, 80), f.session.state.value.bed!!.zones.sortedBy { it.index }.map { it.targetTemperature })
            assertEquals(JobPhase.PAUSED, f.session.state.value.job.phase)
            assertEquals(0, f.count(0xac, 5))
        }
    }

    @Test fun pausedFilamentRefillRequiresGuidedRemovalInsertionHeatAndActiveNozzleWithoutAutoResume() = runBlocking {
        fixture { f ->
            f.start()
            rejects { f.session.prepareFilament() }
            f.session.pausePrint()
            f.session.state.first { it.job.phase == JobPhase.PAUSED }
            f.session.setNozzleTemperature(Extruder.LEFT, 0)
            f.session.prepareFilament()
            assertEquals(listOf(210.0, 210.0), f.session.state.value.fdm!!.extruders.sortedBy { it.index }.map { it.targetTemperature })
            assertEquals(FilamentRefillStep.REMOVE, f.session.state.value.filamentRefill!!.step)
            rejects { f.session.loadFilament(Extruder.LEFT) }
            f.peer.simulateFilamentPresence(0, false)
            f.session.refresh()
            assertEquals(FilamentRefillStep.INSERT, f.session.state.value.filamentRefill!!.step)
            rejects { f.session.loadFilament(Extruder.LEFT) }
            f.peer.simulateNozzleTemperature(0, 180.0)
            f.peer.simulateFilamentPresence(0, true)
            f.session.refresh()
            assertEquals(FilamentRefillStep.READY, f.session.state.value.filamentRefill!!.step)
            rejects { f.session.loadFilament(Extruder.RIGHT) }
            rejects { f.session.loadFilament(Extruder.LEFT) }
            assertEquals(0, f.count(0x10, 9))
            f.peer.simulateNozzleTemperature(0, 210.0)
            f.peer.reportExtruders()
            f.session.state.first { !it.busy && it.filamentRefill?.step == FilamentRefillStep.COMPLETE }
            assertEquals(FilamentRefillStep.COMPLETE, f.session.state.value.filamentRefill!!.step)
            assertEquals(1, f.count(0x10, 9))
            f.session.refresh()
            assertEquals(1, f.count(0x10, 9))
            assertEquals(JobPhase.PAUSED, f.session.state.value.job.phase)
            assertEquals(0, f.count(0xac, 5))
            f.peer.simulateActiveNozzle(1)
            f.session.refresh()
            assertNull(f.session.state.value.filamentRefill)
        }
    }

    @Test fun rapidFaultClearDuringFilamentPreparationBlocksTheSecondHeaterAndRetiresGuidance() = runBlocking {
        fixture { f ->
            f.start()
            f.session.pausePrint()
            f.session.state.first { it.job.phase == JobPhase.PAUSED }
            val heaters = f.count(0x10, 2)
            f.interruptFirstHeater = true
            rejects { f.session.prepareFilament() }
            assertEquals(heaters + 1, f.count(0x10, 2))
            assertEquals(XyCalibrationPhase.UNKNOWN, f.session.state.value.phase)
            assertNull(f.session.state.value.filamentRefill)
            rejects { f.session.loadFilament(Extruder.LEFT) }
            rejects { f.session.setNozzleTemperature(Extruder.LEFT, 210) }
            assertEquals(0, f.count(0x10, 9))
            assertEquals(0, f.count(0xac, 5))
        }
    }

    @Test fun filamentLoadWaitsForExecutionResultAndDetachCannotClaimCompletion() = runBlocking {
        fixture { f ->
            f.start()
            f.session.pausePrint()
            f.session.state.first { it.job.phase == JobPhase.PAUSED }
            f.peer.simulateFilamentPresence(0, false)
            f.session.prepareFilament()
            assertEquals(FilamentRefillStep.INSERT, f.session.state.value.filamentRefill!!.step)
            f.suppressFilamentCompletion = true
            f.peer.simulateFilamentPresence(0, true)
            f.peer.reportExtruders()
            f.filamentCompletionSuppressed.await()
            assertTrue(f.session.state.value.busy)
            assertEquals(FilamentRefillStep.READY, f.session.state.value.filamentRefill!!.step)
            f.session.detach()
            assertNotEquals(FilamentRefillStep.COMPLETE, f.session.state.value.filamentRefill?.step)
            assertEquals(0, f.count(0xac, 5))
        }
    }

    @Test fun rejectedAutomaticFilamentLoadCannotReplayWhenMotionBecomesAvailable() = runBlocking {
        fixture { f ->
            f.start()
            f.session.pausePrint()
            f.session.state.first { it.job.phase == JobPhase.PAUSED }
            f.peer.simulateFilamentPresence(0, false)
            f.session.prepareFilament()
            f.peer.simulateMotionBlocked(true)
            f.peer.simulateFilamentPresence(0, true)
            f.peer.reportExtruders()
            f.session.state.first { !it.busy && it.error != null && it.filamentRefill == null }
            assertEquals(1, f.count(0x10, 9))
            f.peer.simulateMotionBlocked(false)
            val previous = f.controller.fdmReports.value
            f.peer.reportExtruders()
            f.controller.fdmReports.first { it !== previous }
            assertNull(f.session.state.value.filamentRefill)
            assertEquals(1, f.count(0x10, 9))
            assertEquals(0, f.count(0xac, 5))
        }
    }

    @Test fun machineFrameSelectionAndNativeOriginsAllowUnhomedPreparationAndToolOffsetChanges() = runBlocking {
        fixture { f ->
            f.controller.connect()
            val work = MotionCommands.coordinateSystem(CoordinateSystem.WORK)
            assertEquals(0, work.decodeImmediateResult(f.controller.request(work.commandSet, work.commandId, work.payload)))
            f.peer.simulateHomed(false)
            f.nativeOriginOffset = 26.0
            f.session.attach()
            assertEquals(0, f.controller.query(ReadOnlyCommands.coordinates()).coordinateSystem)
            f.session.prepare(f.calibration, XyHeatingTargets.PLA)
            assertEquals(1, f.count(1, 0x35))
            f.heat()
            f.nativeOriginOffset = -1.5
            f.session.startCalibrationPrint()
            f.session.state.first { it.job.phase == JobPhase.WORKING }
            f.completePrint()
            f.nativeOriginOffset = 0.0
            f.session.reviewCalibrationPrint()
            assertEquals(XyCalibrationPhase.ADJUSTING, f.session.state.value.phase)
        }
    }

    @Test fun invalidCoordinatesOrSavedRecoveryPreventPreparationAndJobAdmission() = runBlocking {
        fixture { f ->
            f.attach()
            f.invalidCoordinateAxes = true
            rejects { f.session.prepare(f.calibration, XyHeatingTargets.PLA) }
            assertEquals(0, f.count(0x10, 2))
            f.invalidCoordinateAxes = false
            f.savedRecovery = true
            rejects { f.session.prepare(f.calibration, XyHeatingTargets.PLA) }
            assertEquals(0, f.count(0x10, 2))
            f.savedRecovery = false
            f.session.prepare(f.calibration, XyHeatingTargets.PLA)
            f.heat()
            f.savedRecovery = true
            rejects { f.session.startCalibrationPrint() }
            f.savedRecovery = false
            f.invalidCoordinateAxes = true
            rejects { f.session.startCalibrationPrint() }
            f.invalidCoordinateAxes = false
            f.peer.simulateHomed(false)
            rejects { f.session.startCalibrationPrint() }
            assertEquals(0, f.count(0xa0, 0))
            assertEquals(0, f.count(0xac, 3))
        }
        fixture { f ->
            f.savedRecovery = true
            rejects { f.attach() }
            assertEquals(0, f.count(1, 0x31))
            assertEquals(0, f.count(1, 0x35))
            assertEquals(0, f.count(0x10, 2))
        }
    }

    @Test fun failedHomeCompletionCannotPrepareHeatersOrEnterCalibration() = runBlocking {
        fixture { f ->
            f.peer.simulateHomed(false)
            f.peer.simulateHomeResult(2)
            f.attach()
            rejects { f.session.prepare(f.calibration, XyHeatingTargets.PLA) }
            assertEquals(XyCalibrationPhase.UNKNOWN, f.session.state.value.phase)
            assertEquals(1, f.count(1, 0x35))
            assertEquals(0, f.count(0x10, 2))
            assertEquals(0, f.count(0x14, 4))
            rejects { f.session.startCalibrationPrint() }
            assertEquals(0, f.count(0xa0, 0))
        }
    }

    @Test fun onlyTheAttachedStageReceivesControllerEventsAndDetachAllowsAHandoff() = runBlocking {
        fixture { f ->
            f.controller.connect()
            f.controller.subscribeControllerState()
            f.peer.simulateControllerState(31)
            f.controller.controllerReports.first { it?.records?.singleOrNull()?.mode == ControllerMode.XY_CALIBRATION }
            assertEquals(XyCalibrationPhase.READY, f.session.state.value.phase)
            assertFalse(f.session.state.value.connected)
            assertNull(f.session.state.value.error)
            f.peer.simulateControllerState(null)
            f.controller.controllerReports.first { it?.records?.singleOrNull()?.mode == ControllerMode.IDLE }
            f.session.attach()
            f.session.detach()
            val detached = f.session.state.value
            val xyObserved = CompletableDeferred<Unit>()
            val nextStage = ControllerSession.Events(onControllerState = {
                if (it.mode == ControllerMode.XY_CALIBRATION) xyObserved.complete(Unit)
            })
            f.controller.attach(nextStage)
            try {
                f.peer.simulateControllerState(31)
                xyObserved.await()
                assertEquals(detached, f.session.state.value)
                assertEquals(3, f.controller.query(ReadOnlyCommands.productInfo()).model)
                assertEquals(1, f.opens.get())
            } finally { f.controller.detach(nextStage) }
        }
    }

    @Test fun rejectedStageAttachmentCannotAbortOrDetachTheCurrentOwner() = runBlocking {
        fixture { f ->
            f.controller.connect()
            val currentStage = ControllerSession.Events()
            f.controller.attach(currentStage)
            try {
                rejects { f.session.attach() }
                assertTrue(f.controller.connected)
                f.session.detach()
                assertTrue(f.controller.connected)
                assertEquals(3, f.controller.query(ReadOnlyCommands.productInfo()).model)
            } finally { f.controller.detach(currentStage) }
        }
    }

    @Test fun oneConnectionOwnsCalibrationCorrectionExitAndVerificationIncludingEarlyCompletions() = runBlocking {
        for (scenario in listOf(JobScenario.NORMAL, JobScenario.EARLY_COMPLETION)) fixture(scenario) { f ->
            f.adjusting()
            assertEquals(XyCalibrationPhase.ADJUSTING, f.session.state.value.phase)
            f.session.selectCorrection(1, -1)
            f.session.applyCorrection()
            assertEquals(XyCalibrationPhase.APPLIED, f.session.state.value.phase)
            assertEquals(XyOffsetPhase.ACCEPTED, f.session.state.value.offsets!!.phase)
            assertEquals(2, f.count(0x10, 7))
            f.session.exitCalibration()
            assertEquals(XyCalibrationPhase.EXITED, f.session.state.value.phase)
            f.session.startVerification(f.verification)
            f.session.state.first { it.job.phase == JobPhase.WORKING }
            f.completePrint()
            f.session.reviewVerification()
            assertEquals(XyCalibrationPhase.CHECK_RESULT, f.session.state.value.phase)
            f.session.finish()
            assertEquals(XyCalibrationPhase.FINISHED, f.session.state.value.phase)
            assertEquals(1, f.opens.get())
            assertEquals(2, f.count(0xac, 3))
            assertEquals(1, f.count(0xa0, 0))
            assertEquals(1, f.count(0xa0, 6))
            assertNull(f.peer.state.value.error)
        }
    }

    @Test fun offsetsRequireBothSuccessfulJobCompletionAndNativeCalibrationState() = runBlocking {
        fixture { f ->
            f.start()
            rejects { f.session.reviewCalibrationPrint() }
            rejects { f.session.applyCorrection() }
            assertEquals(0, f.count(0x10, 8)); assertEquals(0, f.count(0x10, 7))
            f.completePrint()
            // Drain stale reports before asking for a fresh observation in each phase.
            f.peer.simulateControllerState(32)
            f.controller.query(ReadOnlyCommands.productInfo())
            rejects { f.session.reviewCalibrationPrint() }
            assertEquals(0, f.count(0x10, 8)); assertEquals(0, f.count(0x10, 7))
            f.peer.simulateControllerState(31, true)
            f.controller.query(ReadOnlyCommands.productInfo())
            rejects { f.session.reviewCalibrationPrint() }
            assertEquals(0, f.count(0x10, 8))
            f.peer.simulateControllerState(null)
            f.controller.query(ReadOnlyCommands.productInfo())
            f.session.reviewCalibrationPrint()
            assertEquals(XyCalibrationPhase.ADJUSTING, f.session.state.value.phase)
            assertEquals(1, f.count(0x10, 8))
        }
    }

    @Test fun ambiguousPartialCorrectionCannotReplayExitOrVerify() = runBlocking {
        fixture { f ->
            f.adjusting()
            f.session.selectCorrection(1, 1)
            f.rejectOffsetReply = true // Peer executes X before this injected save failure is returned.
            rejects { f.session.applyCorrection() }
            assertEquals(XyCalibrationPhase.UNKNOWN, f.session.state.value.phase)
            assertEquals(XyOffsetPhase.UNKNOWN, f.session.state.value.offsets!!.phase)
            assertEquals(1, f.count(0x10, 7))
            f.rejectOffsetReply = false
            rejects { f.session.applyCorrection() }
            rejects { f.session.exitCalibration() }
            rejects { f.session.startVerification(f.verification) }
            assertEquals(1, f.count(0x10, 7))
            assertEquals(0, f.count(0xa0, 6))
            assertEquals(1, f.count(0xac, 3))
        }
    }

    @Test fun detachingAnActiveWorkflowKeepsTheControllerAndDoesNotStopExitOrCoolTheMachine() = runBlocking {
        fixture { f ->
            f.start()
            val beforeClose = f.requests.size
            f.session.detach()
            val closingRequests = f.requests.drop(beforeClose)
            assertTrue(closingRequests.none { (it.commandSet == 0xac && it.commandId == 6) ||
                (it.commandSet == 0xa0 && it.commandId == 6) ||
                (it.commandSet == 0x10 && it.commandId == 2) ||
                (it.commandSet == 0x14 && it.commandId == 4) })
            assertTrue(f.peer.state.value.started)
            assertTrue(f.controller.connected)
            assertFalse(f.session.state.value.connected)
            assertEquals(1, f.opens.get())
        }
    }

    @Test fun preparationUsesInnerBedAndStartRequiresFreshThermalReadinessAndExactTargets() = runBlocking {
        fixture { f ->
            f.attach(); f.session.prepare(f.calibration, XyHeatingTargets.PLA)
            assertEquals(0, f.session.state.value.bed!!.workMode)
            assertEquals(listOf(60, 0), f.session.state.value.bed!!.zones.sortedBy { it.index }.map { it.targetTemperature })
            rejects { f.session.startCalibrationPrint() }
            f.heat(); f.peer.simulateNozzleTemperature(1, 206.9)
            rejects { f.session.startCalibrationPrint() }
            assertEquals(0, f.count(0xac, 3)); assertEquals(0, f.count(0xa0, 0))
            f.heat(); f.session.refresh()
            assertTrue(f.session.state.value.temperaturesReady)
            f.mismatchNozzleTarget = true
            rejects { f.session.startCalibrationPrint() }
            assertEquals(0, f.count(0xac, 3)); assertEquals(0, f.count(0xa0, 0))
        }
    }

    @Test fun pauseResumeStopRequiresExplicitCancelAndCancelNeverRewritesAcceptedOffsets() = runBlocking {
        fixture { f ->
            f.start()
            rejects { f.session.cancel() }
            f.session.pausePrint(); f.session.state.first { it.job.phase == JobPhase.PAUSED }
            f.session.resumePrint(); f.session.state.first { it.job.phase == JobPhase.WORKING }
            f.session.stopPrint(); f.session.state.first { it.job.phase == JobPhase.STOPPED }
            assertEquals(0, f.count(0xa0, 6))
            f.session.cancel()
            assertEquals(XyCalibrationPhase.CANCELLED, f.session.state.value.phase)
            assertEquals(1, f.count(0xa0, 6))
            assertArrayEquals(byteArrayOf(0), f.requests.single { it.commandSet == 0xa0 && it.commandId == 6 }.payload)
            assertTrue(f.session.state.value.fdm!!.extruders.all { it.targetTemperature == 0.0 })
            assertTrue(f.session.state.value.bed!!.zones.all { it.targetTemperature == 0 })
        }
        fixture { f ->
            f.adjusting(); f.session.selectCorrection(1, -1); f.session.applyCorrection()
            val accepted = f.session.state.value.offsets!!.observed
            f.session.cancel()
            assertEquals(XyCalibrationPhase.CANCELLED, f.session.state.value.phase)
            assertEquals(accepted, f.session.state.value.offsets!!.observed)
            assertEquals(2, f.count(0x10, 7))
        }
    }

    @Test fun rapidPreparationFaultClearCannotRestorePreparedPlanButAllowsExplicitCancellation() = runBlocking {
        fixture { f ->
            f.attach(); f.interruptFirstHeater = true
            rejects { f.session.prepare(f.calibration, XyHeatingTargets.PLA) }
            assertEquals(XyCalibrationPhase.UNKNOWN, f.session.state.value.phase)
            assertTrue(f.session.state.value.faults!!.restrictions.isEmpty())
            assertEquals(1, f.count(0x10, 2))
            rejects { f.session.startCalibrationPrint() }
            rejects { f.session.reviewCalibrationPrint() }
            f.session.cancel()
            assertEquals(XyCalibrationPhase.CANCELLED, f.session.state.value.phase)
            assertTrue(f.session.state.value.fdm!!.extruders.all { it.targetTemperature == 0.0 })
            assertEquals(0, f.count(0xac, 3))
        }
    }

    @Test fun missingExitExecutionResultCannotEnterVerificationAndCloseCancelsThePendingExit() = runBlocking {
        fixture { f ->
            f.adjusting(); f.session.applyCorrection(); f.suppressExitCompletion = true
            val exiting = launch { f.session.exitCalibration() }
            f.exitCompletionSuppressed.await()
            assertEquals(XyCalibrationPhase.APPLIED, f.session.state.value.phase)
            assertTrue(f.session.state.value.busy)
            rejects { f.session.startVerification(f.verification) }
            assertEquals(1, f.count(0xac, 3))
            f.session.detach(); exiting.join()
            assertTrue(exiting.isCancelled)
            assertNotEquals(XyCalibrationPhase.EXITED, f.session.state.value.phase)
            assertEquals(1, f.count(0xa0, 6))
        }
    }
}
