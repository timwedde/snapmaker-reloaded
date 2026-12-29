package dev.snapmaker.reloaded.touchscreen.jobs

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.snapmaker.reloaded.touchscreen.R
import dev.snapmaker.reloaded.touchscreen.StockAlertDialog
import dev.snapmaker.reloaded.touchscreen.StockPrimaryButton
import dev.snapmaker.reloaded.touchscreen.StockSecondaryButton
import dev.snapmaker.reloaded.touchscreen.moduleName

private enum class ReviewStep(val title: Int, val message: Int, val icon: Int) {
    HEAD(R.string.print_wrong_head, R.string.stock_mismatched_toolhead, R.drawable.print_warning),
    NOZZLE(R.string.print_wrong_nozzle, R.string.stock_mismatched_nozzle, R.drawable.print_warning),
    RETRACTION(R.string.print_long_retraction, R.string.stock_long_retraction, R.drawable.print_failure),
    CLEAN(R.string.stock_will_start, R.string.stock_start_clean, R.drawable.print_clean)
}

/** The stock warnings are advisory. Only the final clean-plate decision may start the job. */
@Composable
internal fun StartReviewDialog(review: PrintStartReview, fileName: String, busy: Boolean,
    cancel: () -> Unit, proceed: () -> Unit) {
    val steps = remember(review) {
        buildList {
            if (review.toolheadMismatch) add(ReviewStep.HEAD)
            if (review.nozzleMismatches.isNotEmpty()) add(ReviewStep.NOZZLE)
            if (review.longRetraction) add(ReviewStep.RETRACTION)
            add(ReviewStep.CLEAN)
        }
    }
    var page by rememberSaveable(review) { mutableIntStateOf(0) }
    val step = steps[page.coerceIn(steps.indices)]
    val cleanup = step == ReviewStep.CLEAN
    key(step) {
        StockAlertDialog(onDismissRequest = cancel,
            title = { Text(if (cleanup) stringResource(step.title, fileName) else stringResource(step.title)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(24.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                        Image(painterResource(step.icon), null, Modifier.size(112.dp))
                        Text(stringResource(step.message))
                    }
                    if (step == ReviewStep.HEAD || step == ReviewStep.NOZZLE) {
                        Row(horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                            listOf(true, false).forEach { file ->
                                Column(Modifier.weight(1f)) {
                                    Text(stringResource(if (file) R.string.print_file else R.string.print_machine))
                                    if (step == ReviewStep.HEAD) {
                                        Text(moduleName(if (file) checkNotNull(review.metadata.declaredToolheadId) else review.head.deviceId),
                                            color = Color(0xFFFF5454))
                                    } else {
                                        listOf(review.metadata.nozzle0DiameterMm, review.metadata.nozzle1DiameterMm).forEachIndexed { index, declared ->
                                            val side = stringResource(if (index == 0) R.string.stock_nozzle_l else R.string.stock_nozzle_r)
                                            val diameter = if (file) declared else review.fdm.extruders.singleOrNull { it.index == index }?.nozzleDiameter
                                            Text("$side - ${diameter?.let { "$it mm" } ?: "—"}",
                                                color = if (index in review.nozzleMismatches) Color(0xFFFF5454) else Color.White)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                StockPrimaryButton({ if (cleanup) proceed() else page = steps.indexOf(step) + 1 }, enabled = !busy) {
                    Text(stringResource(if (cleanup) R.string.stock_next else R.string.stock_continue))
                }
            },
            dismissButton = { StockSecondaryButton(cancel, enabled = !busy) { Text(stringResource(R.string.cancel)) } })
    }
}
