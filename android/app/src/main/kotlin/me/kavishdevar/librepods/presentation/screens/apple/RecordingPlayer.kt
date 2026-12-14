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
 * In-App-Wiedergabe der eigenen Aufnahmen.
 *
 * Die Dateien sind PCM-WAV (siehe `WavWriter`), dafür genügt `MediaPlayer` – keine
 * zusätzliche Abhängigkeit und kein externer Player mehr. Die Klasse hält genau eine
 * Aufnahme gleichzeitig; ein Wechsel auf eine andere Datei gibt den alten Player frei.
 *
 * Die Zustände sind Compose-State, damit die Liste ohne Umweg über einen ViewModel-State
 * auf Play/Pause und den Fortschritt reagiert.
 */
class RecordingPlayer {
    private companion object {
        private const val TAG = "RecordingPlayer"

        /** Abstand der Fortschritts-Updates; 200 ms reichen für eine schmale Fortschrittslinie. */
        private const val TICK_MS = 200L
    }

    private val handler = Handler(Looper.getMainLooper())
    private var player: MediaPlayer? = null

    /** Die aktuell geladene Aufnahme, oder `null`. */
    var current by mutableStateOf<Recording?>(null)
        private set

    var isPlaying by mutableStateOf(false)
        private set

    var positionMs by mutableLongStateOf(0L)
        private set

    var durationMs by mutableLongStateOf(0L)
        private set

    /** Letzter Fehler beim Öffnen/Abspielen, oder `null`. */
    var error by mutableStateOf<String?>(null)
        private set

    private val tick = object : Runnable {
        override fun run() {
            val p = player ?: return
            positionMs = runCatching { p.currentPosition.toLong() }.getOrDefault(0L)
            if (isPlaying) handler.postDelayed(this, TICK_MS)
        }
    }

    /** Startet [recording], oder pausiert/setzt fort, wenn sie bereits geladen ist. */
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
            error = "Datei nicht gefunden"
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
                Log.w(TAG, "MediaPlayer-Fehler beim Abspielen: what=$what extra=$extra")
                error = "Wiedergabe fehlgeschlagen ($what/$extra)"
                isPlaying = false
                handler.removeCallbacks(tick)
                true
            }
            // Lokale Datei, wenige MB – synchrones prepare() ist hier unkritisch.
            mp.prepare()
            mp.start()

            player = mp
            current = recording
            isPlaying = true
            positionMs = 0L
            durationMs = runCatching { mp.duration.toLong() }.getOrDefault(0L)
            handler.post(tick)
        } catch (t: Throwable) {
            Log.e(TAG, "Konnte Aufnahme nicht öffnen: ${recording.file.name}", t)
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

    /** Stoppt die Wiedergabe, falls genau diese Aufnahme läuft (z. B. vor dem Löschen). */
    fun stopIfPlaying(recording: Recording) {
        if (current?.uuid == recording.uuid) releaseCurrent()
    }

    /** Gibt den Player frei; muss beim Verlassen des Screens aufgerufen werden. */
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
