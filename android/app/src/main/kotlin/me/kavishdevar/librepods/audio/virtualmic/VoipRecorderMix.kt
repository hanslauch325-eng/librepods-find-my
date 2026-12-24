package me.kavishdevar.librepods.audio.virtualmic

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaRecorder

/** Hidden system APIs are resolved only inside the privileged Bluetooth process. */
@SuppressLint("PrivateApi", "DiscouragedPrivateApi")
internal object VoipRecorderMix {
    fun withTrack(context: Context, feed: (AudioTrack) -> Unit) {
        val audio = checkNotNull(context.getSystemService(AudioManager::class.java))
        val int = Integer.TYPE
        fun policyType(name: String) = Class.forName("android.media.audiopolicy.$name")
        val rule = policyType("AudioMixingRule")
        val mix = policyType("AudioMix")
        val policy = policyType("AudioPolicy")
        val attributes = AudioAttributes.Builder()
        attributes.javaClass.getMethod("setInternalCapturePreset", int)
            .invoke(attributes, MediaRecorder.AudioSource.VOICE_COMMUNICATION)
        val rules = policyType("AudioMixingRule\$Builder").getConstructor().newInstance()
        rules.javaClass.getMethod("addRule", AudioAttributes::class.java, int)
            .invoke(rules, attributes.build(), rule.getField("RULE_MATCH_ATTRIBUTE_CAPTURE_PRESET").getInt(null))
        val format = AudioFormat.Builder().setSampleRate(48000)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build()
        val builder = policyType("AudioMix\$Builder").getConstructor(rule)
            .newInstance(rules.javaClass.getMethod("build").invoke(rules))
        builder.javaClass.getMethod("setFormat", AudioFormat::class.java).invoke(builder, format)
        builder.javaClass.getMethod("setRouteFlags", int)
            .invoke(builder, mix.getField("ROUTE_FLAG_LOOP_BACK").getInt(null))
        val recorderMix = builder.javaClass.getMethod("build").invoke(builder)
        val config = policyType("AudioPolicy\$Builder").getConstructor(Context::class.java).newInstance(context)
        config.javaClass.getMethod("addMix", mix).invoke(config, recorderMix)
        val instance = config.javaClass.getMethod("build").invoke(config)
        val unregister = AudioManager::class.java.getMethod("unregisterAudioPolicy", policy)
        val create = policy.getMethod("createAudioTrackSource", mix)
        if (!VoipCapture.allowed(context)) return
        val status = AudioManager::class.java.getMethod("registerAudioPolicy", policy).invoke(audio, instance)
        check(status == 0) { "AudioPolicy registration failed ($status)" }
        try {
            val track = checkNotNull(create.invoke(instance, recorderMix) as? AudioTrack)
            try {
                check(track.state == AudioTrack.STATE_INITIALIZED)
                feed(track)
            } finally {
                track.release()
            }
        } finally {
            unregister.invoke(audio, instance)
        }
    }
}
