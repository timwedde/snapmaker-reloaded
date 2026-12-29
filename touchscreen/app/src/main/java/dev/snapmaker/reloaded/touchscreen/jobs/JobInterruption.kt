package dev.snapmaker.reloaded.touchscreen.jobs

import dev.snapmaker.reloaded.job.JobPhase
import dev.snapmaker.reloaded.job.JobState
import dev.snapmaker.reloaded.jobs.WorkType
import dev.snapmaker.reloaded.touchscreen.FaultCopy
import dev.snapmaker.reloaded.touchscreen.R
import dev.snapmaker.reloaded.touchscreen.faultCopy

internal data class JobInterruption(
    val title: Int, val guidance: Int?, val detail: Int, val illustration: Int,
    val result: Int?, val issue: Int?, val refill: Boolean,
)

// Return codes belong to the action response, independently of 0xac:01 issue reports.
// Mapping follows common/error.h and service/client_node.h, PRIVATE_ERROR_BASE = 200.
private fun resultCopy(result: Int, fdm: Boolean): FaultCopy = when (result) {
    1, 11, 17 -> FaultCopy(R.string.fr_busy, R.string.fr_interrupted)
    2, 3 -> FaultCopy(R.string.fr_timeout, R.string.fr_unknown_job)
    4, 5, 19 -> FaultCopy(R.string.fr_unsupported, R.string.fr_interrupted)
    7, 217 -> FaultCopy(R.string.fr_offline, R.string.fr_replace_help)
    12 -> FaultCopy(R.string.fr_hardware, R.string.fr_unknown)
    13, 202, 205, 206 -> FaultCopy(R.string.fr_state, R.string.fr_interrupted)
    14, 218 -> FaultCopy(R.string.fr_blocked, R.string.fr_blocked_help)
    16, 203 -> FaultCopy(R.string.fr_home, R.string.fr_home_help)
    204, 209 -> FaultCopy(R.string.fr_file, R.string.fr_file_help)
    207, 208, 213 -> FaultCopy(R.string.fr_record, R.string.fr_record_help)
    210 -> FaultCopy(R.string.issue_save_failed, R.string.fr_record_help)
    211 -> FaultCopy(R.string.issue_toolhead_resume, R.string.fr_record_help)
    212 -> FaultCopy(R.string.issue_stop_parameters, R.string.fr_interrupted)
    214 -> FaultCopy(R.string.job_file_mismatch, R.string.fr_replace_help)
    215 -> FaultCopy(R.string.fr_standby, R.string.fr_unknown_job)
    216 -> checkNotNull(faultCopy(2050, 1))
    219 -> FaultCopy(R.string.issue_extruder_mismatch, R.string.fr_nozzle)
    220 -> FaultCopy(R.string.issue_nozzle_mismatch, R.string.fr_nozzle)
    221 -> FaultCopy(R.string.issue_nozzle_temperature, R.string.fr_nozzle)
    222 -> FaultCopy(R.string.issue_filament_runout, R.string.fr_filament)
    in 223..226 -> checkNotNull(faultCopy(15, result - 220))
    227 -> FaultCopy(R.string.issue_door_open, if (fdm) R.string.print_door else R.string.machining_job_door)
    // The laser result order differs from both the owner fault numbers and APK's table.
    in 228..236 -> checkNotNull(faultCopy(20, listOf(1, 2, 3, 4, 9, 10, 5, 13, 6)[result - 228]))
    else -> FaultCopy(if (fdm) R.string.print_action_failed else R.string.fr_request, R.string.fr_interrupted)
}

internal fun JobState.interruption(): JobInterruption? {
    if (emergencyStopReported || phase in setOf(JobPhase.EMPTY, JobPhase.COMPLETED)) return null
    val fdm = identity?.workType == WorkType.FDM
    val result = resultCode?.takeIf { it != 0 && phase != JobPhase.STOPPED && phase != JobPhase.STOPPING }
    val issue = issueCode?.takeUnless { it in setOf(0, 12, 21) }
    if (result == null && (issue == null || phase in setOf(JobPhase.RESUMING, JobPhase.PAUSING))) return null
    if (result == null && issue in setOf(1, 3, 16, 17, 18, 19) && phase !in setOf(JobPhase.PAUSED, JobPhase.FAILED))
        return null
    val rejection = result?.let { resultCopy(it, fdm) }
    val title = rejection?.title ?: when (issue) {
        1 -> R.string.issue_gcode_pause
        2 -> R.string.issue_filament_change
        3 -> R.string.issue_filament_runout
        4 -> R.string.issue_toolhead_protection
        5 -> R.string.issue_abnormal_temperature
        6 -> R.string.issue_line_mismatch
        7 -> R.string.issue_transfer_failed
        8 -> R.string.issue_emergency_stop
        9 -> R.string.issue_toolhead_resume
        10 -> R.string.issue_stop_parameters
        11 -> R.string.issue_stop_failed
        13 -> R.string.issue_pause_parameters
        14 -> R.string.issue_save_failed
        15 -> R.string.issue_pause_failed
        16 -> R.string.issue_door_open
        17 -> R.string.issue_extruder_mismatch
        18 -> R.string.issue_nozzle_mismatch
        19 -> R.string.issue_nozzle_temperature
        20, 22 -> R.string.issue_fault_stop
        else -> R.string.issue_unknown
    }
    val refill = canRefill && title == R.string.issue_filament_runout
    val detail = when {
        phase == JobPhase.STOPPED -> R.string.issue_stopped_detail
        !connected -> R.string.issue_disconnected_detail
        phase == JobPhase.STOPPING -> R.string.issue_stopping_detail
        recoveryRefused -> if (refill) R.string.recovery_refill else R.string.recovery_refused
        refill && startRunout -> R.string.print_start_refill
        refill && result == 222 -> R.string.issue_filament_resume_rejected
        phase == JobPhase.READY -> if (fdm) R.string.print_start_failed else R.string.fr_not_started
        phase == JobPhase.PAUSED -> R.string.issue_pause_detail
        phase == JobPhase.FAILED -> R.string.issue_failure_detail
        else -> R.string.fr_interrupted
    }
    val guidance = when {
        refill && result == 222 -> null
        rejection != null -> rejection.guidance
        issue == 16 -> if (fdm) R.string.print_door else R.string.machining_job_door
        issue == 4 && identity?.workType == WorkType.CNC -> R.string.machining_job_stall
        issue in setOf(17, 18, 19) -> R.string.fr_nozzle
        issue in setOf(20, 22) -> R.string.fr_blocked_help
        issue in setOf(6, 7) -> R.string.fr_file_help
        else -> null
    }
    val picture = when {
        title == R.string.issue_door_open -> R.drawable.fault_pic_warning_enclosure_120x120
        title == R.string.issue_filament_runout -> R.drawable.fault_pic_warning_filament_runout_120x120
        guidance == R.string.fr_file_help -> R.drawable.fault_pic_a400_file_error_160x160
        guidance == R.string.fr_record_help -> R.drawable.fault_pic_warning_power_outage_120x120
        result == 236 || phase == JobPhase.STOPPED -> R.drawable.ic_pic_a400_error_112x112
        else -> R.drawable.print_warning
    }
    return JobInterruption(title, guidance?.takeUnless { it == detail }, detail, picture, result, issue, refill)
}
