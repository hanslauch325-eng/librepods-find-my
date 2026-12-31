package me.kavishdevar.librepods.presentation.screens.apple

import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import me.kavishdevar.librepods.core.data.recording.Recording

/**
 * In-app playback of local recordings.
 *
 * The files are PCM WAV (see `WavWriter`), so `MediaPlayer` is sufficient—no extra
 * dependency and no external player needed. The class holds at most one recording at
 * a time; switching to another file releases the previous player.
 *
 * The states are Compose states so the list reacts to play/pause and progress directly
 * without routing through ViewModel state.
 */
class RecordingPlayer {
    private companion object {
        private const val TAG = "RecordingPlayer"

        /** Interval for progress updates; 200 ms is enough for a slim progress bar. */
        private const val TICK_MS = 200L
    }

    private val handler = Handler(Looper.getMainLooper())
    private var player: MediaPlayer? = null

    /** The currently loaded recording, or `null`. */
    var current by mutableStateOf<Recording?>(null)
        private set

    var isPlaying by mutableStateOf(false)
        private set

    var positionMs by mutableLongStateOf(0L)
        private set

    var durationMs by mutableLongStateOf(0L)
        private set

    /** Last error while opening/playing, or `null`. */
    var error by mutableStateOf<String?>(null)
        private set

    private val tick = object : Runnable {
        override fun run() {
            val p = player ?: return
            positionMs = runCatching { p.currentPosition.toLong() }.getOrDefault(0L)
            if (isPlaying) handler.postDelayed(this, TICK_MS)
        }
    }

    /** Starts [recording], or pauses/resumes it if already loaded. */
    fun toggle(recording: Recording) {
        error = null

        if (current?.uuid == recording.uuid && player != null) {
            if (isPlaying) pause() else resume()
            return
        }

        releaseCurrent()
        startFresh(recording)
    }

    private fun startFresh(recording: Recording) {
        if (!recording.file.exists()) {
            error = "File not found"
            return
        }

        val mp = MediaPlayer()
        try {
            mp.setDataSource(recording.file.absolutePath)
            mp.setOnCompletionListener {
                isPlaying = false
                positionMs = durationMs
                handler.removeCallbacks(tick)
            }
            mp.setOnErrorListener { _, what, extra ->
                Log.w(TAG, "MediaPlayer playback error: what=$what extra=$extra")
                error = "Playback failed ($what/$extra)"
                isPlaying = false
                handler.removeCallbacks(tick)
                true
            }
            // Local file, only a few MB—synchronous prepare() is fine here.
            mp.prepare()
            mp.start()

            player = mp
            current = recording
            isPlaying = true
            positionMs = 0L
            durationMs = runCatching { mp.duration.toLong() }.getOrDefault(0L)
            handler.post(tick)
        } catch (t: Throwable) {
            Log.e(TAG, "Could not open recording: ${recording.file.name}", t)
            runCatching { mp.release() }
            error = t.message ?: t.javaClass.simpleName
            current = null
            isPlaying = false
        }
    }

    fun pause() {
        val p = player ?: return
        runCatching { if (p.isPlaying) p.pause() }
        isPlaying = false
        handler.removeCallbacks(tick)
    }

    fun resume() {
        val p = player ?: return
        runCatching { p.start() }
        isPlaying = true
        handler.post(tick)
    }

    /** Stops playback if this exact recording is playing (e.g., before deleting). */
    fun stopIfPlaying(recording: Recording) {
        if (current?.uuid == recording.uuid) releaseCurrent()
    }

    /** Releases the player; must be called when leaving the screen. */
    fun release() {
        handler.removeCallbacks(tick)
        releaseCurrent()
    }

    private fun releaseCurrent() {
        player?.let { p ->
            runCatching {
                if (p.isPlaying) p.stop()
                p.release()
            }
        }
        player = null
        isPlaying = false
        positionMs = 0L
        durationMs = 0L
        current = null
    }
}
