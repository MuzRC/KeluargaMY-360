package com.muzrc.keluargamy360.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationManagerCompat
import com.muzrc.keluargamy360.util.DeviceRingerHelper

class StopRingingReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != ACTION_STOP_RINGING) return

        DeviceRingerHelper.stopRinging()

        val notificationId = intent.getIntExtra(EXTRA_NOTIFICATION_ID, INVALID_NOTIFICATION_ID)
        if (notificationId != INVALID_NOTIFICATION_ID) {
            runCatching {
                NotificationManagerCompat.from(context.applicationContext).cancel(notificationId)
            }
        }
    }

    companion object {
        const val ACTION_STOP_RINGING = "com.muzrc.keluargamy360.ACTION_STOP_RINGING"
        const val EXTRA_NOTIFICATION_ID = "extra_notification_id"
        private const val INVALID_NOTIFICATION_ID = -1
    }
}
