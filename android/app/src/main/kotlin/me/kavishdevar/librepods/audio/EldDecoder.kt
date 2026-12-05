package me.kavishdevar.librepods.audio

import android.media.MediaCodec
import android.media.MediaCodec.BufferInfo
import android.media.MediaCodecInfo
import android.media.MediaFormat
import java.nio.ByteBuffer

class EldDecoder: AutoCloseable {

    companion object {
        private val ASC = byteArrayOf(
            0xF8.toByte(),
            0xE6.toByte(),
            0x30,
            0x00
        )
    }

    private val codec = MediaCodec.createDecoderByType(
        MediaFormat.MIMETYPE_AUDIO_AAC
    )

    private val info = BufferInfo()

    /**
     * Real PCM format as produced by the AirPods AACP stream (64 kHz).
     */
    @Volatile
    var sampleRate: Int = 64_000
        private set

    @Volatile
    var channelCount: Int = 1
        private set

    private var loggedDisagreement = false

    private fun logIfCodecDisagreesWithExpectedFormat() {
        if (loggedDisagreement) return
        try {
            val outFormat = codec.outputFormat
            val reportedRate = if (outFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                outFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            } else null
            val reportedChannels = if (outFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                outFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            } else null

            if ((reportedRate != null && reportedRate != sampleRate) ||
                (reportedChannels != null && reportedChannels != channelCount)
            ) {
                loggedDisagreement = true
                android.util.Log.w(
                    "EldDecoder",
                    "codec.outputFormat reports rate=$reportedRate channels=$reportedChannels, " +
                        "using configured $sampleRate Hz / $channelCount ch"
                )
            }
        } catch (_: Exception) {
        }
    }

    init {
        val format = MediaFormat.createAudioFormat(
            MediaFormat.MIMETYPE_AUDIO_AAC,
            64_000,
            1
        )

        format.setInteger(
            MediaFormat.KEY_AAC_PROFILE,
            MediaCodecInfo.CodecProfileLevel.AACObjectELD
        )

        format.setByteBuffer(
            "csd-0",
            ByteBuffer.wrap(ASC)
        )

        codec.configure(format, null, null, 0)
        codec.start()
    }

    fun decode(
        accessUnit: ByteArray,
        onPcm: (ByteArray) -> Unit
    ) {
        val input = codec.dequeueInputBuffer(10_000)

        if (input >= 0) {
            codec.getInputBuffer(input)?.apply {
                clear()
                put(accessUnit)
            }

            codec.queueInputBuffer(
                input,
                0,
                accessUnit.size,
                0,
                0
            )
        }

        while (true) {
            val output = codec.dequeueOutputBuffer(info, 0)

            when {
                output >= 0 -> {
                    logIfCodecDisagreesWithExpectedFormat()

                    val buffer = codec.getOutputBuffer(output)!!

                    val pcm = ByteArray(info.size)

                    buffer.position(info.offset)
                    buffer.limit(info.offset + info.size)
                    buffer.get(pcm)

                    codec.releaseOutputBuffer(output, false)

                    onPcm(pcm)
                }

                output == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    logIfCodecDisagreesWithExpectedFormat()
                }

                output == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    break
                }

                else -> {
                    break
                }
            }
        }
    }

    override fun close() {
        codec.stop()
        codec.release()
    }
}
