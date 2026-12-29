package dev.snapmaker.reloaded.touchscreen.machining

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.snapmaker.reloaded.control.ControllerSession
import dev.snapmaker.reloaded.controller.*
import dev.snapmaker.reloaded.protocol.*
import dev.snapmaker.reloaded.touchscreen.*
import dev.snapmaker.reloaded.touchscreen.R
import dev.snapmaker.reloaded.touchscreen.settings.NumberInput

internal enum class LaserField(val label: Int) {
    PLATFORM(R.string.lsr_platform), CENTER(R.string.lsr_center), FOCUS(R.string.lsr_focus),
    CROSS(R.string.lsr_offsets), INDICATOR(R.string.lsr_indicator);

    fun range(id: Int) = when (this) {
        PLATFORM, CENTER -> 1..420000
        FOCUS -> 1..65000
        CROSS -> -50000..50000
        INDICATOR -> (if (id in cameraHeads) 500 else 200)..3000
    }

    fun reported(status: LaserStatus): List<FixedPoint> = when (this) {
        PLATFORM -> listOf(FixedPoint.fromUnits(status.platformHeight))
        CENTER -> listOf(FixedPoint.fromUnits(status.rotaryHeight))
        FOCUS -> listOf(FixedPoint(status.focalLengthWord))
        else -> error("Separate laser reading required")
    }

    suspend fun read(wire: ControllerSession, key: Int): List<FixedPoint> = when (this) {
        CROSS -> wire.laserRead(LaserCommands.readCrosslightOffset(key)).let {
            listOf(FixedPoint.fromUnits(it.xMm), FixedPoint.fromUnits(it.yMm))
        }
        INDICATOR -> listOf(FixedPoint.fromUnits(wire.laserRead(LaserCommands.readWeakPower(key))))
        else -> reported(wire.laserOffStatus(key))
    }
}

internal suspend fun MachiningMachine.writeLaserSetting(wire: ControllerSession, field: LaserField,
    expected: List<FixedPoint>, values: List<FixedPoint>, contact: CoordinateInfo? = null) {
    val key = head.key
    require(values.all { it.milliunits in field.range(head.deviceId) })
    val command = when (field) {
        LaserField.PLATFORM -> LaserCommands.platformHeight(key, values.single())
        LaserField.CENTER -> LaserCommands.rotaryCenterHeight(key, values.single())
        LaserField.FOCUS -> LaserCommands.focalLength(key, values.single())
        LaserField.CROSS -> {
            require(head.deviceId in crosslightHeads && values.size == 2)
            LaserCommands.crosslightOffset(key, values.first(), values.last())
        }
        LaserField.INDICATOR -> {
            require(head.deviceId != 23)
            LaserCommands.weakPower(key, values.single())
        }
    }
    val before = if (contact != null) {
        val status = wire.laserOffStatus(key)
        if (field == LaserField.PLATFORM && head.deviceId == 14)
            machiningCheck(status.focalLengthWord == 10000, R.string.lsr_pair)
        field.reported(status)
    } else field.read(wire, key)
    machiningCheck(before == expected, R.string.lsr_setting_changed)
    if (contact != null) {
        machiningCheck(wire.query(ReadOnlyCommands.coordinates()) == contact, R.string.lsr_contact_changed)
    }
    send(wire, command)
    machiningCheck(field.read(wire, key) == values, R.string.lsr_setting_unverified)
}

@Composable
internal fun LaserParameters(machine: MachiningMachine) {
    val head = machine.head
    val status = machine.laser()
    var fire by remember(head) { mutableStateOf<Int?>(null) }
    var field by remember(head) { mutableStateOf(LaserField.PLATFORM) }
    var reading by remember(head, field) { mutableStateOf<List<FixedPoint>?>(null) }
    var result by remember(head, field) { mutableStateOf<List<FixedPoint>?>(null) }
    val current = when (field) {
        LaserField.CROSS, LaserField.INDICATOR -> reading
        else -> status?.let(field::reported)
    }
    val range = field.range(head.deviceId)
    val unit = if (field == LaserField.INDICATOR) "%" else "mm"
    val label = stringResource(field.label)
    var first by remember(head, field, current) { mutableStateOf(current?.first()?.units?.toString().orEmpty()) }
    var second by remember(head, field, current) { mutableStateOf(current?.getOrNull(1)?.units?.toString().orEmpty()) }
    val values = listOfNotNull(first.laserInput(range), if (field == LaserField.CROSS) second.laserInput(range) else null)
    val ready = machine.canAdjustLaser()
    val separate = field == LaserField.CROSS || field == LaserField.INDICATOR
    Row(Modifier.fillMaxSize().padding(24.dp), horizontalArrangement = Arrangement.spacedBy(30.dp)) {
        Column(Modifier.width(360.dp).verticalScroll(rememberScrollState()), Arrangement.spacedBy(12.dp)) {
            for (item in LaserField.entries) {
                if (item == LaserField.CROSS && head.deviceId !in crosslightHeads ||
                    item == LaserField.INDICATOR && head.deviceId == 23) continue
                FilterChip(item == field, stockClick({ field = item }), { Text(stringResource(item.label),
                    style = MaterialTheme.typography.titleMedium) }, Modifier.fillMaxWidth().heightIn(min = 60.dp),
                    enabled = !machine.busy)
            }
            if (head.deviceId in setOf(19, 20)) {
                Text(stringResource(R.string.lsr_fire, fire?.takeIf { it != 65535 }?.toString() ?: "—"))
                StockSecondaryButton({
                    fire = null
                    machine.perform { fire = it.query(MachineInformationCommands.fireSensitivity(head.key)) }
                }, enabled = ready) { Text(stringResource(R.string.lsr_read)) }
            }
        }
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), Arrangement.spacedBy(18.dp)) {
            Text(label, style = MaterialTheme.typography.headlineMedium)
            Text(stringResource(R.string.lsr_value, current?.display(unit) ?: "—"))
            if (separate) StockSecondaryButton({
                val selected = field
                result = null
                reading = null
                machine.perform { reading = selected.read(it, head.key) }
            }, enabled = ready) { Text(stringResource(R.string.lsr_read)) }
            Text(stringResource(R.string.lsr_range, FixedPoint(range.first).units,
                FixedPoint(range.last).units, unit))
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                NumberInput(first, { first = it; result = null }, if (field == LaserField.CROSS) "X" else label,
                    Modifier.weight(1f), enabled = current != null && ready)
                if (field == LaserField.CROSS) NumberInput(second, { second = it; result = null }, "Y",
                    Modifier.weight(1f), enabled = current != null && ready)
                LaserAction(machine, stringResource(R.string.lsr_save),
                    stringResource(R.string.lsr_replace, label, current?.display(unit) ?: "—", values.display(unit)),
                    ready && current != null && values.size == current.size && values != current) { wire ->
                    result = null
                    if (separate) reading = null
                    machine.writeLaserSetting(wire, field, checkNotNull(current), values)
                    if (separate) reading = values
                    result = values
                }
            }
            Text(stringResource(when (field) {
                LaserField.FOCUS -> R.string.lsr_cached
                LaserField.INDICATOR -> R.string.lsr_indicator_notice
                else -> R.string.lsr_setting_notice
            }))
            LaserResult(machine, result?.let { stringResource(R.string.lsr_verified, it.display(unit)) })
        }
    }
}

private fun List<FixedPoint>.display(unit: String) = joinToString(" / ") { "${it.units} $unit" }
