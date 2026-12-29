package dev.snapmaker.reloaded.touchscreen.settings

import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import dev.snapmaker.reloaded.protocol.ProductInfo
import dev.snapmaker.reloaded.touchscreen.R
import java.io.File

@Composable
internal fun FirmwareUpdates(product: ProductInfo?, version: String, details: () -> Unit) {
    Text(stringResource(R.string.fw_status))
    TextButton(onClick = details) { Text(stringResource(R.string.fw_details)) }
}

@Composable
internal fun rememberReleaseImport(): ((File) -> Unit)? = null
