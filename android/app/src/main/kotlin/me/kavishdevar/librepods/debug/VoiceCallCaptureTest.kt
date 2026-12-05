package me.kavishdevar.librepods.debug

import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import me.kavishdevar.librepods.core.privileged.ShizukuHeadTracker
import rikka.shizuku.Shizuku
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
            if (ShizukuHeadTracker.isRootAvailable()) {
                val cmd1 = "pm grant ${context.packageName} android.permission.CAPTURE_AUDIO_OUTPUT"
                Runtime.getRuntime().exec(arrayOf("su", "-c", cmd1)).waitFor()
                val cmd2 = "pm grant ${context.packageName} android.permission.RECORD_AUDIO"
                Runtime.getRuntime().exec(arrayOf("su", "-c", cmd2)).waitFor()
            } else if (Shizuku.pingBinder() && Shizuku.checkSelfPermission() == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                try {
                    val newProcMethod = Shizuku::class.java.getDeclaredMethod(
                        "newProcess",
                        Array<String>::class.java,
                        Array<String>::class.java,
                        String::class.java
                    )
                    newProcMethod.isAccessible = true
                    val p1 = newProcMethod.invoke(
                        null,
                        arrayOf("pm", "grant", context.packageName, "android.permission.CAPTURE_AUDIO_OUTPUT"),
                        null,
                        null
                    ) as? Process
                    p1?.waitFor()

                    val p2 = newProcMethod.invoke(
                        null,
                        arrayOf("pm", "grant", context.packageName, "android.permission.RECORD_AUDIO"),
                        null,
                        null
                    ) as? Process
                    p2?.waitFor()
                } catch (_: Exception) {}
            }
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

                _lastResult.value = "Diagnose-Test läuft..."
                Log.i(TAG, "=== starting capture test, ${sourcesToTest.size} sources x 5s ===")
                val results = mutableListOf<String>()

                for ((name, source) in sourcesToTest) {
                    try {
                        val verdict = testSource(context, name, source)
                        results.add("$name: $verdict")
                    } catch (t: Throwable) {
                        Log.e(TAG, "$name: failed - ${t.message}")
                        results.add("$name: Fehler (${t.message})")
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
            return "NICHT UNTERSTÜTZT (getMinBufferSize failed $minBuf)"
        }

        val record = try {
            AudioRecord(
                source, sampleRate, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT, minBuf * 4
            )
        } catch (t: Throwable) {
            return "KEINE BERECHTIGUNG (${t.message})"
        }

        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            return "NICHT INITIALISIERT (Quelle nicht freigegeben)"
        }

        val buf = ShortArray(minBuf)
        var peak = 0
        var sumSquares = 0.0
        var samples = 0L

        record.startRecording()
        if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
            record.release()
            return "AUFNAHME NICHT GESTARTET (Quelle blockiert)"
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
            samples == 0L -> "KEINE DATEN (read = 0)"
            peak < 50 -> "STILLE (Peak=$peak, RMS=${"%.1f".format(rms)})"
            peak < 500 -> "NUR RAUSCHEN (Peak=$peak, RMS=${"%.1f".format(rms)})"
            else -> "ECHTES ANRUF-SIGNAL! (Peak=$peak, RMS=${"%.1f".format(rms)})"
        }
    }
}
