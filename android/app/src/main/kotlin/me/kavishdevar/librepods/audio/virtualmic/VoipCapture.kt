package me.kavishdevar.librepods.audio.virtualmic

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaRecorder
import android.os.Build
import android.telephony.TelephonyManager

internal object VoipCapture {
    const val CENTRAL = "virtual_mic_central_voip"

    private fun mediaCallActive(context: Context): Boolean {
        if (android.os.Process.myUid() != 1002) return VoipRingProvider.mediaCallActive()
        return context.contentResolver.call(VoipRingProvider.URI, VoipRingProvider.READ_MEDIA_CALL, null, null)
            ?.getBoolean("active") == true
    }

    // A communication mode alone also covers ringing and some Telecom calls.
    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    fun allowed(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < 31) return false
        return try {
            val audio = context.getSystemService(AudioManager::class.java) ?: return false
            val phone = context.getSystemService(TelephonyManager::class.java) ?: return false
            val mode = audio.mode
            (mode == AudioManager.MODE_IN_COMMUNICATION || mode == AudioManager.MODE_NORMAL) &&
                !audio.isMicrophoneMute &&
                !audio.isBluetoothScoOn &&
                audio.communicationDevice?.type != AudioDeviceInfo.TYPE_BLUETOOTH_SCO &&
                phone.callState == TelephonyManager.CALL_STATE_IDLE &&
                audio.activeRecordingConfigurations.any {
                    it.clientAudioSource == MediaRecorder.AudioSource.VOICE_COMMUNICATION &&
                        !it.isClientSilenced
                } && (mode == AudioManager.MODE_IN_COMMUNICATION || mediaCallActive(context))
        } catch (_: RuntimeException) {
            false
        }
    }
}
