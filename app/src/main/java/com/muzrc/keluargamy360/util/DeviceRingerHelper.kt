package com.muzrc.keluargamy360.util

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.Ringtone
import android.media.RingtoneManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

object DeviceRingerHelper {

    private const val RING_DURATION_MS = 15_000L
    private const val WAKE_LOCK_TIMEOUT_MS = 17_000L
    private const val DEDUP_WINDOW_MS = 3_000L
    private const val WAKE_LOCK_TAG = "KeluargaMY360:EmergencyRinger"

    private val lock = Any()
    private val ringerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private var appContext: Context? = null
    private var activeRingtone: Ringtone? = null
    private var activeVibrator: Vibrator? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var audioFocusRequest: AudioFocusRequest? = null
    private var autoStopJob: Job? = null

    private var isRinging: Boolean = false
    private var ringSessionId: Long = 0L
    private var lastRingStartedElapsedMs: Long = 0L
    private var originalAlarmVolume: Int? = null
    private var didModifyAlarmVolume: Boolean = false

    fun ringLoudlyFor15Seconds(context: Context) {
        val safeAppContext = context.applicationContext ?: context
        synchronized(lock) {
            val nowElapsed = SystemClock.elapsedRealtime()
            appContext = safeAppContext

            // Tapis panggilan berganda serentak (cth: FCM + pendengar Firestore MapViewModel)
            if (isRinging && (nowElapsed - lastRingStartedElapsedMs) < DEDUP_WINDOW_MS) {
                return
            }

            // Jika deringan sudah aktif, lanjutkan tempoh tanpa mengganggu volum asal atau AudioFocus
            if (isRinging) {
                lastRingStartedElapsedMs = nowElapsed
                val extendedSession = ++ringSessionId
                acquireOrExtendWakeLockLocked(safeAppContext)
                ensureRingtonePlayingLocked(safeAppContext)
                ensureVibrationRunningLocked(safeAppContext)
                scheduleAutoStopLocked(extendedSession)
                return
            }

            stopRingingLocked(resetDedup = false)

            val newSession = ++ringSessionId
            lastRingStartedElapsedMs = nowElapsed
            isRinging = true

            acquireOrExtendWakeLockLocked(safeAppContext)

            val audioManager = safeAppContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            val alarmAttrs = buildAlarmAudioAttributes()

            if (audioManager != null) {
                requestAlarmAudioFocusLocked(audioManager, alarmAttrs)
                boostAlarmVolumeIfAllowedLocked(audioManager)
            }

            val soundStarted = startRingtoneLocked(safeAppContext, alarmAttrs)
            val vibrationStarted = startVibrationLocked(safeAppContext, alarmAttrs)

            // Jika kedua-dua bunyi dan getaran gagal, bersihkan terus agar WakeLock/volum tidak tergantung
            if (!soundStarted && !vibrationStarted) {
                stopRingingLocked(resetDedup = true)
                return
            }

            scheduleAutoStopLocked(newSession)
        }
    }

    fun stopRinging() {
        synchronized(lock) {
            stopRingingLocked(resetDedup = true)
        }
    }

    private fun stopRingingLocked(resetDedup: Boolean) {
        ringSessionId++
        isRinging = false
        if (resetDedup) {
            lastRingStartedElapsedMs = 0L
        }

        autoStopJob?.cancel()
        autoStopJob = null

        runCatching { activeRingtone?.stop() }
        activeRingtone = null

        runCatching { activeVibrator?.cancel() }
        activeVibrator = null

        val ctx = appContext
        val audioManager = ctx?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

        if (audioManager != null) {
            if (didModifyAlarmVolume) {
                val restoreVol = originalAlarmVolume
                if (restoreVol != null && !audioManager.isVolumeFixed) {
                    runCatching {
                        val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_ALARM)
                        audioManager.setStreamVolume(
                            AudioManager.STREAM_ALARM,
                            restoreVol.coerceIn(0, maxVol),
                            0
                        )
                    }
                }
            }

            audioFocusRequest?.let { req ->
                runCatching { audioManager.abandonAudioFocusRequest(req) }
            }
        }
        originalAlarmVolume = null
        didModifyAlarmVolume = false
        audioFocusRequest = null

        wakeLock?.let { wl ->
            runCatching {
                if (wl.isHeld) wl.release()
            }
        }
        wakeLock = null
    }

    private fun scheduleAutoStopLocked(expectedSessionId: Long) {
        autoStopJob?.cancel()
        autoStopJob = ringerScope.launch {
            delay(RING_DURATION_MS)
            synchronized(lock) {
                if (ringSessionId == expectedSessionId && isRinging) {
                    stopRingingLocked(resetDedup = true)
                }
            }
        }
    }

    private fun buildAlarmAudioAttributes(): AudioAttributes {
        return AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ALARM)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
    }

    private fun acquireOrExtendWakeLockLocked(ctx: Context) {
        runCatching {
            val pm = ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            val wl = wakeLock ?: pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG).apply {
                setReferenceCounted(false)
                wakeLock = this
            }
            wl.acquire(WAKE_LOCK_TIMEOUT_MS)
        }
    }

    private fun requestAlarmAudioFocusLocked(audioManager: AudioManager, attrs: AudioAttributes) {
        runCatching {
            val focusReq = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                .setAudioAttributes(attrs)
                .setAcceptsDelayedFocusGain(false)
                .setWillPauseWhenDucked(false)
                .build()
            audioManager.requestAudioFocus(focusReq)
            audioFocusRequest = focusReq
        }
    }

    private fun boostAlarmVolumeIfAllowedLocked(audioManager: AudioManager) {
        // Asingkan try/catch supaya sekatan DND (SecurityException) tidak mematikan bunyi & getaran
        runCatching {
            if (audioManager.isVolumeFixed) return
            val currentVol = audioManager.getStreamVolume(AudioManager.STREAM_ALARM)
            val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_ALARM)
            if (maxVol > 0 && currentVol < maxVol) {
                audioManager.setStreamVolume(AudioManager.STREAM_ALARM, maxVol, 0)
                originalAlarmVolume = currentVol
                didModifyAlarmVolume = true
            }
        }
    }

    private fun resolveAlarmUri(): android.net.Uri? {
        return RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
    }

    private fun startRingtoneLocked(ctx: Context, attrs: AudioAttributes): Boolean {
        return try {
            val alarmUri = resolveAlarmUri() ?: return false
            val ringtone = RingtoneManager.getRingtone(ctx, alarmUri) ?: return false
            // Susun audioAttributes -> isLooping -> play() supaya gelung dihormati OEM (ColorOS/MIUI)
            ringtone.audioAttributes = attrs
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                ringtone.isLooping = true
            }
            ringtone.play()
            activeRingtone = ringtone
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun ensureRingtonePlayingLocked(ctx: Context) {
        val current = activeRingtone
        if (current != null) {
            val playing = runCatching { current.isPlaying }.getOrDefault(false)
            if (!playing) {
                runCatching { current.play() }
            }
        } else {
            startRingtoneLocked(ctx, buildAlarmAudioAttributes())
        }
    }

    private fun resolveVibrator(ctx: Context): Vibrator? {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (ctx.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                ctx.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun startVibrationLocked(ctx: Context, attrs: AudioAttributes): Boolean {
        return try {
            val vibrator = resolveVibrator(ctx) ?: return false
            if (!vibrator.hasVibrator()) return false
            val effect = VibrationEffect.createWaveform(longArrayOf(0, 600, 300, 600), 0)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val vibAttrs = VibrationAttributes.Builder()
                    .setUsage(VibrationAttributes.USAGE_ALARM)
                    .build()
                vibrator.vibrate(effect, vibAttrs)
            } else {
                @Suppress("DEPRECATION")
                vibrator.vibrate(effect, attrs)
            }
            activeVibrator = vibrator
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun ensureVibrationRunningLocked(ctx: Context) {
        if (activeVibrator == null) {
            startVibrationLocked(ctx, buildAlarmAudioAttributes())
        }
    }
}
