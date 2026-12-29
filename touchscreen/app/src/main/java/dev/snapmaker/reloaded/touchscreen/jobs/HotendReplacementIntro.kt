package dev.snapmaker.reloaded.touchscreen.jobs

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.snapmaker.reloaded.touchscreen.R
import dev.snapmaker.reloaded.touchscreen.StockPrimaryButton

/** Read-only introduction; Start retains the owner's existing preparation action. */
@Composable
internal fun HotendReplacementIntro(enabled: Boolean, back: () -> Unit, start: () -> Unit,
    banner: @Composable () -> Unit) {
    Column(Modifier.fillMaxSize()) {
        Box(Modifier.fillMaxWidth().height(132.dp)) {
            IconButton(back, Modifier.align(Alignment.CenterStart).padding(start = 26.dp).size(68.dp)) {
                Icon(painterResource(R.drawable.stock_back), stringResource(R.string.stock_back), Modifier.size(68.dp))
            }
            Text(stringResource(R.string.hotend_title), Modifier.align(Alignment.Center),
                color = Color.White, fontSize = 34.sp, fontWeight = FontWeight.Bold)
        }
        Box(Modifier.fillMaxWidth().weight(1f)) {
            Row(Modifier.fillMaxWidth().padding(start = 48.dp, end = 48.dp, top = 64.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(66.dp)) {
                Image(painterResource(R.drawable.hotend_replacement_intro), null,
                    Modifier.size(578.dp, 434.dp).clip(RoundedCornerShape(18.dp)), contentScale = ContentScale.Fit)
                Text(stringResource(R.string.hotend_intro), Modifier.weight(1f), color = Color(0xFF6E6E6E),
                    fontSize = 24.sp, lineHeight = 32.sp)
            }
            banner()
            StockPrimaryButton(start, Modifier.align(Alignment.BottomEnd).padding(48.dp).size(230.dp, 92.dp), enabled) {
                Text(stringResource(R.string.stock_start), fontSize = 28.sp, fontWeight = FontWeight.Bold)
            }
        }
    }
}
