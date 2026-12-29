package dev.snapmaker.reloaded.touchscreen.machining

import java.util.concurrent.atomic.AtomicBoolean
import dev.snapmaker.reloaded.protocol.ModuleInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.edit
import dev.snapmaker.reloaded.touchscreen.R
import dev.snapmaker.reloaded.touchscreen.StockPrimaryButton
import dev.snapmaker.reloaded.touchscreen.StockSecondaryButton

@Composable
internal fun LaserCamera(machine: MachiningMachine, onSaved: (() -> Unit)? = null) {
    if (machine.head.deviceId !in cameraHeads || machine.rotary != null) return
    if (!cameraAvailable) {
        Text(stringResource(R.string.camera_simulator))
        return
    }
    val context = LocalContext.current
    var photo by remember(machine) { mutableStateOf<CameraPhoto?>(null) }
    val operator = rememberLaserOperator(machine)
    var engraved by remember(machine) { mutableStateOf(false) }
    var stop by remember(machine) { mutableStateOf<AtomicBoolean?>(null) }
    var calibrated by remember(machine) { mutableStateOf(false) }
    var capturing by remember(machine) { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (machine.head.deviceId == 14 && onSaved == null) ThicknessCalibration(machine)
        Text(stringResource(R.string.ms_guide_a400_camera_calibration_title), style = MaterialTheme.typography.titleLarge)
        val pending = stop
        if (pending != null) {
            Text(stringResource(R.string.camera_engraving))
            StockPrimaryButton({ pending.set(true) }) { Text(stringResource(R.string.stop_job)) }
        } else if (!engraved) {
            LaserAction(machine, stringResource(R.string.camera_engrave), stringResource(R.string.camera_engrave_confirm),
                operator != null && machine.canAdjustLaser()) { wire ->
                val request = AtomicBoolean()
                stop = request
                try {
                    machine.engraveCameraTarget(context, wire, checkNotNull(operator), request)
                    engraved = true
                } finally { stop = null }
            }
        } else {
            val vector = context.cameraVector(machine.head)
            LaserAction(machine, stringResource(R.string.camera_align),
                stringResource(R.string.camera_align_confirm, vector[0], vector[1], vector[2]),
                operator != null && machine.canAdjustLaser()) { wire ->
                val camera = CameraMotion(wire, machine.head) { check(operator?.get() == true); machine.guard() }
                camera.prepare()
                check(context.cameraVector(machine.head) == vector)
                camera.position(vector[0], vector[1], vector[2], 1500)
                val shot = camera.withLight(100) {
                    cameraPhoto(context, wire, machine.head, CameraMode.CALIBRATION, guard = camera::guard)
                }
                context.saveCalibrationPhoto(machine.head, shot)
                calibrated = true
                photo = shot
            }
        }
        if (onSaved != null) return@Column
        Text(stringResource(R.string.camera_note))
        StockSecondaryButton({
            machine.perform { wire ->
                capturing = true
                try {
                    calibrated = false
                    photo = machine.takeCameraPhoto(context, wire)
                } finally {
                    capturing = false
                }
            }
        }, enabled = machine.canAdjustLaser()) {
            Text(stringResource(if (capturing) R.string.camera_wait else R.string.camera_capture))
        }
    }
    photo?.let { CameraPreview(it, machine.head.takeIf { calibrated }, onSaved) { photo = null } }
}

@Composable
private fun CameraPreview(photo: CameraPhoto, head: ModuleInfo?, onSaved: (() -> Unit)?, close: () -> Unit) {
    val context = LocalContext.current
    val prefs = remember { context.cameraPrefs() }
    val bitmap = remember(photo) { photo.bitmap.asImageBitmap() }
    var saved by remember(photo) {
        val previous = if (head != null) context.cameraGeometry(head) else prefs.getString(photo.referenceKey, null)
        mutableStateOf(previous?.let {
            readCameraReference(it, photo.corners, bitmap.width, bitmap.height)
        })
    }
    var points by remember(photo) { mutableStateOf(saved.orEmpty()) }
    var detecting by remember(photo) { mutableStateOf(true) }
    var detected by remember(photo) { mutableStateOf<List<CameraPoint>?>(null) }
    LaunchedEffect(photo) {
        detected = withContext(Dispatchers.Default) { detectCameraPoints(photo.bitmap) }
        points = detected ?: saved.orEmpty()
        detecting = false
    }
    val calibration = remember(photo, points) { photo.calibration(points) }
    val valid = calibration != null
    var corrected by remember(photo, points) { mutableStateOf(false) }
    val preview by produceState<android.graphics.Bitmap?>(null, photo, corrected, calibration) {
        value = null
        if (corrected && calibration != null) {
            var rendered: android.graphics.Bitmap? = null
            try {
                withContext(Dispatchers.Default) {
                    rendered = photo.correctedPreview(calibration)
                }
                value = rendered
                rendered = null
            } finally {
                rendered?.recycle()
            }
        }
    }
    DisposableEffect(preview) {
        val current = preview
        onDispose { if (current != null && !current.isRecycled) current.recycle() }
    }
    Dialog(close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Row(Modifier.padding(20.dp), horizontalArrangement = Arrangement.spacedBy(24.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f).fillMaxHeight(), contentAlignment = Alignment.Center) {
                    if (corrected) {
                        preview?.takeIf { !it.isRecycled }?.let {
                            val previewImage = remember(it) { it.asImageBitmap() }
                            Image(previewImage, stringResource(R.string.camera_corrected),
                                Modifier.fillMaxSize())
                        }
                    } else Box(Modifier.aspectRatio(bitmap.width.toFloat() / bitmap.height)) {
                        Image(bitmap, stringResource(R.string.camera_capture), Modifier.fillMaxSize(),
                            contentScale = ContentScale.FillBounds)
                        Canvas(Modifier.matchParentSize().pointerInput(points, detecting) {
                            if (!detecting) detectTapGestures { tap ->
                                if (tap.x >= 0 && tap.x < size.width && tap.y >= 0 && tap.y < size.height) {
                                    val point = CameraPoint((tap.x * bitmap.width / size.width).toInt(),
                                        (tap.y * bitmap.height / size.height).toInt())
                                    if (points.size < 4) {
                                        points += point
                                    } else {
                                        val nearest = points.indices.minBy { i ->
                                            val dx = points[i].x - point.x
                                            val dy = points[i].y - point.y
                                            dx * dx + dy * dy
                                        }
                                        points = points.toMutableList().apply { set(nearest, point) }
                                    }
                                }
                            }
                        }) {
                            val sx = size.width / bitmap.width
                            val sy = size.height / bitmap.height
                            val lineWidth = 2.dp.toPx()
                            val outerRadius = 7.dp.toPx()
                            val innerRadius = 5.dp.toPx()
                            fun mark(p: CameraPoint) = Offset((p.x + .5f) * sx, (p.y + .5f) * sy)
                            val closePoly = points.size == 4
                            for (i in points.indices) {
                                val current = mark(points[i])
                                if (i > 0 || closePoly) {
                                    drawLine(Color.Cyan, mark(points[if (i == 0) 3 else i - 1]), current, lineWidth)
                                }
                                drawCircle(Color.Black, outerRadius, current)
                                drawCircle(Color.Cyan, innerRadius, current)
                            }
                        }
                    }
                }
                Column(Modifier.width(360.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(stringResource(R.string.camera_reference), style = MaterialTheme.typography.headlineSmall)
                    if (detecting) {
                        Text(stringResource(R.string.camera_detecting))
                        StockSecondaryButton(close) { Text(stringResource(R.string.files_close)) }
                        return@Column
                    }
                    when {
                        corrected -> Text(stringResource(R.string.camera_corrected))
                        detected == null -> Text(stringResource(R.string.camera_missing))
                        points == detected -> Text(stringResource(R.string.camera_detected))
                    }
                    if (!corrected) Text(stringResource(if (head == null) R.string.camera_instructions else R.string.camera_share))
                    StockSecondaryButton({ corrected = !corrected }, enabled = valid) {
                        Text(stringResource(if (corrected) R.string.camera_edit else R.string.camera_rectify))
                    }
                    for ((i, point) in points.withIndex()) {
                        val target = photo.corners[i]
                        Text(stringResource(R.string.camera_pair, point.x, point.y, target.x, target.y))
                    }
                    if (points.size == 4 && !valid) Text(stringResource(R.string.camera_invalid),
                        color = MaterialTheme.colorScheme.error)
                    if (points == saved) Text(stringResource(R.string.camera_saved))
                    if (valid && points == saved && onSaved != null) {
                        StockPrimaryButton(onSaved) { Text(stringResource(R.string.mc_use)) }
                    }
                    if (!corrected) StockSecondaryButton({ points = points.dropLast(1) }, enabled = points.isNotEmpty()) {
                        Text(stringResource(R.string.camera_undo))
                    }
                    if (!corrected) saved?.takeIf { it != points }?.let { previous ->
                        StockSecondaryButton({ points = previous }) { Text(stringResource(R.string.camera_restore)) }
                    }
                    if (!corrected) detected?.takeIf { it != points && it != saved }?.let { automatic ->
                        StockSecondaryButton({ points = automatic }) { Text(stringResource(R.string.camera_auto)) }
                    }
                    StockPrimaryButton({
                        val geometry = cameraReference(points, photo.corners)
                        if (head != null) context.saveCameraGeometry(head, geometry)
                        else prefs.edit { putString(photo.referenceKey, geometry) }
                        saved = points
                        onSaved?.invoke()
                    }, enabled = valid && points != saved) {
                        Text(stringResource(if (head != null) R.string.camera_publish else if (saved == null) R.string.camera_save else R.string.camera_replace))
                    }
                    StockSecondaryButton(close) { Text(stringResource(R.string.files_close)) }
                }
            }
        }
    }
}
