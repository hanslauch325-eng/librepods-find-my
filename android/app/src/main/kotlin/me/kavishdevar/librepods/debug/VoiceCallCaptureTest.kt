package me.kavishdevar.librepods.debug

import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import me.kavishdevar.librepods.core.privileged.PrivilegedShell
import kotlin.math.sqrt

private const val TAG = "VoiceCallCaptureTest"

object VoiceCallCaptureTest {

    private val _lastResult = MutableStateFlow<String?>(null)
    val lastResult: StateFlow<String?> = _lastResult.asStateFlow()

    @Volatile
    var isRunning = false
        private set

    private val sourcesToTest = listOf(
        "VOICE_UPLINK" to MediaRecorder.AudioSource.VOICE_UPLINK,
        "VOICE_DOWNLINK" to MediaRecorder.AudioSource.VOICE_DOWNLINK,
        "VOICE_CALL" to MediaRecorder.AudioSource.VOICE_CALL
    )

    private fun grantPermissions(context: Context) {
        try {
            // Shizuku first, Root only as fallback
            PrivilegedShell.grantPermission(context, "android.permission.CAPTURE_AUDIO_OUTPUT")
            PrivilegedShell.grantPermission(context, android.Manifest.permission.RECORD_AUDIO)
        } catch (t: Throwable) {
            Log.w(TAG, "Grant permissions failed: ${t.message}")
        }
    }

    fun run(context: Context) {
        if (isRunning) return
        isRunning = true

        Thread {
            try {
                grantPermissions(context)

                _lastResult.value = "Diagnostic test running..."
                Log.i(TAG, "=== starting capture test, ${sourcesToTest.size} sources x 5s ===")
                val results = mutableListOf<String>()

                for ((name, source) in sourcesToTest) {
                    try {
                        val verdict = testSource(context, name, source)
                        results.add("$name: $verdict")
                    } catch (t: Throwable) {
                        Log.e(TAG, "$name: failed - ${t.message}")
                        results.add("$name: Error (${t.message})")
                    }
                }

                val summary = results.joinToString("\n")
                _lastResult.value = summary
                Log.i(TAG, "=== capture test done ===\n$summary")
            } finally {
                isRunning = false
            }
        }.start()
    }

    private fun testSource(context: Context, name: String, source: Int): String {
        val sampleRate = 8000
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) {
            return "NOT SUPPORTED (getMinBufferSize failed $minBuf)"
        }

        val record = try {
            AudioRecord(
                source, sampleRate, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT, minBuf * 4
            )
        } catch (t: Throwable) {
            return "NO PERMISSION (${t.message})"
        }

        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            return "NOT INITIALIZED (source unavailable)"
        }

        val buf = ShortArray(minBuf)
        var peak = 0
        var sumSquares = 0.0
        var samples = 0L

        record.startRecording()
        if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
            record.release()
            return "RECORDING NOT STARTED (source blocked)"
        }

        val endAt = System.currentTimeMillis() + 5000
        while (System.currentTimeMillis() < endAt) {
            val n = record.read(buf, 0, buf.size)
            if (n > 0) {
                for (i in 0 until n) {
                    val v = buf[i].toInt()
                    if (kotlin.math.abs(v) > peak) peak = kotlin.math.abs(v)
                    sumSquares += (v.toDouble() * v.toDouble())
                }
                samples += n
            }
        }
        record.stop()
        record.release()

        val rms = if (samples > 0) sqrt(sumSquares / samples) else 0.0
        return when {
            samples == 0L -> "NO DATA (read = 0)"
            peak < 50 -> "SILENCE (Peak=$peak, RMS=${"%.1f".format(rms)})"
            peak < 500 -> "NOISE ONLY (Peak=$peak, RMS=${"%.1f".format(rms)})"
            else -> "REAL CALL SIGNAL! (Peak=$peak, RMS=${"%.1f".format(rms)})"
        }
    }
}
