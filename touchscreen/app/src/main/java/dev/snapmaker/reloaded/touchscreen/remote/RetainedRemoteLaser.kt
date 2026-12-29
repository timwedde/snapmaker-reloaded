package dev.snapmaker.reloaded.touchscreen.remote

import android.content.Context
import dev.snapmaker.reloaded.control.ControllerSession
import dev.snapmaker.reloaded.controller.MotionAxis
import dev.snapmaker.reloaded.protocol.ModuleInfo
import dev.snapmaker.reloaded.protocol.ReadOnlyCommands
import dev.snapmaker.reloaded.remote.*
import dev.snapmaker.reloaded.touchscreen.R
import dev.snapmaker.reloaded.touchscreen.jobs.PrintOwner
import dev.snapmaker.reloaded.touchscreen.machining.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt

internal class RetainedRemoteLaser(private val context: Context, private val print: PrintOwner,
    private val approvals: RemoteApprovalBroker, private val headId: () -> Int) : RemoteLaserActions {
    private val approved = AtomicReference<Pair<LaserChange, ModuleInfo>?>()

    private suspend fun <T> withHead(block: suspend (ControllerSession, ModuleInfo) -> T): T =
        print.remoteLaser { wire ->
            check(headId() in cameraHeads)
            val modules = wire.query(ReadOnlyCommands.modules())
            val head = checkNotNull(modules.activeHead())
            check(head.deviceId in cameraHeads && head.deviceId == headId() && head.serialNumber != 0L)
            check(modules.none { it.deviceId == 6 })
            withContext(Dispatchers.IO) { block(wire, head) }
        }

    override suspend fun confirm(client: RemoteClientName, change: LaserChange): Boolean {
        val installed = withHead { _, head -> head }
        val text = when (change) {
            is LaserChange.Capture -> with(change.position) {
                context.getString(R.string.remote_laser_capture, x, y, z, change.feed)
            }
            is LaserChange.Measure -> with(change.position) {
                check(installed.deviceId == 14)
                context.getString(R.string.remote_laser_measure, x, y)
            }
            is LaserChange.Calibrate -> {
                check(change.head == installed.deviceId)
                context.getString(R.string.remote_laser_calibrate)
            }
            is LaserChange.SetVector -> with(change.position) {
                check(change.head == installed.deviceId)
                context.getString(R.string.remote_laser_vector, x, y, z)
            }
        }
        if (!approvals.approve(client, text)) return false
        approved.set(change to installed)
        return true
    }

    private suspend fun <T> confirmed(change: LaserChange, guard: () -> Unit,
        block: suspend (ControllerSession, ModuleInfo, () -> Unit) -> T): T {
        val (request, installed) = checkNotNull(approved.getAndSet(null))
        check(request === change)
        return withHead { wire, head ->
            check(head == installed)
            val admitted = {
                guard()
                check(wire.connected && print.canSelectRemoteFile && !print.state.value.emergencyStopReported &&
                    headId() == head.deviceId)
            }
            admitted()
            block(wire, head, admitted)
        }
    }

    override suspend fun capture(change: LaserChange.Capture, guard: () -> Unit) =
        confirmed(change, guard) { wire, head, admitted ->
            val motion = CameraMotion(wire, head, admitted)
            motion.prepare()
            with(change.position) { motion.position(x, y, z, change.feed) }
            captureRemote(context, wire, head, change.quality, motion::guard)
        }

    override suspend fun measure(change: LaserChange.Measure, guard: () -> Unit) =
        confirmed(change, guard) { wire, head, admitted ->
            measureThickness(context, wire, head, change.position.x, change.position.y, admitted)
        }

    override suspend fun geometry(head: Int) = withHead { _, installed ->
        check(installed.deviceId == head)
        val json = JSONObject(checkNotNull(context.cameraGeometry(installed)))
        fun read(key: String) = List(4) {
            val point = json.getJSONArray(key).getJSONObject(it)
            LaserPoint(point.getDouble("x"), point.getDouble("y"))
        }
        LaserGeometry(read("points"), read("corners"))
    }

    override suspend fun calibrationPhoto(head: Int) = withHead { _, installed ->
        check(installed.deviceId == head)
        checkNotNull(context.cameraCalibrationPhoto(installed))
    }

    override suspend fun calibrate(change: LaserChange.Calibrate, guard: () -> Unit) =
        confirmed(change, guard) { wire, head, admitted ->
            val dimensions = wire.query(ReadOnlyCommands.machineDimensions())
            val corners = cameraCorners(dimensions.length(MotionAxis.X), dimensions.length(MotionAxis.Y))
            require(change.geometry.corners == corners.map { LaserPoint(it.x.toDouble(), it.y.toDouble()) })
            val points = change.geometry.points.map { CameraPoint(it.x.roundToInt(), it.y.roundToInt()) }
            require(points.validCameraPoints(4096, 4096))
            admitted()
            context.saveCameraGeometry(head, cameraReference(points, corners))
        }

    override suspend fun vector(head: Int) = withHead { _, installed ->
        check(installed.deviceId == head)
        val (x, y, z) = context.cameraVector(installed)
        LaserVector(x, y, z)
    }

    override suspend fun setVector(change: LaserChange.SetVector, guard: () -> Unit) =
        confirmed(change, guard) { wire, head, admitted ->
            val dimensions = wire.query(ReadOnlyCommands.machineDimensions())
            with(change.position) {
                require(x in 0.0..dimensions.length(MotionAxis.X) && y in 0.0..dimensions.length(MotionAxis.Y) &&
                    z in 0.0..dimensions.length(MotionAxis.Z))
                admitted()
                context.saveCameraVector(head, x, y, z)
            }
        }
}
