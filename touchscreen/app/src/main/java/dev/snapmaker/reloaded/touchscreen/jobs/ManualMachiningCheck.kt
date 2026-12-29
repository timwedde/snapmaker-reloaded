package dev.snapmaker.reloaded.touchscreen.jobs

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import dev.snapmaker.reloaded.job.MachiningReview
import dev.snapmaker.reloaded.touchscreen.R
import dev.snapmaker.reloaded.touchscreen.moduleName

@Composable
internal fun ManualMachiningCheck(review: MachiningReview, checked: Boolean, change: (Boolean) -> Unit) {
    if (!review.requiresManualReview) return
    if (review.metadata.declaredToolheadId == null) Text(stringResource(R.string.manual_no_head))
    if (review.metadata.isRotate == null) Text(stringResource(R.string.manual_no_rotary))
    if (review.head.deviceId == 2) Text(stringResource(R.string.manual_no_sensor))
    if (review.rotary != null && review.metadata.isRotate != true) Text(stringResource(R.string.manual_clearance))
    Row(Modifier.heightIn(min = 60.dp).toggleable(checked, role = Role.Checkbox, onValueChange = change),
        verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked, onCheckedChange = null)
        Text(stringResource(R.string.manual_confirm_tool, moduleName(review.head.deviceId)))
    }
}
