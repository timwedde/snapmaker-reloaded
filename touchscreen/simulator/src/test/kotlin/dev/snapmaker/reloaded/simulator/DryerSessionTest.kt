package dev.snapmaker.reloaded.simulator

import dev.snapmaker.reloaded.control.*
import dev.snapmaker.reloaded.controller.DryerTemperature
import dev.snapmaker.reloaded.protocol.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test

class DryerSessionTest {
    private val readings = DryerReadings(0, 22, 25, 23, 40, 20, 0, 1800, 120, 0, 1)

    private class Fixture(initial: DryerReadings) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val reportScope = SimulationReportClock(scope).scope
        val peer = SimulatedJobController(subscriptionScope = reportScope, dryer = SimulatedDryerState(initial))
        val requests = java.util.concurrent.CopyOnWriteArrayList<SacpFrame>()
        val heatingSent = CompletableDeferred<Unit>()
        @Volatile var failQuery = false
        @Volatile var mismatchedQuery = false
        @Volatile var duplicateInventory = false
        @Volatile var changedIdentity = false
        @Volatile var unsupportedModel = false
        @Volatile var collidingKey = false
        @Volatile var dropPowerAfterQuery = false
        @Volatile var suppressHeatingAck = false
        @Volatile var failQueryAfterHeating = false
        private val transport = InterceptingTransport(
            peer = peer,
            readBufferSize = 1024,
            onOutgoing = { frame ->
                if (frame.attribute == 0) {
                    requests.add(frame)
                    if (frame.commandSet == 0x18 && frame.commandId == 4) {
                        if (failQueryAfterHeating) failQuery = true
                        heatingSent.complete(Unit)
                    }
                }
                frame
            },
            afterOutgoing = {
                if (dropPowerAfterQuery && requests.lastOrNull()?.let { it.commandSet == 0x18 && it.commandId == 1 } == true) {
                    dropPowerAfterQuery = false
                    peer.simulateDryerFeedback(peer.dryerState()!!.readings.copy(heaterPower = 0))
                }
            },
            onIncoming = { frame ->
                var value = frame
                if (frame.commandSet == 0x18 && frame.commandId == 4 && suppressHeatingAck) return@InterceptingTransport emptyList()
                if (frame.commandSet == 0x18 && frame.commandId == 1) {
                    if (failQuery) value = frame.copy(payload = byteArrayOf(1))
                    else if (mismatchedQuery) value = frame.copy(payload = frame.payload.copyOf().also { it[1] = 12 })
                }
                if (frame.commandSet == 1 && frame.commandId == 0x21 && unsupportedModel)
                    value = frame.copy(payload = frame.payload.copyOf().also { it[1] = 4 })
                if (frame.commandSet == 1 && frame.commandId == 0x20) {
                    val modules = ReadOnlyCommands.modules().decodeResponse(frame.payload)
                    // Inventory-only CNC fixture: no FDM status or operation is part of this workflow.
                    val modified = modules.map {
                        when {
                            it.deviceId == 13 -> it.copy(deviceId = 15, key = if (collidingKey) 11 else it.key)
                            it.deviceId == 17 && changedIdentity -> it.copy(serialNumber = it.serialNumber + 1)
                            else -> it
                        }
                    }.toMutableList()
                    if (duplicateInventory) modified.add(modified.single { it.deviceId == 17 }.copy(key = 12))
                    value = frame.copy(payload = payload {
                        u8(0); u8(modified.size)
                        modified.forEach { u8(it.key); u16(it.deviceId); u8(it.subIndex); u8(it.status); u32(it.serialNumber); u8(it.hardwareVersion); string(it.firmwareVersion) }
                    })
                }
                listOf(value)
            },
        )
        val controller = ControllerSession(scope, { transport })
        val dryer = DryerSession(scope, controller)
        suspend fun connect() { controller.connect(); dryer.attach() }
        suspend fun close() { dryer.detach(); controller.close(); scope.coroutineContext[Job]!!.cancelAndJoin() }
        fun effects() = requests.filter { it.commandSet == 0x18 && it.commandId in 2..4 }
        fun feedback(readings: DryerReadings) { peer.simulateDryerFeedback(readings); peer.reportDryer() }
    }

    @Test fun heatingAcceptanceWaitsForFeedbackAndExplicitStopDoesNotReplayStart() = runBlocking {
        withTimeout(15000) {
            val f = Fixture(readings)
            try {
                f.connect()
                f.dryer.setTemperature(DryerTemperature.HIGH)
                f.dryer.setDuration(3600)
                assertEquals(75, f.dryer.state.value.dryer!!.readings.targetTemperature)
                f.dryer.setHeating(true)
                assertEquals(true, f.dryer.state.value.requestedHeating)
                assertEquals(0, f.dryer.state.value.dryer!!.readings.heating)
                rejects { f.dryer.setTemperature(DryerTemperature.LOW) }
                rejects { f.dryer.setHeating(true) }
                f.dryer.setHeating(false)
                assertNull(f.dryer.state.value.requestedHeating)
                f.dryer.setHeating(true)
                f.feedback(f.peer.dryerState()!!.readings.copy(heating = 1, remainingSeconds = 3590, accumulatedSeconds = 130))
                f.dryer.state.first { it.requestedHeating == null && it.dryer?.readings?.heating == 1 }
                assertFalse(f.dryer.state.value.busy)
                rejects { f.dryer.setDuration(1800) }
                f.dryer.setHeating(false)
                assertEquals(false, f.dryer.state.value.requestedHeating)
                f.feedback(f.peer.dryerState()!!.readings.copy(heating = 0))
                f.dryer.state.first { it.requestedHeating == null && it.dryer?.readings?.heating == 0 }
                assertEquals(6, f.effects().size)
                assertEquals(130L, f.dryer.state.value.dryer!!.readings.accumulatedSeconds)
                assertEquals(0, f.dryer.state.value.dryer!!.readings.cover)
            } finally { f.close() }
        }
    }

    @Test fun failedCanAndFailedReadbackNeverClaimRollbackOrReplayEffects() = runBlocking {
        withTimeout(15000) {
            val f = Fixture(readings)
            try {
                f.connect(); f.peer.simulateDryerCanResult(1)
                rejects { f.dryer.setTemperature(DryerTemperature.HIGH) }
                assertEquals(75, f.dryer.state.value.dryer!!.readings.targetTemperature)
                assertEquals(1, f.dryer.state.value.lastResult)
                f.peer.simulateDryerCanResult(0)
                f.failQuery = true
                rejects { f.dryer.refresh() }
                assertNull(f.dryer.state.value.dryer)
                assertFalse(f.dryer.state.value.canControl)
                f.failQuery = false; f.mismatchedQuery = true
                rejects { f.dryer.refresh() }
                assertNull(f.dryer.state.value.dryer)
                f.mismatchedQuery = false; f.dryer.refresh()
                assertEquals(75, f.dryer.state.value.dryer!!.readings.targetTemperature)
                assertEquals(1, f.effects().size)
                f.failQueryAfterHeating = true
                rejects { f.dryer.setHeating(true) }
                assertNull(f.dryer.state.value.dryer)
                assertEquals(true, f.dryer.state.value.requestedHeating)
                f.failQuery = false; f.failQueryAfterHeating = false
                f.dryer.refresh()
                assertEquals(true, f.dryer.state.value.requestedHeating)
                rejects { f.dryer.setHeating(true) }
                f.feedback(f.peer.dryerState()!!.readings.copy(heating = 1))
                f.dryer.state.first { it.requestedHeating == null && it.dryer?.readings?.heating == 1 }
                assertEquals(2, f.effects().size)
            } finally { f.close() }
        }
    }

    @Test fun freshInventoryIdlePowerAndHeatingGateWritesAcrossWorkTypes() = runBlocking {
        withTimeout(15000) {
            val f = Fixture(readings)
            try {
                f.connect() // Toolhead15 is not FDM; dryer remains available.
                f.dropPowerAfterQuery = true
                rejects { f.dryer.setHeating(true) }
                assertTrue(f.effects().isEmpty()) // The keyed query returned power1 before the newer A0 revoked it.
                f.feedback(readings); f.dryer.refresh()
                f.unsupportedModel = true
                rejects { f.dryer.setHeating(true) }
                f.unsupportedModel = false
                f.collidingKey = true
                rejects { f.dryer.setHeating(true) }
                f.collidingKey = false
                f.feedback(readings.copy(heating = 9))
                rejects { f.dryer.refresh() }
                f.feedback(readings.copy(targetTemperature = 256, targetSeconds = 0))
                f.dryer.refresh()
                assertFalse(f.dryer.state.value.canStart)
                rejects { f.dryer.setHeating(true) }
                f.feedback(readings); f.dryer.refresh()
                f.peer.simulateControllerState(ControllerMode.PRINTING.code)
                rejects { f.dryer.setHeating(true) }
                f.peer.simulateControllerState(ControllerMode.IDLE.code, motionQueued = true)
                rejects { f.dryer.setHeating(true) }
                f.peer.simulateControllerState(ControllerMode.IDLE.code)
                f.feedback(readings.copy(heaterPower = 0)); f.dryer.refresh()
                rejects { f.dryer.setHeating(true) }
                f.feedback(readings); f.dryer.refresh()
                f.duplicateInventory = true
                rejects { f.dryer.setHeating(true) }
                assertNull(f.dryer.state.value.module)
                f.duplicateInventory = false; f.changedIdentity = true
                rejects { f.dryer.setHeating(true) }
                assertNull(f.dryer.state.value.dryer)
                f.changedIdentity = false; f.peer.simulateDryerModuleStatus(5)
                rejects { f.dryer.setHeating(true) }
                assertTrue(f.effects().isEmpty())
            } finally { f.close() }
        }
    }

    @Test fun detachLeavesIdleLinkAndAbortsPendingEffectWithoutStopOrReplay() = runBlocking {
        withTimeout(15000) {
            val normal = Fixture(readings)
            try {
                normal.connect(); normal.dryer.setHeating(true); normal.dryer.detach()
                assertTrue(normal.controller.connected)
                assertEquals(3, normal.controller.query(ReadOnlyCommands.productInfo()).model)
                assertEquals(1, normal.effects().size)
            } finally { normal.close() }
            val pending = Fixture(readings)
            try {
                pending.connect(); pending.suppressHeatingAck = true
                val action = launch { pending.dryer.setHeating(true) }
                pending.heatingSent.await()
                pending.dryer.detach(); action.join()
                assertFalse(pending.controller.connected)
                assertEquals(1, pending.effects().size)
                assertFalse(pending.dryer.state.value.connected)
            } finally { pending.close() }
        }
    }
}
