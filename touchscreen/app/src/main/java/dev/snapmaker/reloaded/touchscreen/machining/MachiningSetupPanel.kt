package dev.snapmaker.reloaded.touchscreen.machining

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.edit
import dev.snapmaker.reloaded.protocol.ReadOnlyCommands
import dev.snapmaker.reloaded.touchscreen.*
import dev.snapmaker.reloaded.touchscreen.R
import dev.snapmaker.reloaded.touchscreen.machining.SetupStep.*

@Composable
internal fun MachiningSetupPanel(machine: MachiningMachine?, back: () -> Unit) {
    val plan = remember(machine) {
        machine?.snapshot?.let { MachiningSetup.from(it.product.serialNumber, it.modules) }
    }
    fun leave() {
        machine?.stopSpindleOnExit()
        if (machine == null || machine.canLeave) back()
    }
    BackHandler { leave() }
    if (machine == null || plan == null || !machine.valid) {
        StockPageHeader(stringResource(R.string.machining_unavailable), ::leave)
        return
    }
    key(machine) {
        val context = LocalContext.current
        val prefs = remember { context.getSharedPreferences("machining-setup", Context.MODE_PRIVATE) }
        val previous = remember { prefs.getString(plan.configurationKey, null) }
        var step by remember { mutableStateOf(plan.resume(prefs.getString(plan.key, null), previous)) }
        LaunchedEffect(plan.key) {
            prefs.edit {
                if (previous != null && previous != plan.key) remove(plan.key)
                putString(plan.configurationKey, plan.key)
            }
        }
        var active by remember { mutableStateOf(false) }
        val index = plan.steps.indexOf(step)
        val rotary = machine.rotary != null
        val cnc = machine.head.deviceId in cncHeads
        fun advance(expected: SetupStep) {
            if (!machine.valid || step != expected || !active) return
            val next = plan.steps.getOrNull(index + 1) ?: COMPLETE
            if (next == CAMERA || next == COMPLETE) {
                prefs.edit { putString(plan.key, next.name) }
                active = false
            }
            step = next
        }
        fun previous() {
            if (!machine.canLeave) return
            if (active) {
                active = false
                if (cnc) step = GOGGLES
            } else leave()
        }
        BackHandler { previous() }
        Column(Modifier.fillMaxSize()) {
            val title = if (cnc) stringResource(R.string.ms_guide_a400_cnc_initial_setup_guidance)
                else moduleName(machine.head.deviceId) + " · " + stringResource(R.string.machining_setup_title)
            StockPageHeader(title, ::previous, height = 100.dp) {
                if (!active && step != plan.steps.first()) {
                    StockSecondaryButton({
                        prefs.edit { remove(plan.key) }
                        step = plan.steps.first()
                    }, enabled = machine.idle) { Text(stringResource(R.string.machining_setup_restart)) }
                }
            }
            if (machine.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            else LinearProgressIndicator(progress = { if (step == COMPLETE) 1f else (index + 1f) / plan.steps.size },
                modifier = Modifier.fillMaxWidth())
            machine.errorText()?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(12.dp)) }
            key(step, active) {
                val expected = step
                when {
                    step == COMPLETE -> Column(Modifier.fillMaxSize().padding(48.dp),
                        Arrangement.spacedBy(26.dp, Alignment.CenterVertically), Alignment.CenterHorizontally) {
                        Text(stringResource(R.string.ms_guide_a400_setup_guidance_completed_title),
                            style = MaterialTheme.typography.headlineLarge)
                        Text(stringResource(R.string.machining_setup_complete))
                        StockPrimaryButton(::leave, enabled = machine.canLeave) { Text(stringResource(R.string.ms_all_done)) }
                    }
                    !active || cnc -> SetupInstructions(expected, machine.head.deviceId, rotary, machine.idle, active) {
                        if (active && expected != TOOLS) advance(expected)
                        else machine.perform {
                            machine.guard()
                            if (expected == TOOLS) advance(expected)
                            else if (step == expected) {
                                active = true
                                if (cnc) advance(expected)
                            }
                        }
                    }
                    else -> LaserSetupStep(machine, expected) { advance(expected) }
                }
            }
        }
    }
}

private data class Instruction(val title: Int, val description: Int, val image: Int, val check: Int? = null)

@Composable
private fun SetupInstructions(step: SetupStep, head: Int, rotary: Boolean, idle: Boolean, active: Boolean, next: () -> Unit) {
    val page = when (step) {
        GOGGLES -> Instruction(R.string.ms_guide_a400_cnc_1_4_subtitle, R.string.ms_guide_a400_cnc_1_4_msg,
            R.drawable.stock_job_pic_setup_for_cnc_job_safety_goggles)
        MATERIAL -> Instruction(R.string.ms_guide_a400_cnc_2_4_subtitle,
            if (rotary) R.string.ms_guide_a400_cnc_2_4_four_axial_msg else R.string.ms_guide_a400_cnc_2_4_tri_axial_msg,
            if (rotary) R.drawable.setup_pic_guide_cnc_four_fix_prepare_material_360x320 else R.drawable.setup_pic_guide_cnc_prepare_material_360x320,
            if (rotary) R.string.ms_a400_cnc_four_axial_guide_accept else R.string.ms_a400_cnc_tri_axial_guide_accept)
        BIT -> Instruction(R.string.ms_guide_a400_cnc_3_4_subtitle,
            if (rotary) R.string.ms_guide_a400_cnc_3_4_four_axial_msg else R.string.ms_guide_a400_cnc_3_4_tri_axial_msg,
            R.drawable.setup_pic_guide_cnc_prepare_tool_head_360x320, R.string.machining_setup_bit)
        TOOLS -> Instruction(R.string.ms_guide_a400_cnc_4_4_subtitle,
            if (rotary) R.string.ms_guide_a400_cnc_4_4_four_axial_msg else R.string.ms_guide_a400_cnc_4_4_tri_axial_msg,
            if (rotary) R.drawable.setup_pic_tools_screen_four_fix_en_578x434 else R.drawable.setup_pic_tools_screen_en_578x434)
        MANUAL_FOCUS -> Instruction(R.string.ms_a400_guide_laser_manual_focus_calibration_intro_title,
            R.string.ms_a400_guide_laser_manual_focus_calibration_intro_desc,
            R.drawable.setup_pic_initialize_1_6w_laser_module_manual_focus_calibration)
        CAMERA -> Instruction(R.string.ms_guide_a400_camera_calibration_title, R.string.machining_setup_camera,
            R.drawable.setup_pic_initialize_10w_laser_module_camera_calibration)
        THICKNESS -> Instruction(R.string.ms_guide_a400_thickness_m_calibration_title,
            R.string.ms_guide_a400_thickness_measurement_calibration_msg_desc, R.drawable.stock_laser_platform_10w)
        PLATFORM -> Instruction(R.string.ms_guide_a400_laser_40w_platform_height_calibration_title,
            R.string.ms_guide_a400_platform_height_calibration_msg_desc,
            if (head == 23) R.drawable.stock_laser_platform_2w else R.drawable.stock_laser_platform_40w)
        CENTER -> Instruction(R.string.ms_a400_guide_laser_10w_central_axis_calibration_title,
            R.string.ms_a400_guide_laser_10w_central_axis_calibration_step_1_msg_desc, laserCalibrationIllustration(head, rotary = true))
        COMPLETE -> return
    }
    var accepted by remember(idle) { mutableStateOf(false) }
    Row(Modifier.fillMaxSize().padding(40.dp), Arrangement.spacedBy(40.dp), Alignment.CenterVertically) {
        Image(painterResource(page.image), null, Modifier.weight(1f).aspectRatio(578f / 434f).clip(RoundedCornerShape(18.dp)))
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), Arrangement.spacedBy(22.dp)) {
            Text(stringResource(page.title), style = MaterialTheme.typography.headlineMedium)
            Text(stringResource(page.description), style = MaterialTheme.typography.titleLarge)
            page.check?.let {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(accepted, { accepted = it }, enabled = idle)
                    Text(stringResource(it))
                }
            }
            StockPrimaryButton(next, enabled = idle && (page.check == null || accepted)) {
                Text(stringResource(when {
                    step == TOOLS -> R.string.ms_all_done
                    step == CAMERA -> R.string.stock_continue
                    active || step == GOGGLES -> R.string.stock_next
                    else -> R.string.stock_start
                }))
            }
        }
    }
}

@Composable
private fun LaserSetupStep(machine: MachiningMachine, step: SetupStep, verified: () -> Unit) {
    MachiningJogPane(machine) {
            when (step) {
                CAMERA -> LaserCamera(machine, onSaved = verified)
                THICKNESS -> ThicknessCalibration(machine, verified)
                MANUAL_FOCUS -> if (machine.rotary == null && machine.guardedLaserOutput) ManualFocusSweep(machine, verified) else {
                    val initial = machine.snapshot.coordinates
                    Text(stringResource(R.string.lsr_manual))
                    LaserAction(machine, stringResource(R.string.stock_continue), stringResource(R.string.machining_setup_focus),
                        machine.canAdjustLaser() && initial.validFrame() && initial.homed) { wire ->
                        check(wire.query(ReadOnlyCommands.coordinates()) == initial)
                        machine.guard()
                        verified()
                    }
                }
                else -> LaserContact(machine, stringResource(if (step == CENTER) R.string.lsr_center else R.string.lsr_platform), verified)
        }
    }
}
