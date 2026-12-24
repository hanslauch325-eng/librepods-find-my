package me.kavishdevar.librepods.audio.virtualmic

import android.content.Context
import android.content.Intent
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import io.github.libxposed.api.XposedModule
import java.lang.reflect.Method
import java.nio.ByteBuffer
import java.util.Collections
import java.util.WeakHashMap

private const val TAG = "LibrePodsVirtualMic"
private const val PREFS_GROUP = "me.kavishdevar.librepods"

/** MediaRecorder.AudioSource values that are replaced: DEFAULT, MIC, VOICE_RECOGNITION, VOICE_COMMUNICATION, UNPROCESSED, VOICE_PERFORMANCE */
private val REPLACED_SOURCES = setOf(0, 1, 6, 7, 9, 10)

/**
 * Runs inside the hooked app (a process the module is scoped to).
 *
 * Replaces the data returned by the Java AudioRecord.read() overloads with the AirPods microphone
 * from the ring buffer, as long as LibrePods is feeding it. If the ring is not live the real
 * microphone is used, so apps never get stuck without audio.
 *
 * Limitation: apps that record through native APIs (OpenSL ES, AAudio/Oboe) never touch
 * Java AudioRecord and are not affected yet.
 */
class AudioRecordHook(private val module: XposedModule) {

    private class Slot {
        @Volatile
        var session: VirtualMicSession? = null

        @Volatile
        var nextTryAt = 0L

        /** Whether a VIRTUAL_MIC_DEMAND(active=true) was sent for this instance and not yet matched by a false. */
        @Volatile
        var demandSent = false
    }

    private val slots: MutableMap<AudioRecord, Slot> =
        Collections.synchronizedMap(WeakHashMap<AudioRecord, Slot>())

    private var loggedOpenFailure = false

    @Volatile
    private var modeSpoofed = false

    @Volatile
    private var communicationRouteDemandSent = false

    private fun log(priority: Int, message: String) = module.log(priority, TAG, message)

    fun install() {
        val c = AudioRecord::class.java
        val int = Int::class.javaPrimitiveType!!

        try {
            hookRead(
                c.getDeclaredMethod("read", ByteArray::class.java, int, int), -1
            ) { s, _, a, _ ->
                s.readBytes16(a[0] as ByteArray, a[1] as Int, a[2] as Int, true)
            }
        } catch (_: Throwable) {}

        try {
            hookRead(
                c.getDeclaredMethod("read", ByteArray::class.java, int, int, int), 3
            ) { s, _, a, blocking ->
                s.readBytes16(a[0] as ByteArray, a[1] as Int, a[2] as Int, blocking)
            }
        } catch (_: Throwable) {}

        try {
            hookRead(
                c.getDeclaredMethod("read", ShortArray::class.java, int, int), -1
            ) { s, _, a, _ ->
                s.readShorts(a[0] as ShortArray, a[1] as Int, a[2] as Int, true)
            }
        } catch (_: Throwable) {}

        try {
            hookRead(
                c.getDeclaredMethod("read", ShortArray::class.java, int, int, int), 3
            ) { s, _, a, blocking ->
                s.readShorts(a[0] as ShortArray, a[1] as Int, a[2] as Int, blocking)
            }
        } catch (_: Throwable) {}

        try {
            hookRead(
                c.getDeclaredMethod("read", FloatArray::class.java, int, int, int), 3
            ) { s, _, a, blocking ->
                s.readFloats(a[0] as FloatArray, a[1] as Int, a[2] as Int, blocking)
            }
        } catch (_: Throwable) {}

        try {
            hookRead(
                c.getDeclaredMethod("read", ByteBuffer::class.java, int), -1
            ) { s, record, a, _ ->
                s.readBuffer(
                    a[0] as ByteBuffer,
                    a[1] as Int,
                    record.audioFormat == AudioFormat.ENCODING_PCM_FLOAT,
                    true
                )
            }
        } catch (_: Throwable) {}

        try {
            hookRead(
                c.getDeclaredMethod("read", ByteBuffer::class.java, int, int), 2
            ) { s, record, a, blocking ->
                s.readBuffer(
                    a[0] as ByteBuffer,
                    a[1] as Int,
                    record.audioFormat == AudioFormat.ENCODING_PCM_FLOAT,
                    blocking
                )
            }
        } catch (_: Throwable) {}

        try {
            module.hook(c.getDeclaredMethod("startRecording")).intercept { chain ->
                val result = chain.proceed()
                (chain.thisObject as? AudioRecord)?.let { onStart(it) }
                result
            }
        } catch (t: Throwable) {
            log(Log.WARN, "could not hook AudioRecord.startRecording: ${t.message}")
        }

        for (name in arrayOf("stop", "release")) {
            try {
                module.hook(c.getDeclaredMethod(name)).intercept { chain ->
                    (chain.thisObject as? AudioRecord)?.let { onStop(it) }
                    chain.proceed()
                }
            } catch (t: Throwable) {
                log(Log.WARN, "could not hook AudioRecord.$name: ${t.message}")
            }
        }

        log(Log.INFO, "AudioRecord hooks installed")
    }

    private fun hookRead(
        method: Method,
        blockingArgIndex: Int,
        fill: (VirtualMicSession, AudioRecord, List<Any?>, Boolean) -> Int
    ) {
        try {
            module.hook(method).intercept { chain ->
                val record = chain.thisObject as? AudioRecord
                val slot = record?.let { synchronized(slots) { slots.getOrPut(it) { Slot() } } }
                val session = if (record != null) sessionFor(record) else null

                if (record == null) {
                    chain.proceed()
                } else if (session == null) {
                    if (slot?.demandSent == true && isEnabled()) {
                        readSilence(record, method, chain.args)
                    } else {
                        chain.proceed()
                    }
                } else {
                    val args = chain.args
                    val blocking = if (blockingArgIndex >= 0 && blockingArgIndex < args.size) {
                        (args[blockingArgIndex] as Int) == AudioRecord.READ_BLOCKING
                    } else {
                        true
                    }
                    try {
                        fill(session, record, args, blocking)
                    } catch (t: Throwable) {
                        if (slot?.demandSent == true && isEnabled()) {
                            log(Log.ERROR, "virtual mic read failed; returning silence to avoid switching to the device microphone: $t")
                            readSilence(record, method, args)
                        } else {
                            log(Log.ERROR, "virtual mic read failed, using the real microphone: $t")
                            chain.proceed()
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            log(Log.WARN, "could not hook $method: ${t.message}")
        }
    }

    /**
     * Completes an active virtual-mic read with silence while the AACP stream is starting or
     * recovering. Falling through to AudioRecord here leaks a short slice from the phone mic and
     * can make call audio switch sources during Bluetooth profile negotiation.
     */
    private fun readSilence(record: AudioRecord, method: Method, args: List<Any?>): Int {
        val channels = record.channelCount.coerceAtLeast(1)
        return when (method.parameterTypes.firstOrNull()) {
            ByteArray::class.java -> {
                val dst = args.getOrNull(0) as? ByteArray ?: return AudioRecord.ERROR_BAD_VALUE
                val offset = args.getOrNull(1) as? Int ?: return AudioRecord.ERROR_BAD_VALUE
                val size = args.getOrNull(2) as? Int ?: return AudioRecord.ERROR_BAD_VALUE
                if (offset < 0 || size < 0 || offset > dst.size - size) return AudioRecord.ERROR_BAD_VALUE
                val count = size - size % (2 * channels)
                java.util.Arrays.fill(dst, offset, offset + count, 0.toByte())
                count
            }

            ShortArray::class.java -> {
                val dst = args.getOrNull(0) as? ShortArray ?: return AudioRecord.ERROR_BAD_VALUE
                val offset = args.getOrNull(1) as? Int ?: return AudioRecord.ERROR_BAD_VALUE
                val size = args.getOrNull(2) as? Int ?: return AudioRecord.ERROR_BAD_VALUE
                if (offset < 0 || size < 0 || offset > dst.size - size) return AudioRecord.ERROR_BAD_VALUE
                val count = size - size % channels
                java.util.Arrays.fill(dst, offset, offset + count, 0.toShort())
                count
            }

            FloatArray::class.java -> {
                val dst = args.getOrNull(0) as? FloatArray ?: return AudioRecord.ERROR_BAD_VALUE
                val offset = args.getOrNull(1) as? Int ?: return AudioRecord.ERROR_BAD_VALUE
                val size = args.getOrNull(2) as? Int ?: return AudioRecord.ERROR_BAD_VALUE
                if (offset < 0 || size < 0 || offset > dst.size - size) return AudioRecord.ERROR_BAD_VALUE
                val count = size - size % channels
                java.util.Arrays.fill(dst, offset, offset + count, 0f)
                count
            }

            ByteBuffer::class.java -> {
                val dst = args.getOrNull(0) as? ByteBuffer ?: return AudioRecord.ERROR_BAD_VALUE
                val size = args.getOrNull(1) as? Int ?: return AudioRecord.ERROR_BAD_VALUE
                if (size < 0 || dst.isReadOnly) return AudioRecord.ERROR_BAD_VALUE
                val bytesPerSample = if (record.audioFormat == AudioFormat.ENCODING_PCM_FLOAT) 4 else 2
                val frameSize = bytesPerSample * channels
                val count = minOf(size, dst.remaining())
                val alignedCount = count - count % frameSize
                repeat(alignedCount / bytesPerSample) {
                    if (bytesPerSample == 4) dst.putFloat(0f) else dst.putShort(0)
                }
                alignedCount
            }

            else -> AudioRecord.ERROR_BAD_VALUE
        }
    }

    /**
     * Tells the LibrePodsService that a matching recording started, so it can turn on the AACP
     * microphone stream and block HFP for as long as this (or another) recording needs it.
     * Apps/recordings that do not match [isSupported], or with the feature disabled, never send
     * this and are therefore never affected by anything in this file.
     */
    private fun onStart(record: AudioRecord) {
        val id = System.identityHashCode(record)
        if (!isEnabled()) {
            log(Log.INFO, "onStart[$id]: skipped, virtual mic disabled")
            return
        }
        val reason = unsupportedReason(record)
        if (reason != null) {
            log(
                Log.WARN,
                "onStart[$id]: AudioRecord NOT counted as demand ($reason) - rate=${record.sampleRate} " +
                    "ch=${record.channelCount} format=${record.audioFormat} state=${record.state} " +
                    "source=${audioSourceOf(record)} - if this fires mid-call after the app " +
                    "recreated its AudioRecord, THIS is why HFP got released"
            )
            return
        }
        val slot = synchronized(slots) { slots.getOrPut(record) { Slot() } }
        if (slot.demandSent) {
            log(Log.INFO, "onStart[$id]: already counted, ignoring duplicate startRecording()")
            return
        }
        slot.demandSent = true
        log(Log.INFO, "onStart[$id]: counted as demand")
        sendDemand(true)
    }

    private fun onStop(record: AudioRecord) {
        val id = System.identityHashCode(record)
        val slot = synchronized(slots) { slots.remove(record) }
        slot?.session?.close()
        if (slot?.demandSent == true) {
            log(Log.INFO, "onStop[$id]: was counted, releasing demand")
            sendDemand(false)
        } else {
            log(Log.INFO, "onStop[$id]: was not counted, nothing to release")
        }
        releaseCommunicationRouteDemandIfIdle()
    }

    private fun requestCommunicationRouteDemand(source: String) {
        if (!spoofEnabled() || communicationRouteDemandSent) return
        communicationRouteDemandSent = true
        log(Log.INFO, "intercepted $source; requesting AACP call audio")
        sendDemand(true)
    }

    private fun releaseCommunicationRouteDemandIfIdle() {
        val anotherRecorderActive = synchronized(slots) {
            slots.values.any { it.demandSent }
        }
        if (communicationRouteDemandSent && !anotherRecorderActive) {
            communicationRouteDemandSent = false
            log(Log.INFO, "communication route and AudioRecord are idle; releasing demand")
            sendDemand(false)
        }
    }

    /** Same checks as [isSupported], but returns WHY instead of just true/false, for diagnosis. */
    private fun unsupportedReason(record: AudioRecord): String? {
        if (record.state != AudioRecord.STATE_INITIALIZED) return "state=${record.state} != STATE_INITIALIZED"
        if (record.audioFormat != AudioFormat.ENCODING_PCM_16BIT &&
            record.audioFormat != AudioFormat.ENCODING_PCM_FLOAT
        ) return "unsupported audioFormat=${record.audioFormat}"
        if (record.channelCount !in 1..2) return "unsupported channelCount=${record.channelCount}"
        if (record.sampleRate <= 0) return "invalid sampleRate=${record.sampleRate}"

        val source = audioSourceOf(record)
        if (!(source == -1 || source in REPLACED_SOURCES)) return "unsupported audioSource=$source"
        return null
    }

    private var cachedContext: Context? = null

    /** Same trick most Xposed modules use to get a Context without being asked for one. */
    private fun currentApplicationContext(): Context? {
        cachedContext?.let { return it }
        return try {
            val ctx = Class.forName("android.app.AndroidAppHelper")
                .getMethod("currentApplication")
                .invoke(null) as? Context
            cachedContext = ctx
            ctx
        } catch (t: Throwable) {
            log(Log.WARN, "could not get a Context to send the virtual mic demand signal: ${t.message}")
            null
        }
    }

    private fun sendDemand(active: Boolean) {
        val context = currentApplicationContext() ?: return
        try {
            val intent = Intent(VirtualMicIpc.ACTION_DEMAND)
                .setPackage(VirtualMicIpc.TARGET_PACKAGE)
                .putExtra(VirtualMicIpc.EXTRA_ACTIVE, active)
                .putExtra(VirtualMicIpc.EXTRA_PACKAGE, context.packageName)
            context.sendBroadcast(intent)
            log(Log.INFO, "sent virtual mic demand(active=$active) for ${context.packageName}")
        } catch (t: Throwable) {
            log(Log.WARN, "could not send virtual mic demand: ${t.message}")
        }
    }

    /** Returns a live session for [record], or null if the real microphone should be used. */
    private fun sessionFor(record: AudioRecord): VirtualMicSession? {
        val slot = synchronized(slots) { slots.getOrPut(record) { Slot() } }

        slot.session?.let { return if (it.isLive()) it else null }

        val now = SystemClock.elapsedRealtime()
        if (now < slot.nextTryAt) return null
        slot.nextTryAt = now + 2000

        val session = createSession(record) ?: return null
        slot.session = session
        return if (session.isLive()) session else null
    }

    private fun createSession(record: AudioRecord): VirtualMicSession? {
        if (!isEnabled()) return null
        if (!isSupported(record)) return null

        val pfd = openRing() ?: return null
        log(
            Log.INFO,
            "virtual mic attached to AudioRecord rate=${record.sampleRate} ch=${record.channelCount} " +
                "format=${record.audioFormat} source=${audioSourceOf(record)}"
        )
        return VirtualMicSession(VirtualMicRingReader(pfd), record.sampleRate, record.channelCount)
    }

    private fun isEnabled(): Boolean = try {
        val prefs = module.getRemotePreferences(PREFS_GROUP)
        !prefs.getBoolean(VoipCapture.CENTRAL, false) &&
            prefs.getBoolean(VirtualMicPrefs.KEY_ENABLED, false)
    } catch (t: Throwable) {
        false
    }

    private fun isSupported(record: AudioRecord): Boolean = unsupportedReason(record) == null

    /** -1 if it cannot be determined (then the record is treated as a normal microphone). */
    private fun audioSourceOf(record: AudioRecord): Int {
        try {
            return AudioRecord::class.java.getMethod("getAudioSource").invoke(record) as Int
        } catch (_: Throwable) {
        }
        try {
            val field = AudioRecord::class.java.getDeclaredField("mRecordSource")
            field.isAccessible = true
            return field.getInt(record)
        } catch (_: Throwable) {
        }
        return -1
    }

    private fun openRing(): ParcelFileDescriptor? = try {
        // reflection: XposedModule.openRemoteFile(String) reads a file from the module's shared data
        module.javaClass
            .getMethod("openRemoteFile", String::class.java)
            .invoke(module, VirtualMicRing.FILE_NAME) as? ParcelFileDescriptor
    } catch (t: Throwable) {
        if (!loggedOpenFailure) {
            loggedOpenFailure = true
            log(Log.WARN, "cannot open the virtual mic ring: ${t.cause ?: t}")
        }
        null
    }

    // ---------------------------------------------------------------------------------------
    // Experimental: keep the app out of MODE_IN_COMMUNICATION so its audio is routed like media
    // ---------------------------------------------------------------------------------------

    private fun spoofEnabled(): Boolean = try {
        val prefs = module.getRemotePreferences(PREFS_GROUP)
        !prefs.getBoolean(VoipCapture.CENTRAL, false) &&
            prefs.getBoolean(VirtualMicPrefs.KEY_ENABLED, false) &&
            prefs.getBoolean(VirtualMicPrefs.KEY_SPOOF_CALL_MODE, false)
    } catch (t: Throwable) {
        false
    }

    private fun ringIsLive(): Boolean {
        val pfd = openRing() ?: return false
        VirtualMicRingReader(pfd).use { return it.isLive() }
    }

    private fun isInstagram(): Boolean {
        val ctx = currentApplicationContext() ?: return false
        return ctx.packageName == "com.instagram.android"
    }

    fun installCallModeSpoof() {
        try {
            val int = Int::class.javaPrimitiveType!!
            val setMode = AudioManager::class.java.getDeclaredMethod("setMode", int)

            module.hook(setMode).intercept { chain ->
                val mode = chain.args[0] as Int
                if (mode == AudioManager.MODE_IN_COMMUNICATION && spoofEnabled()) {
                    modeSpoofed = true
                    log(Log.INFO, "swallowed setMode(MODE_IN_COMMUNICATION)")
                    null
                } else {
                    modeSpoofed = false
                    chain.proceed()
                }
            }

            val getMode = AudioManager::class.java.getDeclaredMethod("getMode")
            module.hook(getMode).intercept { chain ->
                if (modeSpoofed) AudioManager.MODE_IN_COMMUNICATION else chain.proceed()
            }

            // WhatsApp also uses the legacy SCO APIs instead of setCommunicationDevice().
            // Hook these independently so an unavailable API cannot block other route hooks.
            installLegacyScoHooks()

            // Instagram and newer Android VoIP stacks explicitly select BT_SCO.
            val setCommunicationDevice = AudioManager::class.java.getDeclaredMethod(
                "setCommunicationDevice",
                AudioDeviceInfo::class.java
            )
            module.hook(setCommunicationDevice).intercept { chain ->
                val requested = chain.args.firstOrNull() as? AudioDeviceInfo
                if (requested?.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO && spoofEnabled()) {
                    requestCommunicationRouteDemand("setCommunicationDevice(BLUETOOTH_SCO)")
                    true
                } else {
                    val result = chain.proceed()
                    if (result == true && requested?.type != AudioDeviceInfo.TYPE_BLUETOOTH_SCO) {
                        releaseCommunicationRouteDemandIfIdle()
                    }
                    result
                }
            }
        } catch (t: Throwable) {
            log(Log.WARN, "could not hook AudioManager.setMode/getMode: ${t.message}")
        }
    }

    private fun installLegacyScoHooks() {
        try {
            val startSco = AudioManager::class.java.getDeclaredMethod("startBluetoothSco")
            module.hook(startSco).intercept { chain ->
                if (spoofEnabled()) {
                    requestCommunicationRouteDemand("startBluetoothSco")
                    null
                } else {
                    chain.proceed()
                }
            }
        } catch (t: Throwable) {
            log(Log.WARN, "could not hook AudioManager.startBluetoothSco: ${t.message}")
        }

        try {
            val startVirtualCall = AudioManager::class.java.getDeclaredMethod("startBluetoothScoVirtualCall")
            module.hook(startVirtualCall).intercept { chain ->
                if (spoofEnabled()) {
                    requestCommunicationRouteDemand("startBluetoothScoVirtualCall")
                    null
                } else {
                    chain.proceed()
                }
            }
        } catch (t: Throwable) {
            log(Log.WARN, "could not hook AudioManager.startBluetoothScoVirtualCall: ${t.message}")
        }

        try {
            val stopSco = AudioManager::class.java.getDeclaredMethod("stopBluetoothSco")
            module.hook(stopSco).intercept { chain ->
                val result = chain.proceed()
                releaseCommunicationRouteDemandIfIdle()
                result
            }
        } catch (t: Throwable) {
            log(Log.WARN, "could not hook AudioManager.stopBluetoothSco: ${t.message}")
        }

        try {
            val setScoOn = AudioManager::class.java.getDeclaredMethod(
                "setBluetoothScoOn",
                Boolean::class.javaPrimitiveType
            )
            module.hook(setScoOn).intercept { chain ->
                val enabled = chain.args.firstOrNull() as? Boolean ?: false
                if (enabled && spoofEnabled()) {
                    requestCommunicationRouteDemand("setBluetoothScoOn(true)")
                    null
                } else {
                    val result = chain.proceed()
                    if (!enabled) releaseCommunicationRouteDemandIfIdle()
                    result
                }
            }
        } catch (t: Throwable) {
            log(Log.WARN, "could not hook AudioManager.setBluetoothScoOn: ${t.message}")
        }
    }
}
