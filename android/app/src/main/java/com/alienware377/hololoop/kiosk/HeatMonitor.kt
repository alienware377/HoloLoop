package com.alienware377.hololoop.kiosk

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log

/**
 * Reads how warm the phone is, without polling: the battery temperature comes with the battery
 * broadcast (no permission needed) and the thermal status from the system's listener. Every change
 * goes to [onReading] on the main thread with the battery temperature in tenths of a degree and the
 * thermal status (null where the phone has none).
 */
class HeatMonitor(private val context: Context, private val onReading: (now: Long, tempC10: Int?, status: Int?) -> Unit) {
    private val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager
    private var tempC10: Int? = null
    private var status: Int? = null
    private var started = false

    private val battery = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) { take(i); push() }
    }
    private val thermal = if (Build.VERSION.SDK_INT >= 29) PowerManager.OnThermalStatusChangedListener { s -> status = s; push() } else null

    private fun take(i: Intent?) {
        val t = i?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE) ?: Int.MIN_VALUE
        // 0 is what a phone without a sensor reports
        tempC10 = t.takeIf { it != Int.MIN_VALUE && it in 1..900 }
    }

    private fun push() = onReading(SystemClock.elapsedRealtime(), tempC10, status)

    fun start() {
        if (started) return
        started = true
        take(context.registerReceiver(battery, IntentFilter(Intent.ACTION_BATTERY_CHANGED)))
        if (Build.VERSION.SDK_INT >= 29) {
            status = power.currentThermalStatus
            thermal?.let { power.addThermalStatusListener(context.mainExecutor, it) }
        }
        push()
    }

    fun stop() {
        if (!started) return
        started = false
        runCatching { context.unregisterReceiver(battery) }
        if (Build.VERSION.SDK_INT >= 29) thermal?.let { runCatching { power.removeThermalStatusListener(it) } }
    }

    /** Reads the sticky battery value again and passes it on (for a steady beat when nothing has changed). */
    fun poll() {
        take(context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)))
        push()
    }

    /** What Android thinks the phone will do in 30 s, 0 to 1 and over (1 = throttling hard); only for the log. */
    fun headroom(): Float? {
        if (Build.VERSION.SDK_INT < 30) return null
        return runCatching { power.getThermalHeadroom(30).takeIf { !it.isNaN() } }.onFailure { Log.w("HoloLoop", "thermal headroom", it) }.getOrNull()
    }
}
