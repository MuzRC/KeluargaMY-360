package com.muzrc.keluargamy360.util

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build

object BatteryHelper {

    data class BatteryStatus(
        val level: Int,
        val isCharging: Boolean
    )

    fun getBatteryStatus(context: Context): BatteryStatus {
        val appContext = context.applicationContext
        val intent = runCatching {
            appContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull()

        val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val plugged = intent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0

        val bm = runCatching {
            appContext.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        }.getOrNull()

        val rawPct = if (level >= 0 && scale > 0) {
            (level * 100) / scale
        } else {
            val propCap = runCatching {
                bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
            }.getOrNull()
            if (propCap != null && propCap in 0..100) propCap else 100
        }
        val pct = rawPct.coerceIn(0, 100)

        val charging = if (intent != null) {
            status == BatteryManager.BATTERY_STATUS_CHARGING ||
                (status == BatteryManager.BATTERY_STATUS_FULL && plugged != 0)
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && bm != null) {
            runCatching { bm.isCharging }.getOrDefault(false)
        } else {
            false
        }

        return BatteryStatus(level = pct, isCharging = charging)
    }
}
