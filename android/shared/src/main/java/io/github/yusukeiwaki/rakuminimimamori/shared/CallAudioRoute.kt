package io.github.yusukeiwaki.rakuminimimamori.shared

import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build

object CallAudioRoute {
    @Suppress("DEPRECATION")
    fun isSpeaker(audio: AudioManager): Boolean =
        if (Build.VERSION.SDK_INT >= 31) audio.communicationDevice?.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
        else audio.isSpeakerphoneOn

    @Suppress("DEPRECATION")
    fun setSpeaker(audio: AudioManager, enabled: Boolean) {
        if (Build.VERSION.SDK_INT < 31) {
            audio.isSpeakerphoneOn = enabled
            return
        }
        val type = if (enabled) AudioDeviceInfo.TYPE_BUILTIN_SPEAKER else AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
        val target = audio.availableCommunicationDevices.firstOrNull { it.type == type }
        if (target != null) audio.setCommunicationDevice(target)
        else if (!enabled) audio.clearCommunicationDevice()
    }

    @Suppress("DEPRECATION")
    fun clear(audio: AudioManager) {
        if (Build.VERSION.SDK_INT >= 31) audio.clearCommunicationDevice() else audio.isSpeakerphoneOn = false
    }
}
