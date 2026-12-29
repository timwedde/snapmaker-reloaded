package dev.snapmaker.reloaded.touchscreen.settings

import android.annotation.SuppressLint
import android.content.Context

/** Display name used by this app and its Luban advertisement; never the hardware serial. */
object MachineName {
    fun read(context: Context): String = preferences(context).getString("name", "Snapmaker Artisan")!!

    fun valid(value: String): Boolean = value.none { it.isISOControl() || it in "@|" }

    @SuppressLint("UseKtx") // Caller displays failed persistence; KTX edit returns no result.
    internal fun save(context: Context, value: String): Boolean {
        val truncated = value.take(32) // A400SettingsAboutMachineFragment uses32 UTF-16 units.
        require(valid(truncated)) { "Machine name contains discovery separators or control characters" }
        return preferences(context).edit().putString("name", truncated).commit()
    }

    private fun preferences(context: Context) = context.getSharedPreferences("machine-name", Context.MODE_PRIVATE)
}
