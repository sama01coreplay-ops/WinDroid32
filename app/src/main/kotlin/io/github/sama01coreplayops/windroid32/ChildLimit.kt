package io.github.sama01coreplayops.windroid32

import android.content.Context
import android.os.Build
import android.provider.Settings

/**
 * Since version 12 Android ends child processes beyond 32, those of all apps together, and every process of Windows is
 * one. An app cannot change that; the user can, by a switch in the developer options, or from a computer where Android
 * has no such switch. The way iDroid goes: the user is shown how before Windows starts, and it starts once it is done.
 */
class ChildLimit(private val context: Context) {
    private val prefs = context.getSharedPreferences("limit", Context.MODE_PRIVATE)

    /** Android 12 has no switch, and what a computer sets there an app cannot read: the user says that it is done. */
    val computerOnly = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU
    var told: Boolean
        get() = computerOnly && prefs.getBoolean(TOLD, false)
        set(yes) = prefs.edit().putBoolean(TOLD, yes).apply()

    /** As Android reads it: what adb has set, or else what the switch has written; without either there is a limit. */
    fun lifted(): Boolean {
        val value = runCatching { Settings.Global.getString(context.contentResolver, FLAG) }.getOrNull()?.ifEmpty { null }
            ?: runCatching { ProcessBuilder("getprop", "persist.sys.fflag.override.$FLAG").start().inputStream.bufferedReader().readText().trim() }.getOrDefault("")
        return value.isNotEmpty() && !value.toBoolean() || told
    }

    /** Whether the developer options are to be seen. False may also mean that Android does not say. */
    fun developer(): Boolean = runCatching { Settings.Global.getInt(context.contentResolver, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) != 0 }.getOrDefault(false)

    companion object {
        private const val FLAG = "settings_enable_monitor_phantom_procs"
        private const val TOLD = "told"

        /** For a computer. The first two are for Android 12; from 13 on the last one is enough. */
        val COMMANDS = listOf(
            "adb shell device_config set_sync_disabled_for_tests persistent",
            "adb shell device_config put activity_manager max_phantom_processes 2147483647",
            "adb shell settings put global $FLAG false",
        ).joinToString("\n")
    }
}
