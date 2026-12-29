package dev.snapmaker.reloaded.touchscreen.jobs

import android.text.format.DateFormat
import androidx.compose.foundation.clickable
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import dev.snapmaker.reloaded.jobs.WorkType
import dev.snapmaker.reloaded.controller.BedHeatMode
import dev.snapmaker.reloaded.jobs.JobMetadata
import dev.snapmaker.reloaded.touchscreen.R
import dev.snapmaker.reloaded.touchscreen.StockPopupSurface
import dev.snapmaker.reloaded.touchscreen.StockSecondaryButton
import dev.snapmaker.reloaded.touchscreen.moduleName
import dev.snapmaker.reloaded.touchscreen.stockClick
import java.nio.file.Path
import java.util.Locale

internal fun fileDescription(bytes: Long?, modified: Long): String {
    val size = when {
        bytes == null -> ""
        bytes / 1024 > 1024 -> "${bytes / 1024 / 1024} MB  "
        bytes > 1024 -> "${bytes / 1024} KB  "
        else -> "$bytes bytes  "
    }
    return size + DateFormat.format("MM-dd-yyyy  hh:mm", modified)
}

@Composable
internal fun rememberFileDescription(bytes: Long?, modified: Long): String =
    remember(bytes, modified) { fileDescription(bytes, modified) }

/** The same stock file-detail surface for USB previews and immutable local artifacts. */
@Composable
internal fun FileDetailDialog(name: String, path: Path, bytes: Long, modified: Long,
    metadata: JobMetadata, dismiss: () -> Unit, initialBedMode: BedHeatMode = BedHeatMode.GLOBAL,
    actions: @Composable (BedHeatMode) -> Unit) {
    var bedMode by rememberSaveable { mutableStateOf(initialBedMode) }
    var bedMenu by remember { mutableStateOf(false) }
    val type = LocalWorkType.current
    val matches = WorkType.fromFileName(name) == type && metadata.matchesWorkType(type)
    val values = detailValues(metadata, type)
    Dialog(dismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        val view = androidx.compose.ui.platform.LocalView.current
        DisposableEffect(view) {
            (view.parent as androidx.compose.ui.window.DialogWindowProvider).window.setDimAmount(0.9f)
            onDispose {}
        }
        Surface(Modifier.fillMaxWidth().padding(horizontal = 48.dp).height(640.dp),
            color = Color(0xFF212121), shape = RoundedCornerShape(16.dp)) {
            Row(Modifier.padding(48.dp), horizontalArrangement = Arrangement.spacedBy(48.dp)) {
                Column(Modifier.width(454.dp).fillMaxHeight()) {
                    Surface(Modifier.fillMaxWidth().weight(1f), shape = RoundedCornerShape(16.dp),
                        color = Color(0xFF212121), border = BorderStroke(2.dp, Color(0xFF090909))) {
                        Column(Modifier.padding(horizontal = 48.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                            Box(Modifier.padding(top = 34.dp).size(258.dp), contentAlignment = Alignment.Center) {
                                GcodeThumbnail(path, metadata.thumbnail, 258.dp) {
                                    Image(painterResource(R.drawable.stock_file), null, Modifier.size(258.dp))
                                }
                            }
                            Text(name, Modifier.padding(top = 14.dp), autoSize = TextAutoSize.StepBased(24.sp, 34.sp), lineHeight = 42.sp, fontWeight = FontWeight.Bold,
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(rememberFileDescription(bytes, modified),
                                Modifier.padding(top = 14.dp), fontSize = 24.sp, lineHeight = 32.sp, color = Color(0xFF6E6E6E),
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    if (type == WorkType.FDM) Box(Modifier.fillMaxWidth().height(125.dp), contentAlignment = Alignment.BottomCenter) {
                        Row(Modifier.fillMaxWidth().padding(start = 24.dp, bottom = 12.dp),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Text(stringResource(R.string.stock_bed_area), Modifier.weight(1f), color = Color(0xFF6E6E6E),
                                autoSize = TextAutoSize.StepBased(20.sp, 24.sp), maxLines = 1)
                            Box {
                                OutlinedButton(stockClick({ bedMenu = true }), Modifier.size(219.dp, 68.dp),
                                    shape = RoundedCornerShape(34.dp), border = BorderStroke(2.dp, Color(0xFF6E6E6E)),
                                    contentPadding = PaddingValues(start = 16.dp),
                                    colors = ButtonDefaults.outlinedButtonColors(contentColor = Color.White)) {
                                    Text(stringResource(if (bedMode == BedHeatMode.GLOBAL) R.string.file_detail_bed_whole else R.string.file_detail_bed_inner),
                                        Modifier.weight(1f), fontWeight = FontWeight.Normal, autoSize = TextAutoSize.StepBased(20.sp, 28.sp), maxLines = 1)
                                    Icon(painterResource(R.drawable.stock_print_drop_up), null, Modifier.size(68.dp))
                                }
                                if (bedMenu) {
                                    val offset = with(LocalDensity.current) {
                                        IntOffset(5.dp.roundToPx(), -(218.dp + 15.dp).roundToPx())
                                    }
                                    StockPopupSurface({ bedMenu = false }, Modifier.size(240.dp, 218.dp),
                                        Alignment.TopStart, offset, shadowElevation = 8.dp) {
                                        listOf(BedHeatMode.GLOBAL to R.string.file_detail_bed_whole, BedHeatMode.CENTER to R.string.file_detail_bed_inner).forEach { (mode, label) ->
                                            Box(Modifier.fillMaxWidth().height(109.dp).clickable(onClick = stockClick({ bedMode = mode; bedMenu = false })).padding(horizontal = 48.dp),
                                                contentAlignment = Alignment.CenterStart) {
                                                Text(stringResource(label), autoSize = TextAutoSize.StepBased(20.sp, 28.sp), maxLines = 1, color = Color.White)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                Column(Modifier.weight(1f).fillMaxHeight()) {
                    Box(Modifier.weight(1f).fillMaxWidth()) {
                        if (values.isEmpty()) {
                            Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                                Image(painterResource(R.drawable.stock_file), null, Modifier.size(148.dp))
                                Text(stringResource(R.string.file_detail_empty), Modifier.padding(top = 48.dp), fontSize = 24.sp, color = Color(0xFF6E6E6E))
                            }
                        } else Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                            values.chunked(2).forEach { row ->
                                Row(Modifier.fillMaxWidth().padding(top = 24.dp), horizontalArrangement = Arrangement.spacedBy(50.dp)) {
                                    row.forEach { (label, _) ->
                                        Text(label, Modifier.weight(1f), fontWeight = FontWeight.Bold, color = Color(0xFF6E6E6E),
                                            autoSize = TextAutoSize.StepBased(20.sp, 24.sp), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                    if (row.size == 1) Spacer(Modifier.weight(1f))
                                }
                                Row(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(50.dp)) {
                                    row.forEach { (_, value) ->
                                        Text(value, Modifier.weight(1f), fontSize = 24.sp, color = Color.White)
                                    }
                                    if (row.size == 1) Spacer(Modifier.weight(1f))
                                }
                            }
                        }
                    }
                    HorizontalDivider(thickness = 2.dp, color = Color(0xFF090909))
                    Spacer(Modifier.height(32.dp))
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                        StockSecondaryButton(dismiss, Modifier.weight(1f).height(92.dp)) { Text(stringResource(R.string.cancel)) }
                        Box(Modifier.weight(1f)) {
                            if (matches) actions(bedMode)
                            else Text(stringResource(R.string.job_file_mismatch), color = MaterialTheme.colorScheme.error)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun detailValues(data: JobMetadata, type: WorkType): List<Pair<String, String>> = buildList {
    fun channels(left: String, right: String?) = "L: $left" + (right?.let { " R: $it" } ?: "")
    data.declaredToolheadId?.let { add(stringResource(R.string.stock_file_toolhead) to moduleName(it)) }
    val estimate = data.estimatedSeconds?.takeIf { it > 0 }?.let { stringResource(R.string.stock_file_time) to (if (data.inferredTime) "≈ " else "") + duration(it) }
    if (type != WorkType.FDM) {
        estimate?.let { add(it) }
        if (data.declaredToolheadId == null) data.toolhead?.let { add(stringResource(R.string.stock_file_toolhead) to it) }
        data.isRotate?.let {
            add(stringResource(R.string.job_file_mode) to stringResource(if (it) R.string.job_file_rotary else R.string.job_file_flat))
        }
        if (data.isRotate == true) data.diameterMm?.let { add(stringResource(R.string.job_file_diameter) to "$it mm") }
        val power = data.powerPercent ?: data.inferredLaserPowerPercent?.takeIf { type == WorkType.LASER }
        power?.let { add(stringResource(R.string.job_file_power) to (if (data.powerPercent == null) "≈ $it%" else "$it%")) }
        data.workSpeedMmMin?.let { add(stringResource(R.string.job_file_speed) to "$it mm/min") }
        data.jogSpeedMmMin?.let { add(stringResource(R.string.job_file_jog) to "$it mm/min") }
        if (type == WorkType.CNC) data.spindleSpeed?.let { add(stringResource(R.string.job_file_spindle) to it.toString()) }
        for (axis in if (data.isRotate == true) "XYZB" else "XYZ") {
            val range = data.previewBounds(axis) ?: continue
            val prefix = if (axis in data.inferredBounds) "≈ " else ""
            val unit = if (axis == 'B') "°" else " mm"
            add(axis.toString() to "$prefix${range.start} … ${range.endInclusive}$unit")
        }
        return@buildList
    }
    data.filament0?.let { add(stringResource(R.string.file_detail_filament) to channels(it, data.filament1)) }
    fun target(value: Double?) = value?.takeIf { it > 0 }?.let { "${it.toInt()}°C" }
    val left = target(data.nozzle0TargetC)
    val right = target(data.nozzle1TargetC)
    if (left != null || right != null) {
        add(stringResource(R.string.file_detail_nozzle_temp) to channels(left ?: "—", right))
    }
    data.nozzle0DiameterMm?.let { add(stringResource(R.string.stock_file_nozzle) to channels("$it mm", data.nozzle1DiameterMm?.let { value -> "$value mm" })) }
    data.bedTargetC?.takeIf { it > 0 }?.let { add(stringResource(R.string.stock_bed_temp) to "${it.toInt()}°C") }
    if (data.layers != null || data.layerHeightMm != null) add(stringResource(R.string.stock_file_layers) to "${data.layers ?: "-"} / ${data.layerHeightMm?.let { "$it mm" } ?: "-"}")
    estimate?.let { add(it) }
    if (data.materialGrams != null || data.materialMeters != null) {
        fun amount(value: Double?) = value?.let { String.format(Locale.ENGLISH, "%.1f", it) } ?: "-"
        add(stringResource(R.string.stock_file_material) to "${amount(data.materialMeters)} m / ${amount(data.materialGrams)} g")
    }
}
