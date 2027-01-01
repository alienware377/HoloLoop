package com.alienware377.hololoop.kiosk

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.provider.Settings

/**
 * The phone's fast charging. Android has no way for an app to switch it, so this reads what it is
 * set to (Samsung phones only) and opens the page where it is switched.
 */
object Charging {
    private const val SAMSUNG_PAGE = "com.samsung.android.sm.ACTION_BATTERY_ADVANCED_MENU"
    private val KEYS = listOf("adaptive_fast_charging", "super_fast_charging")

    /** Whether wired fast charging is on, null when the phone does not say. */
    fun fast(context: Context): Boolean? {
        val set = KEYS.mapNotNull { k -> runCatching { Settings.System.getString(context.contentResolver, k) }.getOrNull()?.toIntOrNull() }
        return if (set.isEmpty()) null else set.any { it != 0 }
    }

    /** Opens the charging page, or the nearest one this phone has. False when none opened. */
    fun open(activity: Activity): Boolean =
        listOf(SAMSUNG_PAGE, Intent.ACTION_POWER_USAGE_SUMMARY, Settings.ACTION_SETTINGS)
            .any { runCatching { activity.startActivity(Intent(it)) }.isSuccess }
}
