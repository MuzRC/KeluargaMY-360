package com.muzrc.keluargamy360.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.google.android.gms.location.ActivityTransitionEvent
import com.google.android.gms.location.ActivityTransitionResult

/**
 * Penerima eksplisit untuk Android Activity Recognition API.
 * Menggunakan kelas penerima berdaftar dalam AndroidManifest supaya PendingIntent
 * dengan FLAG_MUTABLE sah sepenuhnya pada Android 14 dan 15 (targetSdk 35).
 */
class ActivityTransitionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent == null) return
        val hasResult = runCatching { ActivityTransitionResult.hasResult(intent) }.getOrDefault(false)
        if (!hasResult) return
        val result = runCatching { ActivityTransitionResult.extractResult(intent) }.getOrNull() ?: return
        val events = result.transitionEvents
        if (events.isEmpty()) return
        runCatching { onTransitionEvents?.invoke(events) }
    }

    companion object {
        @Volatile
        var onTransitionEvents: ((List<ActivityTransitionEvent>) -> Unit)? = null
    }
}
