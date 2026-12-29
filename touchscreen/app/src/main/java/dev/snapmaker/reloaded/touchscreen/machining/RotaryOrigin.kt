package dev.snapmaker.reloaded.touchscreen.machining

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.snapmaker.reloaded.controller.AxisPosition
import dev.snapmaker.reloaded.controller.MotionAxis
import dev.snapmaker.reloaded.protocol.CoordinateInfo
import dev.snapmaker.reloaded.protocol.MachineDimensions
import dev.snapmaker.reloaded.protocol.ReadOnlyCommands
import dev.snapmaker.reloaded.touchscreen.R
import dev.snapmaker.reloaded.touchscreen.StockSecondaryButton
import dev.snapmaker.reloaded.touchscreen.settings.NumberInput
import dev.snapmaker.reloaded.touchscreen.stockClick
import dev.snapmaker.reloaded.touchscreen.machining.RotaryContact.*

private data class RotaryStep(
    val size: MachineDimensions, val geometry: RotaryGeometry, val contact: RotaryContact,
    val reference: CoordinateInfo, val firstX: Double?, val moves: List<List<AxisPosition>>,
) {
    val axis get() = when (contact) {
        X2 -> MotionAxis.X
        Y_END -> MotionAxis.Y
        Z_TOP -> MotionAxis.Z
        B_ANGLE -> MotionAxis.B
        X1, DONE -> null
    }

    fun matches(current: CoordinateInfo) = current.validFrame() && current.homed && current.coordinateSystem == 1 &&
        current.originOffsets == reference.originOffsets && current.offsetAligned == reference.offsetAligned &&
        xyzb.all {
            val adjustable = moves.isEmpty() && (it == axis || (contact == X1 && it in xyz))
            adjustable || current.logical(it) == reference.logical(it)
        }
}

@Composable
internal fun RotaryOrigin(machine: MachiningMachine) {
    if (machine.rotary?.status != 2 || machine.head.deviceId !in cncHeads) {
        Text(stringResource(R.string.mm_rotary_required))
        return
    }
    var step by remember(machine, machine.rotary, machine.head) { mutableStateOf<RotaryStep?>(null) }
    val phase = step
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(28.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)) {
        if (phase == null) {
            MotionSetup(machine, compact = true)
            RotaryInputs(machine) { step = it }
        } else {
            val (instruction, photo) = when (phase.contact) {
                X1 -> R.string.mm_x1 to R.drawable.pic_cnc_origin_assistant_x1
                X2 -> R.string.mm_x2 to R.drawable.pic_cnc_origin_assistant_x2
                Y_END -> R.string.mm_y to R.drawable.pic_cnc_origin_assistant_y
                Z_TOP -> R.string.mm_z to R.drawable.pic_cnc_origin_assistant_z
                B_ANGLE -> R.string.mm_b to R.drawable.pic_cnc_origin_assistant_b
                DONE -> R.string.mm_finish to R.drawable.pic_cnc_origin_assistant_b
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                Image(painterResource(photo), null, Modifier.width(420.dp).aspectRatio(4f / 3))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(stringResource(instruction), style = MaterialTheme.typography.titleLarge)
                    Text(stringResource(R.string.mm_dimensions, phase.geometry.diameter, phase.geometry.length,
                        phase.geometry.shank, phase.geometry.tool))
                    RotaryStepControls(machine, phase) { step = it }
                }
            }
            StockSecondaryButton({ step = null }, enabled = !machine.busy) { Text(stringResource(R.string.mm_restart)) }
        }
    }
}

@Composable
private fun RotaryStepControls(machine: MachiningMachine, phase: RotaryStep, advance: (RotaryStep) -> Unit) {
    val current = machine.snapshot.coordinates
    if (!phase.matches(current)) {
        if (!machine.busy) Text(stringResource(R.string.mm_changed))
    } else if (phase.moves.isNotEmpty()) {
        Text(stringResource(R.string.mm_path))
        for (move in phase.moves) Text(move.description(), style = MaterialTheme.typography.titleMedium)
        val next = phase.moves.first()
        MotionAction(machine, stringResource(R.string.mm_move_to, next.description()),
            stringResource(R.string.mm_move_to, next.description()), true, Modifier.fillMaxWidth()) { wire ->
            check(wire.query(ReadOnlyCommands.machineDimensions()) == phase.size)
            val reached = machine.moveChecked(wire, current, next, idleMotion)
            advance(phase.copy(reference = reached, moves = phase.moves.drop(1)))
        }
    } else if (phase.contact != DONE) {
        MachiningJog(machine, idleMotion, onlyAxis = phase.axis, allowRotary = phase.contact == B_ANGLE)
        val first = phase.contact == X1
        val targets = if (first) emptyList() else runCatching {
            listOf(phase.geometry.origin(phase.contact, current, phase.firstX))
        }.getOrNull()
        val label = if (first) stringResource(R.string.mm_record) else
            stringResource(R.string.mm_store, targets?.description().orEmpty())
        if (targets == null) Text(stringResource(R.string.mm_span))
        MotionAction(machine, label, label, targets != null, Modifier.fillMaxWidth()) { wire ->
            check(wire.query(ReadOnlyCommands.machineDimensions()) == phase.size)
            check(wire.query(ReadOnlyCommands.coordinates()) == current)
            val observed = if (first) current else machine.originChecked(wire, current, checkNotNull(targets), idleMotion)
            val next = RotaryContact.entries[phase.contact.ordinal + 1]
            advance(phase.copy(contact = next, reference = observed,
                firstX = phase.firstX ?: current.machinePosition(MotionAxis.X),
                moves = phase.geometry.approach(next, phase.size, observed)))
        }
    } else Text(stringResource(R.string.mm_done), style = MaterialTheme.typography.titleLarge)
}

@Composable
private fun RotaryInputs(machine: MachiningMachine, start: (RotaryStep) -> Unit) {
    var diameter by remember { mutableStateOf("") }
    var length by remember { mutableStateOf("") }
    var shank by remember { mutableStateOf("") }
    var tool by remember { mutableStateOf("") }
    val current = machine.snapshot.coordinates
    Text(stringResource(R.string.mm_prepare), style = MaterialTheme.typography.titleMedium)
    Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(16.dp)) {
        NumberInput(diameter, { diameter = it }, stringResource(R.string.mm_diameter), Modifier.weight(1f))
        NumberInput(length, { length = it }, stringResource(R.string.mm_length), Modifier.weight(1f))
    }
    Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(16.dp)) {
        NumberInput(shank, { shank = it }, stringResource(R.string.mm_shank), Modifier.weight(1f))
        NumberInput(tool, { tool = it }, stringResource(R.string.mm_tool), Modifier.weight(1f))
    }
    Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        for (size in listOf("3.175", "1.5")) OutlinedButton(stockClick({ shank = size; tool = "50" })) {
            Text("Ø $size × 50 mm")
        }
    }
    val dimensions = listOf(diameter, length, shank, tool).mapNotNull { it.toDoubleOrNull() }
    val label = stringResource(R.string.mm_start)
    val fitsError = stringResource(R.string.mm_fit)
    if (!current.homed) Text(stringResource(R.string.mm_require_home))
    if (current.coordinateSystem != 1) Text(stringResource(R.string.mm_require_work))
    MotionAction(machine, label, label, current.validFrame() && current.homed && current.coordinateSystem == 1 &&
        dimensions.size == 4 && dimensions.all { it.isFinite() && it >= 0.001 }, Modifier.fillMaxWidth()) { wire ->
        val geometry = RotaryGeometry(dimensions[0], dimensions[1], dimensions[2], dimensions[3])
        val size = wire.query(ReadOnlyCommands.machineDimensions())
        require(geometry.fits(size)) { fitsError }
        check(wire.query(ReadOnlyCommands.coordinates()) == current)
        start(RotaryStep(size, geometry, X1, current, null, geometry.approach(X1, size, current)))
    }
}
