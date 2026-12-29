package dev.snapmaker.reloaded.touchscreen

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import dev.snapmaker.reloaded.touchscreen.settings.settingsScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.snapmaker.reloaded.touchscreen.settings.StockSettingsHeader

/** Stock settings content from fragment_a400_settings_module_assist.xml. */
@Composable
fun ModuleAssistantContent(moduleNames: List<String>, hotendEnabled: Boolean, openHotend: () -> Unit,
    canReplaceHotend: Boolean = true, replaceModule: (() -> Unit)? = null, guide: (() -> Unit)? = null) {
    Column(Modifier.fillMaxSize()) {
        StockSettingsHeader(stringResource(R.string.stock_module_assistant)) {
            if (guide != null) StockSecondaryButton(guide) { Text(stringResource(R.string.home_guide)) }
        }
        Row(Modifier.weight(1f).padding(start = 48.dp, top = 32.dp, bottom = 48.dp),
            horizontalArrangement = Arrangement.spacedBy(21.dp)) {
            Column(Modifier.width(532.dp).fillMaxHeight().background(Color(0xFF090909), RoundedCornerShape(24.dp))
                .settingsScroll(4).padding(horizontal = 38.dp, vertical = 48.dp)) {
                Text(stringResource(R.string.stock_module_connected), color = Color(0xFF737373), fontSize = 24.sp)
                Spacer(Modifier.height(38.dp))
                moduleNames.forEach { name ->
                    Row(Modifier.fillMaxWidth().padding(bottom = 15.dp), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Surface(Modifier.size(12.dp), shape = CircleShape, color = Color.Transparent,
                            border = BorderStroke(4.dp, Color(0xFF62C864))) {}
                        Text(name, color = Color.White, fontSize = 24.sp)
                    }
                }
            }
            Column(verticalArrangement = Arrangement.spacedBy(24.dp)) {
                ModuleActionCard(R.drawable.stock_module_replace, stringResource(R.string.stock_module_replace),
                    enabled = replaceModule != null, onClick = { replaceModule?.invoke() })
                if (canReplaceHotend) ModuleActionCard(R.drawable.stock_module_hotend, stringResource(R.string.hotend_title),
                    enabled = hotendEnabled, onClick = openHotend)
            }
        }
    }
}

@Composable
private fun ModuleActionCard(icon: Int, label: String, enabled: Boolean, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    Box(Modifier.size(281.dp, 180.dp).clickable(interactionSource = interaction, indication = null,
        enabled = enabled, role = Role.Button, onClick = onClick)) {
        Image(painterResource(if (pressed) R.drawable.stock_module_card_pressed else R.drawable.stock_module_card),
            null, Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds)
        Row(Modifier.fillMaxSize().padding(horizontal = 30.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(24.dp)) {
            Image(painterResource(icon), null, Modifier.size(68.dp))
            Text(label, color = Color(0xFFC9C9C9), fontSize = 24.sp, lineHeight = 28.sp)
        }
    }
}


private val MODULE_DISPLAY_ORDER = listOf(0 to 0, 13 to 0, 2 to 0, 23 to 0, 14 to 0, 19 to 0, 20 to 0,
    1 to 0, 15 to 0, 515 to 0, 16 to 0, 5 to 0, 7 to 0, 6 to 0, 17 to 0, 24 to 0,
    516 to 0, 516 to 1, 516 to 4, 516 to 2, 516 to 5, 517 to 0)

@Composable
fun connectedModuleNames(modules: List<dev.snapmaker.reloaded.protocol.ModuleInfo>): List<String> {
    return MODULE_DISPLAY_ORDER.filter { (id, index) -> modules.any { it.deviceId == id && it.subIndex == index && it.status == 2 } }.map { (id, index) ->
        when (id) {
            13 -> stringResource(R.string.stock_module_dual)
            17 -> stringResource(R.string.dryer_title)
            515 -> stringResource(R.string.maintenance_bed_tab)
            16, 5 -> stringResource(R.string.enclosure_status)
            517 -> stringResource(R.string.emergency_title)
            516 -> stringResource(when (index) {
                0 -> R.string.stock_module_axis_x
                1 -> R.string.stock_module_axis_y1
                4 -> R.string.stock_module_axis_y2
                2 -> R.string.stock_module_axis_z1
                else -> R.string.stock_module_axis_z2
            })
            else -> moduleName(id)
        }
    }
}
