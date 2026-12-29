package dev.snapmaker.reloaded.touchscreen.jobs

import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.Modifier
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.dp
import dev.snapmaker.reloaded.touchscreen.R
import dev.snapmaker.reloaded.touchscreen.StockPopupMenuItem
import dev.snapmaker.reloaded.touchscreen.StockPopupSurface
import dev.snapmaker.reloaded.touchscreen.stockClick

enum class FileOrder(val label: Int) {
    DATE_ASCENDING(R.string.files_date_ascending), DATE_DESCENDING(R.string.files_date_descending),
    NAME_ASCENDING(R.string.files_name_ascending), NAME_DESCENDING(R.string.files_name_descending);

    fun <T> comparator(name: (T) -> String, modified: (T) -> Long): Comparator<T> = when (this) {
        DATE_ASCENDING -> compareBy(modified)
        DATE_DESCENDING -> compareByDescending(modified)
        NAME_ASCENDING -> compareBy(String.CASE_INSENSITIVE_ORDER, name)
        NAME_DESCENDING -> compareByDescending(String.CASE_INSENSITIVE_ORDER, name)
    }
}

@Composable
internal fun FileOrderMenu(order: FileOrder, select: (FileOrder) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = stockClick({ expanded = true }), modifier = Modifier.size(68.dp)
            .background(if (expanded) Color(0xFF2E2E2E) else Color.Transparent, CircleShape)) {
            Image(painterResource(R.drawable.stock_files_sort), stringResource(R.string.files_sort), Modifier.size(68.dp))
        }
        if (expanded) {
            val offset = with(LocalDensity.current) { IntOffset((-300).dp.roundToPx(), 78.dp.roundToPx()) }
            StockPopupSurface({ expanded = false }, Modifier.width(360.dp), Alignment.TopStart, offset) {
                FileOrder.entries.forEach { value ->
                    val active = order == value
                    StockPopupMenuItem(active, stockClick({ expanded = false; select(value) }),
                        contentPadding = PaddingValues(horizontal = 16.dp), role = null) {
                        Box(Modifier.size(68.dp)) {
                            if (active) Image(painterResource(R.drawable.stock_settings_blue_tick), null, Modifier.fillMaxSize())
                        }
                        Text(stringResource(value.label), Modifier.padding(start = 12.dp), maxLines = 1,
                            autoSize = TextAutoSize.StepBased(20.sp, 28.sp),
                            color = if (active) Color(0xFF1A41F5) else Color.White)
                    }
                }
            }
        }
    }
    Spacer(Modifier.width(8.dp))
}
