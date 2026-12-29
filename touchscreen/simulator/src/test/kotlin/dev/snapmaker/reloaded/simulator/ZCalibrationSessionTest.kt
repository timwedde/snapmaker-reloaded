package dev.snapmaker.reloaded.simulator

import dev.snapmaker.reloaded.control.*
import dev.snapmaker.reloaded.controller.*
import dev.snapmaker.reloaded.protocol.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test

class ZCalibrationSessionTest {
    private class Fixture(scenario: JobScenario = JobScenario.NORMAL, recovery: SimulatedRecoveryRecord? = null) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val peer = SimulatedJobController(scenario, recovery = recovery,
            subscriptionScope = SimulationReportClock(scope).scope)
        val requests = java.util.concurrent.CopyOnWriteArrayList<SacpFrame>()
        val stepSent = CompletableDeferred<Unit>()
        @Volatile var stepResult: Int? = null
        @Volatile var faultDuringStep = false
        @Volatile var modeChangeDuringStep = false
        @Volatile var corruptJogReadback = false
        @Volatile var rejectCooldown = false
        @Volatile var originXShift = 0
        val transport = InterceptingTransport(
            peer = peer,
            readBufferSize = 128,
            onOutgoing = { frame ->
                if (frame.attribute == 0 && frame.commandSet == 0xa0 && frame.commandId in setOf(0x12, 0x13)) {
                    if (modeChangeDuringStep) {
                        modeChangeDuringStep = false
                        peer.simulateControllerState(ControllerMode.EMERGENCY_STOP.code)
                        peer.reportControllerState()
                        peer.simulateControllerState(null)
                        peer.reportControllerState()
                    }
                    if (faultDuringStep) {
                        faultDuringStep = false
                        val fault = MachineFault(1, 13, 13)
                        peer.reportFault(FaultNotification.Raised(fault, listOf(8)))
                        peer.reportFault(FaultNotification.Cleared(listOf(fault), emptyList()))
                    }
                }
                frame
            },
            afterOutgoing = { frames ->
                frames.filter { it.attribute == 0 }.forEach {
                    requests.add(it)
                    if (it.commandSet == 0xa0 && it.commandId in setOf(0x12, 0x13)) stepSent.complete(Unit)
                }
            },
            onIncoming = { frame ->
                var changed = when {
                    rejectCooldown && frame.commandSet == 0x14 && frame.commandId == 4 ->
                        frame.copy(payload = byteArrayOf(6))
                    frame.commandSet == 0xa0 && frame.commandId in setOf(0x17, 0x18) && stepResult != null ->
                        frame.copy(payload = byteArrayOf(checkNotNull(stepResult).toByte()))
                    corruptJogReadback && frame.commandSet == 1 && frame.commandId == 0x30 -> {
                        val body = frame.payload.copyOf()
                        java.nio.ByteBuffer.wrap(body).order(java.nio.ByteOrder.LITTLE_ENDIAN).putInt(6, 100000)
                        frame.copy(payload = body)
                    }
                    else -> frame
                }
                if (frame.commandSet == 1 && frame.commandId in setOf(0x30, 0x33) && originXShift != 0) {
                    val body = changed.payload.copyOf()
                    java.nio.ByteBuffer.wrap(body).order(java.nio.ByteOrder.LITTLE_ENDIAN).putInt(22, originXShift)
                    changed = changed.copy(payload = body)
                }
                listOf(changed)
            },
        )
        val controller = ControllerSession(scope, { transport })
        val session = ZCalibrationSession(controller)
        val bedStage = AutoBedCalibrationSession(scope, controller)
        suspend fun close() {
            session.detach()
            bedStage.detach()
            controller.close()
            scope.coroutineContext[Job]!!.cancelAndJoin()
        }
        fun commands(id: Int) = requests.filter { it.commandSet == 0xa0 && it.commandId == id }
    }
    private suspend fun fixture(scenario: JobScenario = JobScenario.NORMAL, block: suspend (Fixture) -> Unit) {
        val f = Fixture(scenario)
        try { withTimeout(20000) { f.controller.connect(); f.session.attach(); block(f) } }
        finally { f.close() }
    }

    @Test fun machineFrameSelectionPreservesReportedOriginsAndJogAcceptsNativeClamping() = runBlocking {
        val f = Fixture()
        f.originXShift = 5000
        try {
            f.controller.connect()
            f.controller.request(1, 0x31, byteArrayOf(1))
            f.session.attach()
            assertEquals(0, f.session.state.value.coordinates!!.coordinateSystem)
            assertEquals(5.0, f.session.state.value.coordinates!!.originOffsets.single { it.axis == 0 }.value, 0.0)
            f.session.begin(ZCalibrationProcedure.MANUAL)
            repeat(5) { f.session.adjustZ(FixedPoint(-5000)) }
            assertEquals(0.0, f.session.state.value.coordinates!!.coordinates.single { it.axis == 2 }.value, 0.0)
            assertEquals(ZCalibrationPhase.ACTIVE, f.session.state.value.phase)
            assertNull(f.session.state.value.error)
            assertEquals(5, f.requests.count { it.commandSet == 1 && it.commandId == 0x34 })
        } finally { f.close() }
    }

    @Test fun unresolvedRecoveryRejectsAttachmentBeforeCalibrationEffects() = runBlocking {
        val f = Fixture(recovery = SimulatedRecoveryRecord(dev.snapmaker.reloaded.job.StartJob("a".repeat(32), "old.gcode", 0), 10))
        try {
            f.controller.connect()
            rejects { f.session.attach() }
            assertFalse(f.session.state.value.connected)
            assertFalse(f.requests.any { it.commandSet == 0xa0 || it.commandSet == 1 && it.commandId in setOf(0x31, 0x34, 0x35) })
        } finally { f.close() }
    }

    @Test fun transientModeChangeCannotBeConflatedIntoAValidCalibrationState() = runBlocking {
        fixture { f ->
            f.modeChangeDuringStep = true
            rejects { f.session.begin(ZCalibrationProcedure.AUTOMATIC) }
            assertEquals(ZCalibrationPhase.UNKNOWN, f.session.state.value.phase)
            rejects { f.session.next() }
            assertEquals(1, f.commands(0x12).size)
        }
    }

    @Test fun zToBedHandoffRetainsControllerStateAndRetiresStageObservers() = runBlocking {
        fixture { f ->
            rejects { f.bedStage.prepare(2, 0) }
            rejects { f.bedStage.attach() }
            rejects { f.session.attach() }
            assertTrue(f.controller.connected)
            assertTrue(f.session.state.value.connected)
            assertFalse(f.bedStage.state.value.connected)
            f.peer.simulateZProbeReturn(0, 20.0)
            f.peer.simulateZProbeReturn(1, 21.5)
            f.session.begin(ZCalibrationProcedure.AUTOMATIC)
            f.session.next()
            f.session.save()
            val offsets = f.session.state.value.rightNozzleOffsets
            val head = f.session.state.value.fdm!!.key
            f.session.detach()
            assertTrue(f.controller.connected)
            val retired = f.session.state.value
            f.bedStage.attach()
            assertTrue(f.bedStage.state.value.coordinates!!.homed)
            assertEquals(offsets, f.controller.query(ReadOnlyCommands.rightNozzleOffsets(head)))
            f.bedStage.prepare(2, 0)
            f.bedStage.startProbing()
            repeat(4) { f.peer.advanceAutoBedProbe(20.0) }
            f.bedStage.state.first { it.phase == AutoBedCalibrationPhase.PROBED }
            f.bedStage.save()
            assertEquals(AutoBedCalibrationPhase.SAVED, f.bedStage.state.value.phase)
            assertEquals(retired, f.session.state.value)
            f.bedStage.detach()
            assertTrue(f.controller.connected)
            assertEquals(3, f.controller.query(ReadOnlyCommands.productInfo()).model)
        }
    }

    @Test fun automaticOrderRequiresAllStepsAndExitReadbackLeavesTargetsUnchanged() = runBlocking {
        for (scenario in listOf(JobScenario.NORMAL, JobScenario.EARLY_COMPLETION)) fixture(scenario) { f ->
            f.peer.simulateZProbeReturn(0, 1.0); f.peer.simulateZProbeReturn(1, 2.5)
            val targets = f.session.state.value.fdm!!.extruders.map { it.targetTemperature }
            f.session.begin(ZCalibrationProcedure.AUTOMATIC)
            rejects { f.session.save() }
            assertEquals(1, f.session.state.value.completedSteps)
            assertTrue(f.commands(6).isEmpty())
            f.session.next(); f.session.save()
            assertEquals(ZCalibrationPhase.ACCEPTED, f.session.state.value.phase)
            assertEquals(listOf(0, 1), f.commands(0x12).map { it.payload.single().toInt() })
            assertEquals(-1.5, f.session.state.value.rightNozzleOffsets!!.single { it.axis == 2 }.value, 0.0)
            assertEquals(targets, f.session.state.value.fdm!!.extruders.map { it.targetTemperature })
            assertEquals(listOf(1), f.commands(6).map { it.payload.single().toInt() })
        }
    }

    @Test fun manualAndSensorContactsJogInOrderAndSaveOnlyAfterFinalContact() = runBlocking {
        for (procedure in listOf(ZCalibrationProcedure.MANUAL, ZCalibrationProcedure.SENSOR)) fixture { f ->
            // Hidden compensation can be invalid while the exposed nozzle offset remains finite.
            if (procedure == ZCalibrationProcedure.SENSOR) f.peer.simulateZProbeReturn(0, Double.NaN)
            f.session.begin(procedure)
            if (procedure == ZCalibrationProcedure.SENSOR) {
                rejects { f.session.adjustZ(FixedPoint(-100)) }
                f.session.next(); f.session.next()
                assertEquals(Extruder.RIGHT, f.session.state.value.manualExtruder)
            } else assertEquals(Extruder.LEFT, f.session.state.value.manualExtruder)
            f.session.adjustZ(FixedPoint(-1000))
            rejects { f.session.save() }
            f.session.next()
            val expected = if (procedure == ZCalibrationProcedure.MANUAL) Extruder.RIGHT else Extruder.LEFT
            assertEquals(expected, f.session.state.value.manualExtruder)
            // Manual right is 24 after switch; sensor left is19. Choose an offset within source range.
            if (procedure == ZCalibrationProcedure.MANUAL) f.session.adjustZ(FixedPoint(-5000))
            else { f.session.adjustZ(FixedPoint(-1000)); f.session.adjustZ(FixedPoint(-1000)) }
            val movements = f.requests.filter { it.commandSet == 1 && it.commandId == 0x34 }
            assertFalse(movements.isEmpty())
            f.session.save()
            assertEquals(ZCalibrationPhase.ACCEPTED, f.session.state.value.phase)
            if (procedure == ZCalibrationProcedure.SENSOR)
                assertTrue(f.peer.zCalibrationState().lastSaveRequest!!.compensation[0].isNaN())
            assertEquals((0 until procedure.steps).toList(), f.commands(if (procedure == ZCalibrationProcedure.SENSOR) 0x13 else 0x12)
                .map { it.payload.single().toInt() })
        }
    }

    @Test fun homeFailureNeverEntersCalibrationAndObservedFaultCannotResumeAfterClear() = runBlocking {
        fixture { f ->
            f.peer.simulateHomed(false); f.peer.simulateHomeResult(1)
            rejects { f.session.begin(ZCalibrationProcedure.AUTOMATIC) }
            assertTrue(f.commands(0).isEmpty())
            assertEquals(ZCalibrationPhase.UNKNOWN, f.session.state.value.phase)
        }
        fixture { f ->
            f.faultDuringStep = true
            rejects { f.session.begin(ZCalibrationProcedure.AUTOMATIC) }
            assertEquals(ZCalibrationPhase.UNKNOWN, f.session.state.value.phase)
            rejects { f.session.next() }; rejects { f.session.save() }
            assertTrue(f.commands(6).isEmpty())
        }
    }

    @Test fun completionFailureAndLossNeverAdvanceOrReplay() = runBlocking {
        fixture { f ->
            f.stepResult = 17 // Completion17 is not immediate dispatch rejection.
            rejects { f.session.begin(ZCalibrationProcedure.AUTOMATIC) }
            assertEquals(0, f.session.state.value.completedSteps)
            assertEquals(ZCalibrationPhase.UNKNOWN, f.session.state.value.phase)
            rejects { f.session.next() }
            assertEquals(1, f.commands(0x12).size)
        }
        fixture(JobScenario.MISSING_COMPLETION) { f ->
            coroutineScope {
                val begin = launch { f.session.begin(ZCalibrationProcedure.AUTOMATIC) }
                f.stepSent.await()
                assertFalse(begin.isCompleted)
                rejects { f.session.next() }
                begin.cancelAndJoin()
            }
            assertFalse(f.session.state.value.connected)
            assertEquals(ZCalibrationPhase.UNKNOWN, f.session.state.value.phase)
            assertTrue(f.commands(6).isEmpty())
            assertEquals(1, f.commands(0x12).size)
        }
    }

    @Test fun immediate17AllowsOnlyExplicitRetryOfConfirmedUnchangedStage() = runBlocking {
        fixture { f ->
            f.session.begin(ZCalibrationProcedure.AUTOMATIC)
            f.peer.simulateMotionBlocked(true)
            rejects { f.session.next() }
            assertEquals(ZCalibrationPhase.ACTIVE, f.session.state.value.phase)
            assertEquals(1, f.session.state.value.completedSteps)
            f.peer.simulateMotionBlocked(false)
            f.session.next(); f.session.save()
            assertEquals(listOf(0, 1, 1), f.commands(0x12).map { it.payload.single().toInt() })
        }
    }

    @Test fun downwardLimitRejectionRetainsConfirmedContactAndAllowsAnUpwardJog() = runBlocking {
        fixture { f ->
            f.session.begin(ZCalibrationProcedure.MANUAL)
            val before = f.session.state.value.coordinates
            f.peer.simulateZDownBlocked(true)
            rejects { f.session.adjustZ(FixedPoint(-20)) }
            assertEquals(200, f.session.state.value.lastResult)
            assertEquals(ZCalibrationPhase.ACTIVE, f.session.state.value.phase)
            assertEquals(before, f.session.state.value.coordinates)
            f.session.adjustZ(FixedPoint(20))
            assertEquals(20.02, f.session.state.value.coordinates!!.coordinates.single { it.axis == 2 }.value, 0.001)
            f.session.cancel()
            assertEquals(ZCalibrationPhase.CANCELLED, f.session.state.value.phase)
        }
    }

    @Test fun explicitCancelWaitsForClearedMotionBansAndRetainsKnownExitWhenCooldownFails() = runBlocking {
        fixture { f ->
            f.session.begin(ZCalibrationProcedure.MANUAL)
            val fault = MachineFault(1, 13, 1)
            f.peer.reportFault(FaultNotification.Raised(fault, listOf(8)))
            f.session.state.first { it.phase == ZCalibrationPhase.UNKNOWN }
            rejects { f.session.cancel() }
            assertTrue(f.commands(6).isEmpty())
            f.peer.reportFault(FaultNotification.Cleared(listOf(fault), emptyList()))
            f.session.state.first { it.faults?.restrictions?.isEmpty() == true }
            f.rejectCooldown = true
            rejects { f.session.cancel() }
            assertEquals(ZCalibrationPhase.CANCELLED, f.session.state.value.phase)
            assertNotNull(f.session.state.value.error)
            assertEquals(listOf(0), f.commands(6).map { it.payload.single().toInt() })
            rejects { f.session.cancel() }
            assertEquals(1, f.commands(6).size)
        }
    }

    @Test fun unexpectedCoordinateAndModeChangesLatchUnknownBeforeAnotherEffect() = runBlocking {
        fixture { f ->
            f.session.begin(ZCalibrationProcedure.MANUAL)
            f.corruptJogReadback = true
            rejects { f.session.adjustZ(FixedPoint(-100)) }
            assertEquals(ZCalibrationPhase.UNKNOWN, f.session.state.value.phase)
            assertTrue(f.requests.none { it.commandSet == 1 && it.commandId == 0x34 })
        }
        fixture { f ->
            f.session.begin(ZCalibrationProcedure.AUTOMATIC)
            f.peer.simulateControllerState(0); f.peer.reportControllerState()
            f.session.state.first { it.phase == ZCalibrationPhase.UNKNOWN }
            rejects { f.session.next() }
            assertEquals(1, f.commands(0x12).size)
        }
    }

    @Test fun cancelWaitsForUnsavedExitThenCoolsBedOnlyAndCloseDoesNotExit() = runBlocking {
        fixture { f ->
            f.session.begin(ZCalibrationProcedure.MANUAL)
            val targets = f.session.state.value.fdm!!.extruders.map { it.targetTemperature }
            f.session.cancel()
            assertEquals(ZCalibrationPhase.CANCELLED, f.session.state.value.phase)
            assertEquals(listOf(0), f.commands(6).map { it.payload.single().toInt() })
            assertNull(f.peer.zCalibrationState().lastSaveRequest)
            assertEquals(targets, f.session.state.value.fdm!!.extruders.map { it.targetTemperature })
            assertTrue(f.requests.any { it.commandSet == 0x14 })
        }
        fixture { f ->
            f.session.begin(ZCalibrationProcedure.MANUAL)
            f.session.detach()
            assertTrue(f.commands(6).isEmpty())
            assertEquals(53, f.peer.zCalibrationState().mode)
        }
    }

    @Test fun undefinedOffsetSerializationLeavesUnknownAfterNativeSaveAcceptance() = runBlocking {
        fixture { f ->
            f.peer.simulateZProbeReturn(0, Double.NaN)
            f.session.begin(ZCalibrationProcedure.AUTOMATIC); f.session.next()
            rejects { f.session.save() }
            // A refused wire conversion closes the transport; await its reader's loss event
            // before teardown decides whether a graceful unsubscribe is still possible.
            f.session.state.first { !it.connected }
            assertTrue(f.peer.zCalibrationState().lastSaveRequest!!.nozzleOffset.isNaN())
            assertEquals(ZCalibrationPhase.UNKNOWN, f.session.state.value.phase)
            assertNull(f.session.state.value.rightNozzleOffsets)
        }
    }
}
