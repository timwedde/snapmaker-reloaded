package dev.snapmaker.reloaded.touchscreen

import androidx.compose.runtime.staticCompositionLocalOf

/** Physical builds have one app-level connection; simulator fixture screens own their test peers. */
val LocalManagedConnection = staticCompositionLocalOf { false }
