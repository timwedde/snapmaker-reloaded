package dev.snapmaker.reloaded.touchscreen.machining

import android.content.Context
import dev.snapmaker.reloaded.control.ControllerLease
import dev.snapmaker.reloaded.control.ControllerSession
import dev.snapmaker.reloaded.controller.CoordinateSystem
import dev.snapmaker.reloaded.controller.MotionAxis
import dev.snapmaker.reloaded.job.JobPhase
import dev.snapmaker.reloaded.job.JobSession
import dev.snapmaker.reloaded.jobs.JobArtifact
import dev.snapmaker.reloaded.protocol.CoordinateInfo
import dev.snapmaker.reloaded.protocol.ReadOnlyCommands
import java.util.Locale
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*

/** Four open strokes. The detector intersects their fitted lines, so corners need no double exposure. */
internal fun cameraTarget(center: CoordinateInfo): String = buildString {
    require(center.validFrame() && center.homed && center.coordinateSystem == CoordinateSystem.WORK.wireValue)
    val x = center.logical(MotionAxis.X)
    val y = center.logical(MotionAxis.Y)
    fun xy(dx: Int, dy: Int) = String.format(Locale.ROOT, "X%.3f Y%.3f", x + dx, y + dy)
    appendLine(";header_type: laser")
    appendLine(";is_rotate: false")
    for (axis in xyz) {
        val label = axis.name.lowercase()
        val radius = if (axis == MotionAxis.Z) 0 else 50
        appendLine(";min_${label}(mm): ${center.logical(axis) - radius}")
        appendLine(";max_${label}(mm): ${center.logical(axis) + radius}")
    }
    appendLine("M5")
    appendLine("G21")
    appendLine("G90")
    appendLine("M106 P0 S255")
    fun stroke(x0: Int, y0: Int, x1: Int, y1: Int) {
        appendLine("G0 ${xy(x0, y0)} F3000")
        appendLine("M3 P30")
        appendLine("G1 ${xy(x1, y1)} F700")
        appendLine("M5")
    }
    for (side in listOf(1, -1)) {
        stroke(-45 * side, 50 * side, 45 * side, 50 * side)
        stroke(50 * side, 45 * side, 50 * side, -45 * side)
    }
    appendLine("G0 ${xy(0, 0)} F3000")
    appendLine("M107 P0")
}

internal suspend fun MachiningMachine.engraveCameraTarget(context: Context, wire: ControllerSession,
    operator: AtomicBoolean, stop: AtomicBoolean) {
    val camera = CameraMotion(wire, head) {
        check(operator.get() && !stop.get())
        guard()
    }
    camera.prepare()
    checkLaser(wire, operator, locked = false)
    val status = wire.laserOffStatus(head.key)
    check(status.platformHeight in 0.001..420.0 && status.focalLengthWord in 1..65000) {
        "Calibrate platform height and focal length first"
    }
    val z = status.platformHeight + status.focalLengthWord / 1000.0
    check(camera.centerX >= 50 && camera.centerY >= 50)
    camera.position(camera.centerX, camera.centerY, z, 1800)
    val current = wire.query(ReadOnlyCommands.coordinates())
    if (current.coordinateSystem != CoordinateSystem.WORK.wireValue) {
        camera.guard()
        frameChecked(wire, current, CoordinateSystem.WORK, idleMotion)
    }
    val center = wire.query(ReadOnlyCommands.coordinates())
    check(center.validFrame() && center.homed)
    val job = JobSession.create(ControllerLease.borrowed(wire))
    val directory = withContext(Dispatchers.IO) { Files.createTempDirectory(context.cacheDir.toPath(), "camera-") }
    try {
        val target = withContext(Dispatchers.IO) {
            JobArtifact.import(cameraTarget(center).byteInputStream(), directory.resolve("job"), "Camera.nc")
        }
        job.select(target)
        job.connect()
        val review = job.reviewMachining()
        check(review.coordinates == center && review.head == head && review.rotary == null)
        checkLaser(wire, operator, locked = false)
        val receipt = job.confirmMachining(review, admitted = {
            camera.guard()
            check(it.coordinates == center && it.head == head &&
                it.laserStatus?.let { laser -> laser.outputZero() && laser.platformHeight == status.platformHeight &&
                    laser.focalLengthWord == status.focalLengthWord } == true)
        })
        withTimeout(120_000) {
            while (true) {
                val state = job.state.value
                check(state.connected && !state.emergencyStopReported && valid && !stop.get()) { "Camera engraving interrupted" }
                if (state.phase == JobPhase.COMPLETED) break
                check(state.phase in setOf(JobPhase.STARTING, JobPhase.WORKING)) { state.error ?: "Camera engraving stopped" }
                laserGuard(wire, operator)
                wire.faults.value?.let { check(it.emergency == null && it.faults.isEmpty() && it.restrictions.isEmpty()) }
                delay(150)
            }
            check(receipt.awaitResult() == 0)
            wire.nextControllerState()
            camera.guard()
            wire.laserOffStatus(head.key)
        }
    } finally {
        withContext(NonCancellable) {
            try {
                if (job.state.value.connected && job.state.value.phase in setOf(JobPhase.STARTING, JobPhase.WORKING,
                        JobPhase.PAUSING, JobPhase.PAUSED, JobPhase.FAILED)) {
                    withTimeout(10000) { check(job.stop().awaitResult() == 0) }
                }
            } finally {
                job.close()
                withContext(Dispatchers.IO) { directory.toFile().deleteRecursively() }
            }
        }
    }
}
