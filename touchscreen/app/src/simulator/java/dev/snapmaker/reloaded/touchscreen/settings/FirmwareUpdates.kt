package dev.snapmaker.reloaded.touchscreen.settings

import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import dev.snapmaker.reloaded.protocol.ProductInfo
import dev.snapmaker.reloaded.touchscreen.R
import java.io.File
import java.nio.file.Path
import dev.snapmaker.reloaded.firmware.FirmwareBundle
import dev.snapmaker.reloaded.firmware.FirmwareFiles

@Composable
internal fun FirmwareUpdates(product: ProductInfo?, version: String, details: () -> Unit) {
    Text(stringResource(R.string.fw_status))
    TextButton(onClick = details) { Text(stringResource(R.string.fw_details)) }
}

@Composable
internal fun rememberReleaseImport(): ((File) -> Unit)? = null

@Composable
internal fun StockControllerRecovery(files: FirmwareFiles, path: Path, bundle: FirmwareBundle,
    product: ProductInfo?, close: () -> Unit) = Unit
