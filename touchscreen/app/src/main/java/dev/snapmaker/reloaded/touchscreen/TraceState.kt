package dev.snapmaker.reloaded.touchscreen

import androidx.compose.runtime.Immutable
import java.nio.file.Path

@Immutable
data class TraceState(val enabled: Boolean = false, val file: Path? = null, val exporting: Boolean = false, val message: String? = null)
