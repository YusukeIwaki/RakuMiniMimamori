package io.github.yusukeiwaki.rakuminimimamori.parent.call

import android.app.NotificationManager
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.Ringtone
import android.media.RingtoneManager
import android.os.Build
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.util.Log

internal class IncomingCallAlert(private val context: Context) {
    private val attributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
        .build()
    private var callId: String? = null
    private var ringtone: Ringtone? = null
    private var vibrator: Vibrator? = null

    fun start(id: String) {
        stop()
        callId = id
        val audio = context.getSystemService(AudioManager::class.java) ?: return
        if (!allowsCalls()) return
        val mode = audio.ringerMode
        val settings = context.contentResolver
        val vibrateInNormal = Settings.System.getInt(settings, "vibrate_when_ringing", 0) != 0 ||
            Settings.System.getInt(settings, "ring_vibration_intensity", -1) > 0
        if (mode == AudioManager.RINGER_MODE_NORMAL && audio.getStreamVolume(AudioManager.STREAM_RING) > 0) {
            runCatching {
                val uri = RingtoneManager.getActualDefaultRingtoneUri(context, RingtoneManager.TYPE_RINGTONE)
                ringtone = uri?.let { RingtoneManager.getRingtone(context, it) }
                ringtone?.apply {
                    audioAttributes = attributes
                    isLooping = true
                    play()
                }
                if (ringtone != null) Log.i(TAG, "Using the configured phone ringtone")
            }.onFailure { Log.w(TAG, "Ringtone unavailable", it) }
        }
        if (mode == AudioManager.RINGER_MODE_VIBRATE || (mode == AudioManager.RINGER_MODE_NORMAL && vibrateInNormal)) {
            runCatching {
                vibrator = if (Build.VERSION.SDK_INT >= 31) {
                    context.getSystemService(VibratorManager::class.java)?.defaultVibrator
                } else {
                    @Suppress("DEPRECATION")
                    context.getSystemService(Vibrator::class.java)
                }
                val pattern = VibrationEffect.createWaveform(longArrayOf(0, 400, 850, 250, 850), 0)
                if (Build.VERSION.SDK_INT >= 33) {
                    vibrator?.vibrate(pattern, VibrationAttributes.createForUsage(VibrationAttributes.USAGE_RINGTONE))
                } else {
                    @Suppress("DEPRECATION")
                    vibrator?.vibrate(pattern, attributes)
                }
                Log.i(TAG, "Requested incoming-call vibration")
            }.onFailure { Log.w(TAG, "Call vibration unavailable", it) }
        }
    }

    fun stop(expectedId: String? = null) {
        if (expectedId != null && expectedId != callId) return
        callId = null
        runCatching { ringtone?.stop() }
        runCatching { vibrator?.cancel() }
        ringtone = null
        vibrator = null
    }

    private fun allowsCalls(): Boolean {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return true
        return when (manager.currentInterruptionFilter) {
            NotificationManager.INTERRUPTION_FILTER_NONE, NotificationManager.INTERRUPTION_FILTER_ALARMS -> false
            NotificationManager.INTERRUPTION_FILTER_PRIORITY -> runCatching {
                val policy = manager.notificationPolicy
                policy.priorityCategories and NotificationManager.Policy.PRIORITY_CATEGORY_CALLS != 0 &&
                    policy.priorityCallSenders == NotificationManager.Policy.PRIORITY_SENDERS_ANY
            }.getOrDefault(false)
            else -> true
        }
    }

    private companion object { const val TAG = "MimamoriRinging" }
}
