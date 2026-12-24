package me.kavishdevar.librepods.audio.virtualmic

import android.app.Application
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import io.github.libxposed.api.XposedModule
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

internal object CentralVoipMic {
    private const val TAG = "LibrePodsCentralMic"
    private val worker = Executors.newSingleThreadScheduledExecutor { Thread(it, TAG) }
    private var installed = false

    @Synchronized
    fun install(module: XposedModule) {
        if (installed || Build.VERSION.SDK_INT < 31) return
        installed = true
        // Package loading precedes Application creation.
        Handler(Looper.getMainLooper()).post {
            try {
                val app = Class.forName("android.app.ActivityThread")
                    .getMethod("currentApplication").invoke(null) as Application
                val audio = checkNotNull(app.getSystemService(AudioManager::class.java))
                val prefs = module.getRemotePreferences(VirtualMicIpc.TARGET_PACKAGE)
                fun enabled() = prefs.getBoolean(VoipCapture.CENTRAL, false) &&
                    prefs.getBoolean(VirtualMicPrefs.KEY_ENABLED, false)
                fun allowed() = enabled() && VoipCapture.allowed(app)
                var retryAt = 0L
                worker.scheduleWithFixedDelay({
                    try {
                        if (SystemClock.elapsedRealtime() >= retryAt && enabled() &&
                            audio.mode == AudioManager.MODE_IN_COMMUNICATION && allowed()) {
                            val fd = try {
                                app.contentResolver.openFileDescriptor(VoipRingProvider.URI, "r")
                            } catch (_: java.io.FileNotFoundException) {
                                null // The app may still be waiting for the VoIP route to settle.
                            } ?: return@scheduleWithFixedDelay
                            VirtualMicSession(VirtualMicRingReader(fd), 48000, 2).use { session ->
                                if (session.isLive()) {
                                    VoipRecorderMix.withTrack(app) { track ->
                                        pump(track, session, ::allowed)
                                    }
                                }
                            }
                        }
                    } catch (e: Throwable) {
                        retryAt = SystemClock.elapsedRealtime() + 10000
                        Log.w(TAG, "Central VoIP unavailable, backing off", e.cause ?: e)
                    }
                }, 0, 500, TimeUnit.MILLISECONDS)
                module.log(Log.INFO, TAG, "Central VoIP monitor ready")
            } catch (e: Throwable) {
                module.log(Log.WARN, TAG, "Central VoIP monitor unavailable: ${e.javaClass.simpleName}")
            }
        }
    }

    private fun pump(track: AudioTrack, session: VirtualMicSession, allowed: () -> Boolean) {
        if (!allowed()) return
        val samples = ShortArray(960)
        track.play()
        Log.i(TAG, "VoIP recorder mix playing at 48 kHz")
        var nextCheck = 0L
        var lastWrite = SystemClock.elapsedRealtime()
        var offset = 0
        var count = 0
        try {
            while (session.isLive()) {
                val now = SystemClock.elapsedRealtime()
                if (now >= nextCheck) {
                    if (!allowed()) break
                    nextCheck = now + 100
                }
                if (offset == count) {
                    offset = 0
                    count = session.readShorts(samples, 0, samples.size, false)
                }
                val written = if (count > 0) track.write(samples, offset, count - offset,
                    AudioTrack.WRITE_NON_BLOCKING) else 0
                check(written >= 0) { "VoIP track write failed ($written)" }
                if (written == 0) {
                    check(now - lastWrite < 500) { "VoIP track stalled" }
                    SystemClock.sleep(3)
                } else {
                    lastWrite = now
                    offset += written
                }
            }
        } finally {
            track.pause()
            track.flush()
            Log.i(TAG, "VoIP recorder mix stopped")
        }
    }
}
