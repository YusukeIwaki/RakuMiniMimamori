package io.github.yusukeiwaki.rakuminimimamori.parent.call

import android.app.NotificationManager
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.os.Build
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log

internal class IncomingCallAlert(private val context: Context) {
    private val attributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
        .build()
    private var callId: String? = null
    private var ringtone: MediaPlayer? = null
    private var vibrator: Vibrator? = null

    fun start(id: String) {
        stop()
        callId = id
        if (!allowsCalls()) return
        runCatching {
            val type = RingtoneManager.TYPE_RINGTONE
            if (RingtoneManager.getActualDefaultRingtoneUri(context, type) != null) {
                // Use the ringtone audio path and let Android apply its routing and mute policy.
                ringtone = MediaPlayer.create(context, RingtoneManager.getDefaultUri(type), null,
                    attributes, AudioManager.AUDIO_SESSION_ID_GENERATE)
                ringtone?.apply {
                    isLooping = true
                    start()
                    Log.i(TAG, "Requested incoming-call ringtone playback")
                }
            }
        }.onFailure { Log.w(TAG, "Ringtone unavailable", it) }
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

    fun stop(expectedId: String? = null) {
        if (expectedId != null && expectedId != callId) return
        callId = null
        runCatching { ringtone?.release() }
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
