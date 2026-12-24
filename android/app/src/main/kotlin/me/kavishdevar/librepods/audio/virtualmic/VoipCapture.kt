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

    // A communication mode alone also covers ringing and some Telecom calls.
    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    fun allowed(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < 31) return false
        return try {
            val audio = context.getSystemService(AudioManager::class.java) ?: return false
            val phone = context.getSystemService(TelephonyManager::class.java) ?: return false
            audio.mode == AudioManager.MODE_IN_COMMUNICATION &&
                !audio.isMicrophoneMute &&
                !audio.isBluetoothScoOn &&
                audio.communicationDevice?.type != AudioDeviceInfo.TYPE_BLUETOOTH_SCO &&
                phone.callState == TelephonyManager.CALL_STATE_IDLE &&
                audio.activeRecordingConfigurations.any {
                    it.clientAudioSource == MediaRecorder.AudioSource.VOICE_COMMUNICATION &&
                        !it.isClientSilenced
                }
        } catch (_: RuntimeException) {
            false
        }
    }
}
