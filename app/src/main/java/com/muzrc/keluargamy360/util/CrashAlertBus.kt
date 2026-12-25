package com.muzrc.keluargamy360.util

import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

object CrashAlertBus {

    private const val DISMISS_COOLDOWN_MS = 15_000L
    private const val AUTO_EXPIRE_MS = 90_000L

    private val lock = Any()
    private val busScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val _crashDetected = MutableStateFlow(false)
    val crashDetected: StateFlow<Boolean> = _crashDetected.asStateFlow()

    private var activeEventId: Long = 0L
    private var lastDismissedElapsedMs: Long = 0L
    private var autoExpireJob: Job? = null

    fun triggerCrashCountdown() {
        synchronized(lock) {
            // Abaikan gegaran susulan jika kiraan detik sudah aktif
            if (_crashDetected.value) return

            val nowElapsed = SystemClock.elapsedRealtime()
            if (lastDismissedElapsedMs > 0L && (nowElapsed - lastDismissedElapsedMs) < DISMISS_COOLDOWN_MS) {
                return
            }

            val eventId = ++activeEventId
            _crashDetected.value = true

            autoExpireJob?.cancel()
            autoExpireJob = busScope.launch {
                delay(AUTO_EXPIRE_MS)
                synchronized(lock) {
                    if (activeEventId == eventId && _crashDetected.value) {
                        _crashDetected.value = false
                    }
                }
            }
        }
    }

    fun dismissCrashCountdown() {
        synchronized(lock) {
            activeEventId++
            autoExpireJob?.cancel()
            autoExpireJob = null
            lastDismissedElapsedMs = SystemClock.elapsedRealtime()
            _crashDetected.value = false
        }
    }
}
