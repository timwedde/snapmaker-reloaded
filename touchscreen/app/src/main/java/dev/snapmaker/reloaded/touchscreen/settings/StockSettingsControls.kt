package dev.snapmaker.reloaded.touchscreen.settings

import dev.snapmaker.reloaded.touchscreen.stockSwitch
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.background
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.snapmaker.reloaded.touchscreen.StockBlueGradient

private val SwitchInactiveBrush = Brush.horizontalGradient(listOf(Color(0xFF6E6E6E), Color(0xFF6E6E6E)))

/** Dimensions follow the A400 settings layouts and A400SwitchCompat's 114dp track. */
@Composable
fun StockSettingsSwitch(label: String, checked: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    Box(Modifier.size(114.dp, 68.dp)
        .semantics { contentDescription = label }
        .toggleable(checked, enabled = enabled, role = Role.Switch, onValueChange = stockSwitch(onChange))
        .background(if (checked) StockBlueGradient else SwitchInactiveBrush, CircleShape)) {
        Box(Modifier.align(if (checked) Alignment.CenterEnd else Alignment.CenterStart)
            .padding(horizontal = 5.dp).size(58.dp).background(Color(0xFFE0E0E0), CircleShape))
    }
}

@Composable
fun StockSettingsHeader(title: String, startPadding: Dp = 48.dp, dividerBelow: Boolean = false, action: (@Composable () -> Unit)? = null) {
    Box(Modifier.fillMaxWidth().height(130.dp)) {
        Row(Modifier.fillMaxSize().padding(start = startPadding, end = 16.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text(title, Modifier.weight(1f), autoSize = TextAutoSize.StepBased(26.sp, 40.sp),
                maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Bold, color = Color.White)
            action?.invoke()
        }
        if (!dividerBelow) Box(Modifier.align(Alignment.BottomStart)) { StockSettingsDivider() }
    }
    if (dividerBelow) StockSettingsDivider()
}

@Composable
fun StockSettingsDivider(startPadding: Dp = 0.dp) {
    Column(Modifier.fillMaxWidth().padding(start = startPadding)) {
        // A400 LineDropShadow resolves to four distinct scan lines at mdpi.
        Box(Modifier.fillMaxWidth().height(1.dp).background(Color(0xFF0A0A0A)))
        Box(Modifier.fillMaxWidth().height(1.dp).background(Color(0xFF191919)))
        Box(Modifier.fillMaxWidth().height(1.dp).background(Color(0x11FFFFFF)))
        Box(Modifier.fillMaxWidth().height(1.dp).background(Color(0x02FFFFFF)))
    }
}

@Composable
internal fun Modifier.settingsScroll(thumbWidth: Int): Modifier {
    val scroll = rememberScrollState()
    return drawWithContent {
        drawContent()
        if (scroll.maxValue > 0) {
            val width = thumbWidth.dp.toPx()
            val scale = size.height / (size.height + scroll.maxValue)
            drawRoundRect(Color(0xFF6E6E6E), Offset(size.width - width, scroll.value * scale),
                Size(width, size.height * scale), CornerRadius(width / 2))
        }
    }.verticalScroll(scroll)
}
