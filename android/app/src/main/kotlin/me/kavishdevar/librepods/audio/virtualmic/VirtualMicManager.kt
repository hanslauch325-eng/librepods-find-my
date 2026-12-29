package me.kavishdevar.librepods.audio.virtualmic

import android.content.Context
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import me.kavishdevar.librepods.core.devices.AppleDevice
import me.kavishdevar.librepods.core.devices.ConnectionState
import me.kavishdevar.librepods.data.xposed.XposedRemotePrefProvider

private const val TAG = "VirtualMicManager"

object VirtualMicPrefs {
    const val KEY_ENABLED = "virtual_mic_enabled"

    const val KEY_SPOOF_CALL_MODE = "virtual_mic_spoof_call_mode"
}

/** Feeds the central VoIP capture service while a supported call is active. */
class VirtualMicManager(private val context: Context, private val scope: CoroutineScope) {

    private val prefs = XposedRemotePrefProvider.create()
    private val lock = Any()

    private var ring: VirtualMicRingWriter? = null
    private var pollJob: Job? = null

    @Volatile
    private var device: AppleDevice? = null

    @Volatile
    var isStreaming: Boolean = false
        private set

    /** True while AACP is serving VoIP capture. */
    private var voipRouteActive = false

    /** Bluetooth may recreate the ACL/AACP connection and require the mic stream to restart. */
    private var profileStateNeedsSync = true

    private var lastRecordingSeen = 0L
    private var openFailureLogged = false
    @Volatile private var firstPcmSeen = false
    private var retryAt = Long.MAX_VALUE

    fun hasActiveRecordingDemand(): Boolean = isStreaming

    fun attach(device: AppleDevice) {
        if (this.device !== device) {
            resetConnectionState("AppleDevice instance changed")
        }
        this.device = device
        startPolling()
    }

    /** Called after the service reconnects the classic Bluetooth ACL for this device. */
    fun onBluetoothReconnected(device: AppleDevice) {
        this.device = device
        resetConnectionState("Bluetooth ACL reconnected")
        startPolling()
    }

    private fun resetConnectionState(reason: String) {
        Log.i(TAG, "$reason; resetting cached Bluetooth profile and stream state")
        profileStateNeedsSync = true
        voipRouteActive = false
        isStreaming = false
        synchronized(lock) {
            ring?.close()
            ring = null
        }
    }

    private fun startPolling() {
        if (pollJob?.isActive == true) return
        pollJob = scope.launch {
            while (isActive) {
                try {
                    evaluate()
                } catch (t: Throwable) {
                    Log.e(TAG, "evaluate failed", t)
                }
                delay(500)
            }
        }
    }

    fun shutdown() {
        pollJob?.cancel()
        val dev = device
        if (isStreaming) stop(dev, endStream = true)
        voipRouteActive = false
    }

    private fun centralEnabled() = prefs.isAvailable() &&
        prefs.getBoolean("vendor_id_hook", false) &&
        prefs.getBoolean(VoipCapture.CENTRAL, false) &&
        prefs.getBoolean(VirtualMicPrefs.KEY_ENABLED, false) &&
        prefs.getBoolean(VirtualMicPrefs.KEY_SPOOF_CALL_MODE, false)

    private suspend fun evaluate() {
        val dev = device ?: return
        val enabled = centralEnabled()
        val connected = dev.connectionState.value == ConnectionState.CONNECTED

        if (!connected) {
            if (!profileStateNeedsSync || isStreaming || ring != null) {
                Log.w(TAG, "AirPods disconnected; invalidating VoIP route and AACP stream state for next connection")
            }
            profileStateNeedsSync = true
            voipRouteActive = false
            isStreaming = false
            synchronized(lock) {
                ring?.close()
                ring = null
            }
            return
        }

        val recording = dev.state.value.recordingState.isRecording
        val now = System.currentTimeMillis()

        if (recording) lastRecordingSeen = now

        // the manual recorder owns the stream while it records, and it reconnects A2DP when it
        // stops, so wait a few seconds before taking the stream back
        val recorderQuiet = now - lastRecordingSeen > 4000
        val demand = enabled && VoipCapture.allowed(context)
        var want = enabled && !recording && recorderQuiet && demand
        val syncProfiles = profileStateNeedsSync
        profileStateNeedsSync = false

        if (want && (!voipRouteActive || syncProfiles)) {
            openFailureLogged = false
            Log.i(TAG, "VoIP audio requested; starting AACP while keeping the HFP profile connected")
            voipRouteActive = true

            // Allow the system audio route to settle before starting AACP.
            delay(1200)

            val settledAt = System.currentTimeMillis()
            val stillConnected = dev.connectionState.value == ConnectionState.CONNECTED
            val stillRecording = dev.state.value.recordingState.isRecording
            if (stillRecording) lastRecordingSeen = settledAt
            want = device === dev &&
                centralEnabled() &&
                stillConnected &&
                !stillRecording &&
                settledAt - lastRecordingSeen > 4000 &&
                VoipCapture.allowed(context)
            Log.i(
                TAG,
                "VoIP route settled; AACP start allowed=$want, connected=$stillConnected, recording=$stillRecording"
            )
        } else if (!want && (voipRouteActive || syncProfiles)) {
            Log.i(TAG, "VoIP AACP route no longer requested")
            voipRouteActive = false
        }

        if (want && !isStreaming) {
            start(dev)
        } else if (want && isStreaming && !firstPcmSeen && SystemClock.elapsedRealtime() >= retryAt) {
            retryAt = Long.MAX_VALUE
            Log.w(TAG, "No PCM after 4s; retrying AACP microphone once")
            dev.acquireMicrophoneStream()
        } else if (!want && isStreaming) {
            stop(dev, endStream = !recording)
        }
    }

    private fun start(dev: AppleDevice) {
        val writer = openWriter() ?: return
        openFailureLogged = false
        synchronized(lock) {
            ring = writer
            firstPcmSeen = false
            retryAt = SystemClock.elapsedRealtime() + 4000
            isStreaming = true
        }
        try {
            Log.i(TAG, "Ring ready; requesting AACP microphone")
            dev.acquireMicrophoneStream()
            Log.i(TAG, "AACP microphone requested; waiting for PCM")
        } catch (t: Throwable) {
            stop(dev, endStream = false)
            throw t
        }
    }

    private fun stop(dev: AppleDevice?, endStream: Boolean) {
        isStreaming = false
        if (endStream) {
            try {
                dev?.releaseMicrophoneStream(reconnectMedia = false)
            } catch (t: Throwable) {
                Log.e(TAG, "failed to end mic stream", t)
            }
        }
        synchronized(lock) {
            ring?.close()
            ring = null
        }
        Log.i(TAG, "virtual mic streaming stopped")
    }

    /** Called from the microphone frame collector for every decoded PCM block. */
    fun write(pcm: ByteArray, sampleRate: Int, channels: Int) {
        val writer = synchronized(lock) { ring } ?: return
        try {
            writer.updateFormat(sampleRate, channels)
            writer.append(pcm)
            if (!firstPcmSeen && pcm.isNotEmpty() && synchronized(lock) { ring === writer }) {
                firstPcmSeen = true
                Log.i(TAG, "First PCM written: rate=$sampleRate channels=$channels")
            }
        } catch (t: Throwable) {
            Log.e(TAG, "failed to write PCM into the ring", t)
        }
    }

    private fun openWriter(): VirtualMicRingWriter? = try {
        VoipRingProvider.createWriter().also { Log.i(TAG, "Central VoIP memory ring ready") }
    } catch (e: Exception) {
        if (!openFailureLogged) Log.e(TAG, "Central microphone ring unavailable", e)
        openFailureLogged = true
        null
    }
}
