package me.kavishdevar.librepods.audio.virtualmic

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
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
import me.kavishdevar.librepods.utils.XposedServiceHolder

private const val TAG = "VirtualMicManager"

object VirtualMicPrefs {
    /** Master switch, also read by the hook in the target apps. */
    const val KEY_ENABLED = "virtual_mic_enabled"

    /**
     * Experimental: hooked apps never enter MODE_IN_COMMUNICATION, so the call audio is routed like
     * media (A2DP) instead of the phone strategy that Android keeps off A2DP during calls.
     */
    const val KEY_SPOOF_CALL_MODE = "virtual_mic_spoof_call_mode"
}

/**
 * Keeps the AirPods' AACP microphone stream running, and HFP blocked, only while some app in the
 * Xposed scope is actually recording through a matching AudioRecord (see [VirtualMicIpc]).
 *
 * This is what keeps the feature from touching anything else:
 *  - A normal cellular call never sends the demand signal (the dialer/Telecom app is not in
 *    scope.list and carries call audio outside the Java AudioRecord path), so it is never
 *    affected: HFP, A2DP and the microphone stay exactly as Android would normally set them up.
 *  - An app the user did not enable in the Xposed/LSPosed module scope never gets the hook
 *    installed at all, never sends the signal, and always uses the plain Android microphone.
 *  - A scoped app that is simply not recording right now (in the background, or before/after a
 *    call) sends no signal either, so it is left alone too.
 */
class VirtualMicManager(private val context: Context, private val scope: CoroutineScope) {

    private val prefs = XposedRemotePrefProvider.create()
    private val lock = Any()

    /** package name -> number of currently open matching AudioRecord sessions in that app. */
    private val demandCounts = mutableMapOf<String, Int>()

    private var ring: VirtualMicRingWriter? = null
    private var pollJob: Job? = null
    private var receiverRegistered = false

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
    private var lastDemandSeen = 0L
    private var phoneCallStartedAt = 0L
    private var openFailureLogged = false
    @Volatile private var firstPcmSeen = false
    private var retryAt = Long.MAX_VALUE

    private val demandReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) {
            val pkg = intent.getStringExtra(VirtualMicIpc.EXTRA_PACKAGE) ?: return
            val active = intent.getBooleanExtra(VirtualMicIpc.EXTRA_ACTIVE, false)
            val total = synchronized(demandCounts) {
                val current = demandCounts.getOrDefault(pkg, 0)
                val updated = (current + if (active) 1 else -1).coerceAtLeast(0)
                if (updated == 0) demandCounts.remove(pkg) else demandCounts[pkg] = updated
                demandCounts.values.sum()
            }
            Log.i(TAG, "demand from $pkg active=$active, total sessions=$total")
            if (total > 0) lastDemandSeen = System.currentTimeMillis()
        }
    }

    /** True while a hooked app still reports an active supported AudioRecord. */
    fun hasActiveRecordingDemand(): Boolean =
        synchronized(demandCounts) { demandCounts.values.sum() > 0 }

    fun attach(device: AppleDevice) {
        if (this.device !== device) {
            resetConnectionState("AppleDevice instance changed")
        }
        this.device = device
        registerReceiver()
        startPolling()
    }

    /** Called after the service reconnects the classic Bluetooth ACL for this device. */
    fun onBluetoothReconnected(device: AppleDevice) {
        this.device = device
        resetConnectionState("Bluetooth ACL reconnected")
        registerReceiver()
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

    private fun registerReceiver() {
        if (receiverRegistered) return
        try {
            val filter = IntentFilter(VirtualMicIpc.ACTION_DEMAND)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                // The demand signal is sent by the hooked target app, which runs under a different UID.
                // A non-exported dynamic receiver silently drops that cross-app broadcast.
                context.registerReceiver(demandReceiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                context.registerReceiver(demandReceiver, filter)
            }
            receiverRegistered = true
        } catch (t: Throwable) {
            Log.e(TAG, "failed to register the virtual mic demand receiver", t)
        }
    }

    /** Stops streaming and gives the HFP profile back. Call when the service goes away. */
    fun shutdown() {
        pollJob?.cancel()
        if (receiverRegistered) {
            try {
                context.unregisterReceiver(demandReceiver)
            } catch (t: Throwable) {
                Log.e(TAG, "failed to unregister the demand receiver", t)
            }
            receiverRegistered = false
        }
        val dev = device
        if (isStreaming) stop(dev, endStream = true)
        voipRouteActive = false
    }

    private fun hasDemand(now: Long): Boolean {
        if (prefs.getBoolean(VoipCapture.CENTRAL, false)) {
            return VoipCapture.allowed(context)
        }
        val service = me.kavishdevar.librepods.services.LibrePodsService.instance
        val phoneCallActive = service?.isPhoneCallActive() == true
        val explicitVoipCall = service?.hasActiveVoipNotification() == true
        if (phoneCallActive && phoneCallStartedAt == 0L) phoneCallStartedAt = now
        if (!phoneCallActive) phoneCallStartedAt = 0L

        val activePackages = synchronized(demandCounts) { demandCounts.filterValues { it > 0 }.keys }
        val knownVoipDemand = activePackages.any { it == "com.whatsapp" || it == "com.instagram.android" }
        val freshVoipDemandDuringPhoneState =
            knownVoipDemand && lastDemandSeen >= phoneCallStartedAt && phoneCallStartedAt != 0L

        // Old demand from an app left over before a cellular call must not take over its audio.
        // WhatsApp may surface a Telecom phone-call state for VoIP, so accept a fresh capture
        // signal from the supported VoIP apps or their explicit active-call notification.
        if (phoneCallActive && !explicitVoipCall && !freshVoipDemandDuringPhoneState) {
            synchronized(demandCounts) { demandCounts.clear() }
            lastDemandSeen = 0L
            return false
        }

        val live = synchronized(demandCounts) { demandCounts.values.sum() > 0 }
        val voipActive = explicitVoipCall || (!phoneCallActive && service?.isVoipCallActive() == true)

        if (live || voipActive) {
            lastDemandSeen = now
            return true
        }
        return now - lastDemandSeen < 5000
    }

    private suspend fun evaluate() {
        val dev = device ?: return
        val prefsAvailable = prefs.isAvailable()
        val enabled = prefsAvailable && prefs.getBoolean(VirtualMicPrefs.KEY_ENABLED, false)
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
        val demand = enabled && hasDemand(now)
        var want = enabled && !recording && recorderQuiet && demand
        val syncProfiles = profileStateNeedsSync
        profileStateNeedsSync = false

        if (want && (!voipRouteActive || syncProfiles)) {
            openFailureLogged = false
            Log.i(TAG, "VoIP audio requested; starting AACP while keeping the HFP profile connected")
            voipRouteActive = true

            // Let the app-side SCO request interception settle before starting AACP over L2CAP.
            delay(1200)

            val settledAt = System.currentTimeMillis()
            val stillConnected = dev.connectionState.value == ConnectionState.CONNECTED
            val stillRecording = dev.state.value.recordingState.isRecording
            if (stillRecording) lastRecordingSeen = settledAt
            want = device === dev && prefs.getBoolean(VirtualMicPrefs.KEY_ENABLED, false) &&
                stillConnected &&
                !stillRecording &&
                settledAt - lastRecordingSeen > 4000 &&
                hasDemand(settledAt)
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

        // The headset profile intentionally stays connected during VoIP. The app-side hooks
        // suppress SCO routing, so treating HEADSET connection state as a failure would tear
        // down the shared ACL and interrupt the AACP/L2CAP stream.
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
                dev?.releaseMicrophoneStream(reconnectMedia = !prefs.getBoolean(VoipCapture.CENTRAL, false))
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

    private fun openWriter(): VirtualMicRingWriter? {
        if (Build.VERSION.SDK_INT >= 31 && prefs.getBoolean(VoipCapture.CENTRAL, false)) {
            return try {
                VoipRingProvider.createWriter().also { Log.i(TAG, "Central VoIP memory ring ready") }
            } catch (e: Exception) {
                if (!openFailureLogged) Log.e(TAG, "Central microphone ring unavailable", e)
                openFailureLogged = true
                null
            }
        }
        val service = XposedServiceHolder.service
        if (service == null) {
            if (!openFailureLogged) Log.w(TAG, "Waiting for Xposed service before opening microphone ring")
            openFailureLogged = true
            return null
        }
        return try {
            val fd = service.openRemoteFile(VirtualMicRing.FILE_NAME)
            try {
                VirtualMicRingWriter(fd, 48_000, 1)
            } catch (t: Throwable) {
                fd.close()
                throw t
            }
        } catch (t: Throwable) {
            if (!openFailureLogged) Log.e(TAG, "Opening microphone ring failed", t)
            openFailureLogged = true
            null
        }
    }
}
