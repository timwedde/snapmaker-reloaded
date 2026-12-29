package dev.snapmaker.reloaded.touchscreen.jobs

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.snapmaker.reloaded.job.JobPhase
import dev.snapmaker.reloaded.job.JobProgress
import dev.snapmaker.reloaded.job.JobState
import dev.snapmaker.reloaded.jobs.ExecutableLines
import dev.snapmaker.reloaded.jobs.JobIdentity
import dev.snapmaker.reloaded.jobs.JobMetadata
import dev.snapmaker.reloaded.jobs.WorkType
import dev.snapmaker.reloaded.touchscreen.R

internal class JobTimeline(val identity: JobIdentity, val metadata: JobMetadata, val commands: ExecutableLines?)

internal data class DisplayProgress(val fraction: Float, val label: String, val subtitle: String)

/** Home and the full job screen must describe the same controller observation. */
@Composable
internal fun PrintOwner.displayProgress(job: JobState): DisplayProgress {
    val elapsed = if (job.identity?.workType != WorkType.FDM && job.phase == JobPhase.WORKING) {
        observedSeconds.collectAsStateWithLifecycle().value
    } else null
    return displayProgress(job, elapsed)
}

@Composable
internal fun PrintOwner.displayProgress(job: JobState, elapsed: Long?): DisplayProgress {
    val current by timeline.collectAsStateWithLifecycle()
    val file = current?.takeIf { it.identity == job.identity }
    val commands = file?.commands
    val fdm = job.identity?.workType == WorkType.FDM
    val fraction = if (fdm) JobProgress.fdmFraction(job, commands)
        else JobProgress.fraction(job.consumedLines, file?.metadata?.declaredLines ?: file?.identity?.physicalLineCount)
    val label = if (!fdm && fraction == null) "—" else "${((fraction ?: 0.0) * 100).toInt()}%"
    val subtitle = if (!job.connected) stringResource(R.string.disconnected) else when (job.phase) {
        JobPhase.PAUSING -> stringResource(R.string.controller_mode_pausing)
        JobPhase.PAUSED -> stringResource(R.string.controller_mode_paused)
        JobPhase.RESUMING -> stringResource(R.string.controller_mode_resuming)
        JobPhase.STOPPING -> stringResource(R.string.controller_mode_stopping)
        JobPhase.STOPPED -> stringResource(R.string.cnc_off)
        JobPhase.COMPLETED -> stringResource(R.string.stock_job_finished)
        JobPhase.RECOVERING -> stringResource(R.string.controller_mode_recovering)
        JobPhase.WORKING -> if (fdm) {
            fdmSubtitle(job.consumedLines, commands, file?.metadata?.estimatedSeconds, fraction)
        } else {
            val remaining = elapsed?.let { JobProgress.estimatedRemainingSeconds(it, file?.metadata?.estimatedSeconds, fraction) }
            stringResource(R.string.stock_print_remaining, remaining?.let { duration(it) } ?: "—")
        }
        JobPhase.FAILED, JobPhase.UNKNOWN -> "—"
        else -> stringResource(R.string.stock_print_preparing)
    }
    return DisplayProgress(fraction?.toFloat() ?: 0f, label, subtitle)
}

@Composable
private fun fdmSubtitle(cursor: Long?, commands: ExecutableLines?, estimate: Long?, fraction: Double?): String {
    if (cursor == null || commands == null) return stringResource(R.string.stock_print_preparing)
    if (commands.finishing(cursor)) return stringResource(R.string.controller_mode_finishing)
    if (commands.preparing(cursor)) return stringResource(R.string.stock_print_preparing)
    // M73 R carries whole minutes. Do not invent second-level precision between markers.
    val minutes = commands.remainingMinutes(cursor)
    if (minutes != null) return if (minutes == 0) stringResource(R.string.print_under_minute)
        else stringResource(R.string.print_remaining_minutes, minutes)
    val remaining = JobProgress.fdmRemainingSeconds(estimate, fraction)
    return if (remaining == null) stringResource(R.string.controller_mode_printing)
        else stringResource(R.string.stock_print_remaining, duration(remaining))
}
