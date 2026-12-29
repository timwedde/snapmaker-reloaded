package dev.snapmaker.reloaded.simulator

import dev.snapmaker.reloaded.control.*
import dev.snapmaker.reloaded.controller.Extruder
import dev.snapmaker.reloaded.controller.FdmCommands
import dev.snapmaker.reloaded.protocol.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test

class AutoBedCalibrationSessionTest {
    private class Fixture(scenario: JobScenario = JobScenario.NORMAL, recovery: SimulatedRecoveryRecord? = null) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val reportScope = SimulationReportClock(scope).scope
        val peer = SimulatedJobController(scenario, recovery = recovery, subscriptionScope = reportScope)
        val requests = java.util.concurrent.CopyOnWriteArrayList<SacpFrame>()
        val abortSent = CompletableDeferred<Unit>()
        val exitSent = CompletableDeferred<Unit>()
        @Volatile var rewriteProgressSequence = false
        @Volatile var duplicateProgress = false
        @Volatile var earlyProgressBeforeRejectedStart = false
        @Volatile var interruptStart = false
        @Volatile var abortResult: Int? = null
        @Volatile var startResult: Int? = null
        @Volatile var invalidFdmReport = false
        @Volatile var originXShift = 0
        private val transport = InterceptingTransport(
            peer = peer,
            readBufferSize = 1024,
            onOutgoing = { frame ->
                if (frame.attribute == 0) {
                    requests.add(frame)
                    if (interruptStart && frame.commandSet == 0xa0 && frame.commandId == 3) {
                        interruptStart = false
                        val fault = MachineFault(0, 13, 1)
                        peer.reportFault(FaultNotification.Raised(fault, listOf(8)))
                        peer.reportFault(FaultNotification.Cleared(listOf(fault), emptyList()))
                    }
                }
                frame
            },
            afterOutgoing = { frames ->
                for (frame in frames) if (frame.attribute == 0 && frame.commandSet == 0xa0) {
                    if (frame.commandId == 9) abortSent.complete(Unit)
                    if (frame.commandId == 6) exitSent.complete(Unit)
                }
            },
            onIncoming = { frame ->
                val frames = when {
                    frame.commandSet == 0xa0 && frame.commandId == 3 && startResult != null ->
                        listOf(frame.copy(payload = byteArrayOf(checkNotNull(startResult).toByte())))
                    invalidFdmReport && frame.commandSet == 0x10 && frame.commandId == 0xa0 ->
                        listOf(frame.copy(payload = frame.payload.copyOf(3).also { it[2] = 0 }))
                    frame.commandSet == 0xa0 && frame.commandId == 0x0e && abortResult != null ->
                        listOf(frame.copy(payload = byteArrayOf(checkNotNull(abortResult).toByte())))
                    earlyProgressBeforeRejectedStart && frame.commandSet == 0xa0 && frame.commandId == 3 -> {
                        val reports = listOf(1, 2, 4, 3).map { point -> frame.copy(commandId = 0xa1,
                            payload = byteArrayOf(0, point.toByte(), 0)) }
                        reports + frame.copy(payload = byteArrayOf(17))
                    }
                    frame.commandSet == 0xa0 && frame.commandId == 0xa1 -> {
                        val report = if (rewriteProgressSequence) frame.copy(sequence = (frame.sequence + 1) and 65535) else frame
                        if (duplicateProgress) listOf(report, report) else listOf(report)
                    }
                    else -> listOf(frame)
                }
                frames.map { value ->
                    if (value.commandSet == 1 && value.commandId == 0x30 && originXShift != 0) {
                        val body = value.payload.copyOf()
                        java.nio.ByteBuffer.wrap(body).order(java.nio.ByteOrder.LITTLE_ENDIAN).putInt(22, originXShift)
                        value.copy(payload = body)
                    } else value
                }
            },
        )
        val controller = ControllerSession(scope, { transport })
        val session = AutoBedCalibrationSession(scope, controller)
        fun count(set: Int, id: Int) = requests.count { it.commandSet == set && it.commandId == id }
        suspend fun close() { session.detach(); controller.close(); scope.coroutineContext[Job]!!.cancelAndJoin() }
    }

    @Test fun shiftedMachineFrameAndQueuedProbeMotionRemainValidUntilExplicitSave() = runBlocking {
        withTimeout(15000) {
            val f = Fixture()
            try {
                f.originXShift = 5000
                f.controller.connect()
                f.controller.request(1, 0x31, byteArrayOf(1))
                f.session.attach()
                assertEquals(0, f.session.state.value.coordinates!!.coordinateSystem)
                assertEquals(5.0, f.session.state.value.coordinates!!.originOffsets.single { it.axis == 0 }.value, 0.0)
                f.session.prepare(2, 0); f.session.startProbing()
                f.peer.simulateControllerState(ControllerMode.AUTO_BED_LEVELING.code, motionQueued = true)
                f.peer.reportControllerState()
                f.controller.query(ReadOnlyCommands.productInfo())
                assertEquals(AutoBedCalibrationPhase.PROBING, f.session.state.value.phase)
                repeat(4) { f.peer.advanceAutoBedProbe(0.4) }
                f.session.state.first { it.phase == AutoBedCalibrationPhase.PROBED }
                rejects { f.session.save() }
                assertEquals(AutoBedCalibrationPhase.PROBED, f.session.state.value.phase)
                assertEquals(0, f.count(0xa0, 6))
                f.peer.simulateControllerState(null)
                f.session.save()
                assertEquals(AutoBedCalibrationPhase.SAVED, f.session.state.value.phase)
            } finally { f.close() }
        }
    }

    @Test fun transientForeignModeInvalidatesProbingEvenAfterReturnToCalibration() = runBlocking {
        withTimeout(15000) {
            val f = Fixture()
            try {
                f.controller.connect(); f.session.attach(); f.session.prepare(2, 0); f.session.startProbing()
                f.peer.simulateControllerState(ControllerMode.EMERGENCY_STOP.code)
                f.peer.reportControllerState()
                f.peer.simulateControllerState(null)
                f.peer.reportControllerState()
                f.controller.query(ReadOnlyCommands.productInfo())
                assertEquals(AutoBedCalibrationPhase.UNKNOWN, f.session.state.value.phase)
                repeat(4) { f.peer.advanceAutoBedProbe(0.4) }
                rejects { f.session.save() }
                assertEquals(0, f.count(0xa0, 6))
            } finally { f.close() }
        }
    }

    @Test fun recoveryAdmissionRejectsBeforeCoordinateSelectionOrCalibrationEffects() = runBlocking {
        val f = Fixture(recovery = SimulatedRecoveryRecord(dev.snapmaker.reloaded.job.StartJob("a".repeat(32), "old.gcode", 0), 10))
        try {
            f.controller.connect()
            rejects { f.session.attach() }
            assertFalse(f.session.state.value.connected)
            assertFalse(f.requests.any { it.commandSet == 0xa0 || it.commandSet == 1 && it.commandId in setOf(0x31, 0x34, 0x35) })
        } finally { f.close() }
    }

    @Test fun lateProgressCannotRestoreAStartWithUnknownOutcome() = runBlocking {
        withTimeout(15000) {
            val f = Fixture()
            try {
                f.controller.connect(); f.session.attach(); f.session.prepare(2, 0)
                f.startResult = 6
                rejects { f.session.startProbing() }
                repeat(4) { f.peer.advanceAutoBedProbe(0.4) }
                f.controller.query(ReadOnlyCommands.productInfo())
                assertEquals(AutoBedCalibrationPhase.UNKNOWN, f.session.state.value.phase)
                assertEquals(0, f.session.state.value.coverage)
                rejects { f.session.save() }
                assertEquals(0, f.count(0xa0, 6))
            } finally { f.close() }
        }
    }

    @Test fun stageConstructionIsPassiveAndNormalDetachLeavesControllerUsable() = runBlocking {
        withTimeout(15000) {
            val f = Fixture()
            try {
                assertTrue(f.requests.isEmpty())
                rejects { f.session.prepare(2, 0) }
                f.controller.connect()
                assertFalse(f.session.state.value.connected)
                f.session.attach()
                f.session.prepare(2, 0)
                f.session.cancel()
                f.session.detach()
                assertTrue(f.controller.connected)
                val retired = f.session.state.value
                f.peer.reportExtruders()
                f.peer.reportControllerState()
                assertEquals(3, f.controller.query(ReadOnlyCommands.productInfo()).model)
                assertEquals(retired, f.session.state.value)
                rejects { f.session.prepare(2, 0) }
            } finally { f.close() }
        }
    }

    @Test fun rapidRepeatedSequenceCoverageRequiresExplicitSaveAndBedOnlyCooldown() = runBlocking {
        withTimeout(20000) {
            for (scenario in listOf(JobScenario.NORMAL, JobScenario.EARLY_COMPLETION)) {
                val f = Fixture(scenario)
                try {
                    f.peer.simulateHomed(false)
                    f.duplicateProgress = true
                    f.controller.connect(); f.session.attach(); f.session.prepare(3, 0); f.session.startProbing()
                    rejects { f.session.save() }
                    assertEquals(1, f.session.state.value.activePoint)
                    f.peer.advanceAutoBedProbe(0.4)
                    f.session.state.first { it.coverage == 1 }
                    assertEquals(2, f.session.state.value.activePoint)
                    f.peer.advanceAutoBedProbe(0.4)
                    f.session.state.first { it.coverage == 2 }
                    assertEquals(3, f.session.state.value.activePoint)
                    repeat(7) { assertTrue(f.peer.advanceAutoBedProbe(0.4)) }
                    f.session.state.first { it.phase == AutoBedCalibrationPhase.PROBED }
                    assertEquals(9, f.session.state.value.coverage)
                    assertNull(f.session.state.value.activePoint)
                    assertEquals(0, f.count(0xa0, 6))
                    assertEquals(0, f.count(0x10, 2))
                    f.session.save()
                    assertEquals(AutoBedCalibrationPhase.SAVED, f.session.state.value.phase)
                    assertEquals(List(9) { 0.4 }, f.peer.autoBedCalibrationState().lastAcceptedSamples)
                    assertEquals(1, f.count(1, 0x35))
                    assertEquals(1, f.count(0xa0, 3))
                    val cooldown = f.requests.single { it.commandSet == 0x14 && it.commandId == 4 }
                    assertArrayEquals(byteArrayOf(255.toByte(), 0, 0), cooldown.payload.copyOfRange(1, 4))
                } finally { f.close() }
            }
        }
    }

    @Test fun stockThermalReadinessLatchesEachHeaterButTargetChangesInvalidateIt() = runBlocking {
        withTimeout(15000) {
            val f = Fixture()
            try {
                f.peer.simulateNozzleTemperature(0, 25.0)
                f.peer.simulateBedTemperature(0, 25.0)
                f.peer.simulateBedTemperature(1, 25.0)
                f.controller.connect(); f.session.attach(); f.session.prepare(2, 70)
                assertEquals(1, f.count(0x14, 4))
                assertEquals(1, f.count(0x10, 2))
                rejects { f.session.startProbing() }
                f.peer.simulateNozzleTemperature(0, 149.9)
                f.peer.simulateBedTemperature(0, 70.0)
                rejects { f.session.startProbing() }
                f.peer.simulateNozzleTemperature(0, 150.0)
                f.peer.simulateBedTemperature(0, 69.9)
                f.session.refresh()
                assertTrue(f.session.state.value.temperaturesReady)
                f.peer.simulateNozzleTemperature(0, 149.0)
                f.peer.simulateBedTemperature(0, 69.8)
                f.peer.reportExtruders()
                f.session.state.first { it.fdm?.extruders?.get(0)?.currentTemperature == 149.0 }
                assertTrue(f.session.state.value.temperaturesReady)
                f.session.refresh()
                assertTrue(f.session.state.value.temperaturesReady)
                assertEquals(25.0, f.session.state.value.bed!!.zones[1].currentTemperature, 0.0)
                // Changing a target must invalidate the prior preparation's heat history.
                for (target in listOf(0, 150)) {
                    val command = FdmCommands.temperature(f.session.state.value.fdm!!.key, Extruder.LEFT, target)
                    f.controller.request(command.commandSet, command.commandId, command.payload)
                    f.session.refresh()
                    assertFalse(f.session.state.value.temperaturesReady)
                    rejects { f.session.startProbing() }
                }
                assertEquals(0, f.count(0xa0, 3))
                f.peer.simulateNozzleTemperature(0, 150.0)
                f.peer.simulateBedTemperature(0, 70.0)
                f.session.refresh()
                assertTrue(f.session.state.value.temperaturesReady)
                f.session.startProbing()
                assertEquals(1, f.count(0xa0, 3))
                f.invalidFdmReport = true
                f.peer.reportExtruders()
                f.session.state.first { it.phase == AutoBedCalibrationPhase.UNKNOWN }
                assertNull(f.session.state.value.fdm)
                f.invalidFdmReport = false
                f.session.refresh()
                assertNotNull(f.session.state.value.fdm)
                assertEquals(AutoBedCalibrationPhase.UNKNOWN, f.session.state.value.phase)
                rejects { f.session.save() }
            } finally { f.close() }
        }
    }

    @Test fun probingCancelWaitsForAbortResultBeforeExitAndCooldown() = runBlocking {
        withTimeout(15000) {
            val f = Fixture()
            try {
                f.controller.connect(); f.session.attach(); f.session.prepare(2, 0); f.session.startProbing()
                f.peer.advanceAutoBedProbe(0.2)
                f.session.state.first { it.coverage == 1 }
                f.peer.simulateControllerState(33, motionQueued = true)
                val cancel = async { f.session.cancel() }
                f.abortSent.await()
                assertTrue(f.peer.autoBedCalibrationState().abortRequested)
                assertEquals(0, f.count(0xa0, 6))
                assertEquals(0, f.count(0x14, 4))
                f.peer.simulateControllerState(null)
                f.peer.advanceAutoBedProbe()
                cancel.await()
                assertEquals(AutoBedCalibrationPhase.CANCELLED, f.session.state.value.phase)
                assertEquals(1, f.count(0xa0, 9))
                assertEquals(1, f.count(0xa0, 6))
                assertNull(f.peer.autoBedCalibrationState().lastAcceptedSamples)
            } finally { f.close() }
        }
    }

    @Test fun probeFailureWithoutRestrictionsLatchesEvenAfterClearAndExitsWithoutAbort() = runBlocking {
        withTimeout(15000) {
            val f = Fixture()
            try {
                f.controller.connect(); f.session.attach(); f.session.prepare(2, 0); f.session.startProbing()
                f.peer.advanceAutoBedProbe(0.2); f.peer.advanceAutoBedProbe(Double.NaN)
                f.session.state.first { it.phase == AutoBedCalibrationPhase.FAILED }
                f.peer.reportFault(FaultNotification.Cleared(listOf(MachineFault(0, 13, 13)), emptyList()))
                f.session.state.first { it.faults?.faults?.isEmpty() == true }
                assertEquals(AutoBedCalibrationPhase.FAILED, f.session.state.value.phase)
                rejects { f.session.save() }
                rejects { f.session.startProbing() }
                assertEquals(0, f.count(0xa0, 6))
                f.session.cancel()
                assertEquals(0, f.count(0xa0, 9))
                assertEquals(AutoBedCalibrationPhase.CANCELLED, f.session.state.value.phase)
            } finally { f.close() }
        }
    }

    @Test fun restrictionsBlockBeforeEffectsAndInterruptionNeverResumesAfterClear() = runBlocking {
        withTimeout(15000) {
            for (ban in listOf(0, 31)) {
                val f = Fixture()
                try {
                    f.peer.simulateHomed(false)
                    f.controller.connect(); f.session.attach()
                    f.peer.reportFault(FaultNotification.Raised(MachineFault(0, 13, 1), listOf(ban)))
                    f.session.state.first { it.faults?.restrictions == listOf(ban) }
                    rejects { f.session.prepare(2, 70) }
                    assertEquals(0, f.count(1, 0x35))
                    assertEquals(0, f.count(0xa0, 0))
                    assertEquals(0, f.count(0x14, 4))
                    assertEquals(0, f.count(0x10, 2))
                } finally { f.close() }
            }
            val f = Fixture()
            try {
                f.controller.connect(); f.session.attach(); f.session.prepare(2, 0)
                f.interruptStart = true
                rejects { f.session.startProbing() }
                f.session.state.first { it.faults?.restrictions?.isEmpty() == true }
                repeat(4) { f.peer.advanceAutoBedProbe() }
                rejects { f.session.save() }
                rejects { f.session.startProbing() }
                assertEquals(AutoBedCalibrationPhase.UNKNOWN, f.session.state.value.phase)
                f.session.cancel() // Immediate abort10 proves the interrupted probe already stopped.
                assertEquals(AutoBedCalibrationPhase.CANCELLED, f.session.state.value.phase)
                assertEquals(1, f.count(0xa0, 3))
                assertEquals(1, f.count(0xa0, 9))
                assertEquals(1, f.count(0xa0, 6))
                assertNull(f.peer.autoBedCalibrationState().lastAcceptedSamples)
            } finally { f.close() }
        }
    }

    @Test fun abortExecutionFailureCannotBeMistakenForInactiveProbeOrRetried() = runBlocking {
        withTimeout(10000) {
            val f = Fixture()
            try {
                f.abortResult = 10
                f.controller.connect(); f.session.attach(); f.session.prepare(2, 0); f.session.startProbing()
                val cancel = async { runCatching { f.session.cancel() } }
                f.abortSent.await()
                assertTrue(f.peer.autoBedCalibrationState().abortRequested)
                f.peer.advanceAutoBedProbe()
                assertTrue(cancel.await().isFailure)
                assertEquals(AutoBedCalibrationPhase.UNKNOWN, f.session.state.value.phase)
                rejects { f.session.cancel() }
                assertEquals(1, f.count(0xa0, 9))
                assertEquals(0, f.count(0xa0, 6))
                assertEquals(0, f.count(0x14, 4))
            } finally { f.close() }
        }
    }

    @Test fun missingAbortOrExitResultCloseDisconnectsWithoutReplayOrCooldown() = runBlocking {
        withTimeout(15000) {
            for (probing in listOf(false, true)) {
                val f = Fixture(JobScenario.MISSING_COMPLETION)
                try {
                    f.controller.connect(); f.session.attach(); f.session.prepare(2, 0)
                    if (probing) f.session.startProbing()
                    val cancel = launch { f.session.cancel() }
                    if (probing) {
                        f.abortSent.await()
                        assertTrue(f.peer.autoBedCalibrationState().abortRequested)
                        f.peer.advanceAutoBedProbe()
                    } else f.exitSent.await()
                    assertTrue(f.session.state.value.busy)
                    f.session.detach(); cancel.join()
                    assertFalse(f.session.state.value.connected)
                    assertFalse(f.session.state.value.busy)
                    assertEquals(AutoBedCalibrationPhase.UNKNOWN, f.session.state.value.phase)
                    assertEquals(if (probing) 1 else 0, f.count(0xa0, 9))
                    assertEquals(if (probing) 0 else 1, f.count(0xa0, 6))
                    assertEquals(0, f.count(0x14, 4))
                } finally { f.close() }
            }
        }
    }

    @Test fun wrongSequenceCannotProvideCoverageAndEarlyCoverageCannotOverrideRejectedStart() = runBlocking {
        withTimeout(15000) {
            val f = Fixture()
            try {
                f.controller.connect(); f.session.attach(); f.session.prepare(2, 0)
                f.rewriteProgressSequence = true
                f.session.startProbing()
                repeat(4) { f.peer.advanceAutoBedProbe() }
                // A fresh query after all reports ensures the reader has processed the preceding frames.
                rejects { f.session.save() }
                assertEquals(0, f.session.state.value.coverage)
                assertEquals(0, f.count(0xa0, 6))
            } finally { f.close() }
            val early = Fixture()
            try {
                early.controller.connect(); early.session.attach(); early.session.prepare(2, 0)
                early.peer.simulateMotionBlocked(true)
                early.earlyProgressBeforeRejectedStart = true
                rejects { early.session.startProbing() }
                assertEquals(AutoBedCalibrationPhase.PREPARED, early.session.state.value.phase)
                rejects { early.session.save() }
                early.earlyProgressBeforeRejectedStart = false
                early.peer.simulateMotionBlocked(false)
                early.session.startProbing()
                assertEquals(AutoBedCalibrationPhase.PROBING, early.session.state.value.phase)
                assertEquals(0, early.session.state.value.coverage)
                assertEquals(2, early.count(0xa0, 3))
            } finally { early.close() }
        }
    }
    @Test fun heatingBanRejectsPreparationBeforeTargetsAndPreProbeCancelNeedsNoAbort() = runBlocking {
        withTimeout(15000) {
            for (ban in listOf(4, 10, 11)) {
                val f = Fixture()
                try {
                    f.controller.connect(); f.session.attach()
                    f.peer.reportFault(FaultNotification.Raised(MachineFault(0, 13, 1), listOf(ban)))
                    f.session.state.first { it.faults?.restrictions == listOf(ban) }
                    rejects { f.session.prepare(2, 70) }
                    assertEquals(0, f.count(0xa0, 0))
                    assertEquals(0, f.count(0x14, 4))
                    assertEquals(0, f.count(0x10, 2))
                } finally { f.close() }
            }
            val f = Fixture()
            try {
                f.controller.connect(); f.session.attach(); f.session.prepare(2, 70)
                f.session.cancel()
                assertEquals(AutoBedCalibrationPhase.CANCELLED, f.session.state.value.phase)
                assertEquals(0, f.count(0xa0, 9))
                assertEquals(0, f.count(0xa0, 3))
                assertEquals(1, f.count(0xa0, 6))
                assertTrue(f.session.state.value.bed!!.zones.all { it.targetTemperature == 0 })
                assertEquals(150.0, f.session.state.value.fdm!!.extruders.single { it.index == 0 }.targetTemperature, 0.0)
            } finally { f.close() }
        }
    }

}
