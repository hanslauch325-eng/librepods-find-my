package me.kavishdevar.librepods.audio.virtualmic

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.HandlerThread
import android.telecom.TelecomManager
import android.telephony.TelephonyManager
import android.util.Log
import io.github.libxposed.api.XposedModule

/** Prepare the calling UID before its player starts. Allow a short startup window on an already active AirPods media route. */
@SuppressLint("PrivateApi", "MissingPermission")
internal object VoipPlaybackRoute {
    private const val TAG = "LibrePodsVoipRoute"
    private data class Caller(val uid: Int, val pid: Int)
    private class Route(val caller: Caller, val deviceId: Int, val release: () -> Unit) {
        var waitingUntil = android.os.SystemClock.elapsedRealtime() + 2_500L
    }
    private enum class Playback { WAITING, EARPIECE, MATCHED, OTHER }
    private val lock = Any()
    private var active: Route? = null
    private val selection = java.util.concurrent.atomic.AtomicLong()
    private data class ModeRequest(val caller: Caller, val expiresAt: Long)
    @Volatile private var communication: ModeRequest? = null
    private class MediaCall(val caller: Caller, val token: IBinder, val port: Int)
    @Volatile private var mediaCall: MediaCall? = null
    @Volatile private var latestCall: MediaCall? = null
    private class RingRequest(val caller: Caller, val token: IBinder) {
        val expires = android.os.SystemClock.elapsedRealtime() + 90_000L
        @Volatile var port: Int? = null
    }
    private val ringings = java.util.concurrent.ConcurrentHashMap<Caller, RingRequest>()

    private fun activeRing(caller: Caller): RingRequest? {
        val now = android.os.SystemClock.elapsedRealtime()
        val ring = ringings[caller] ?: return null
        if (now >= ring.expires || !ring.token.isBinderAlive) {
            ringings.remove(caller, ring)
            return null
        }
        return ring
    }

    private fun hasActiveRinging(): Boolean {
        val now = android.os.SystemClock.elapsedRealtime()
        return ringings.values.any { now < it.expires && it.token.isBinderAlive }
    }
    private val handler by lazy {
        Handler(HandlerThread("LibrePodsVoipWatch").apply { start() }.looper)
    }

    fun install(module: XposedModule, loader: ClassLoader) {
        if (Build.VERSION.SDK_INT < 31) return
        try {
            val service = loader.loadClass("com.android.server.audio.AudioService")
            val methods = service.declaredMethods
            val selections = methods.filter { method ->
                val types = method.parameterTypes
                method.name == "setCommunicationDevice" &&
                    method.returnType == Boolean::class.javaPrimitiveType &&
                    types.firstOrNull() == IBinder::class.java &&
                    (types.getOrNull(1) == Integer.TYPE ||
                        types.getOrNull(1)?.name == "android.media.AudioDeviceAttributes")
            }
            check(selections.isNotEmpty()) { "No supported setCommunicationDevice signature" }
            val modes = methods.filter { method ->
                val params = method.parameterTypes
                method.name == "setMode" && method.returnType == Void.TYPE &&
                    params.firstOrNull() == Integer.TYPE && params.getOrNull(1) == IBinder::class.java
            }
            check(modes.isNotEmpty()) { "No supported setMode signature" }
            val getters = methods.filter { it.name == "getMode" && it.parameterCount == 0 &&
                it.returnType == Integer.TYPE }
            for (getter in getters) module.hook(getter).intercept { chain ->
                val call = mediaCall
                val result = chain.proceed()
                if (call != null && result == AudioManager.MODE_NORMAL &&
                    call.caller == Caller(Binder.getCallingUid(), Binder.getCallingPid())
                ) AudioManager.MODE_IN_COMMUNICATION else result
            }
            // WhatsApp starts SCO during MODE_RINGTONE, before the call mode
            // request. Leave the ringtone itself and all recording APIs alone.
            val legacy = methods.filter { method ->
                method.returnType == Void.TYPE && when (method.name) {
                    "startBluetoothSco", "startBluetoothScoVirtualCall" ->
                        method.parameterTypes.firstOrNull() == IBinder::class.java
                    "setBluetoothScoOn" -> method.parameterTypes.firstOrNull() == Boolean::class.javaPrimitiveType
                    else -> false
                }
            }
            for (method in legacy) module.hook(method).intercept { chain ->
                val caller = Caller(Binder.getCallingUid(), Binder.getCallingPid())
                val first = chain.args.firstOrNull()
                val ring = activeRing(caller)
                val call = mediaCall?.takeIf { it.caller == caller }
                val token = call?.token ?: ring?.token
                val matchesActive = token != null && (first == true || first == token)
                val preCallCandidate = token == null && caller.uid >= 10000 && (first == true || first is IBinder)
                if (!matchesActive && !preCallCandidate) return@intercept chain.proceed()
                val identity = Binder.clearCallingIdentity()
                val keepMedia = try {
                    if (matchesActive) {
                        handleLegacySco(module, caller, ring, call)
                    } else {
                        handlePreCallLegacySco(module, caller)
                    }
                } catch (e: Throwable) {
                    Log.w(TAG, "Leaving legacy SCO to Android", e)
                    false
                } finally {
                    Binder.restoreCallingIdentity(identity)
                }
                if (keepMedia) null else chain.proceed()
            }
            for (mode in modes) module.hook(mode).intercept { chain ->
                val caller = Caller(Binder.getCallingUid(), Binder.getCallingPid())
                val beforeSelection = selection.get()
                val requested = chain.args[0] as Int
                val binder = chain.args[1] as? IBinder
                val ring = activeRing(caller)?.takeIf { it.token == binder }
                if (requested == AudioManager.MODE_RINGTONE && binder != null && caller.uid >= 10000 &&
                    getters.isNotEmpty()) {
                    ringings[caller] = RingRequest(caller, binder)
                } else {
                    ringings.remove(caller)
                }
                if (requested == AudioManager.MODE_IN_COMMUNICATION && caller.uid >= 10000 &&
                    binder != null && getters.isNotEmpty()
                ) {
                    val identity = Binder.clearCallingIdentity()
                    val handled = try {
                        beginMediaCall(module, caller, binder, ring)
                    } catch (e: Throwable) {
                        Log.w(TAG, "Media call unavailable, using normal mode handling", e)
                        false
                    } finally {
                        Binder.restoreCallingIdentity(identity)
                    }
                    if (handled) {
                        if (ring != null) {
                            // Release only this client's existing ringtone mode.
                            val args = chain.args.toTypedArray()
                            args[0] = AudioManager.MODE_NORMAL
                            return@intercept chain.proceed(args)
                        }
                        return@intercept null
                    }
                }
                if (mediaCall?.caller == caller || requested != AudioManager.MODE_NORMAL) mediaCall = null
                val result = chain.proceed()
                if (requested == AudioManager.MODE_IN_COMMUNICATION) {
                    val first = communication?.caller != caller
                    communication = ModeRequest(caller, android.os.SystemClock.elapsedRealtime() + 1500L)
                    if (first && caller.uid >= 10000) {
                        val token = Binder.clearCallingIdentity()
                        try {
                            selectRoute(module, caller, null, prepare = true, generation = beforeSelection)
                        } catch (e: Throwable) {
                            Log.w(TAG, "Leaving default VoIP output in place", e.cause ?: e)
                        } finally {
                            Binder.restoreCallingIdentity(token)
                        }
                    }
                } else if (communication?.caller == caller || requested != AudioManager.MODE_NORMAL) {
                    communication = null
                    handler.post {
                        synchronized(lock) {
                            if (communication == null) active?.let(::stop)
                        }
                    }
                }
                result
            }
            for (select in selections) module.hook(select).intercept { chain ->
                val caller = Caller(Binder.getCallingUid(), Binder.getCallingPid())
                val request = chain.args[1]
                if (request != null && request != 0) ringings.remove(caller)
                val handled = if (caller.uid < 10000 || caller != communication?.caller) false else {
                    val identity = Binder.clearCallingIdentity()
                    try {
                        // Clearing the override returns to Android's default. An explicit
                        // output choice invalidates any pending startup recovery.
                        val generation = if (request == null || request == 0) selection.get()
                            else selection.incrementAndGet()
                        selectRoute(module, caller, request, generation = generation)
                    } catch (e: Throwable) {
                        Log.w(TAG, "Using default communication route", e.cause ?: e)
                        false
                    } finally {
                        Binder.restoreCallingIdentity(identity)
                    }
                }
                if (handled) true else chain.proceed()
            }
            module.log(Log.INFO, TAG, "VoIP hooks installed: ${selections.map { it.parameterTypes[1].simpleName }}")
            installProximityBlockHooks(module, loader)
        } catch (e: Throwable) {
            module.log(Log.WARN, TAG, "VoIP playback hooks unavailable: ${e.javaClass.simpleName}")
        }
    }

    /**
     * Blocks PROXIMITY_SCREEN_OFF_WAKE_LOCK and DisplayPower(ProximityState)Controller's
     * proximity sensor ONLY while High Quality Two-Way Audio is enabled AND AirPods are
     * currently the active A2DP audio output.
     *
     * Never returns true from generic VoIP `communication` or `ringings` state alone, because
     * those are also populated when calling on the phone earpiece/speaker without AirPods!
     */
    private fun isAirPodsVoipProximityBlocked(module: XposedModule): Boolean {
        return runCatching {
            val app = Class.forName("android.app.ActivityThread")
                .getMethod("currentApplication").invoke(null) as? Context ?: return@runCatching false
            val audio = app.getSystemService(AudioManager::class.java) ?: return@runCatching false

            // Hard requirement: AirPods must currently be the active A2DP media route.
            // When AirPods are disconnected or audio is routed to earpiece/speaker, this returns null
            // so the proximity sensor turns the screen off normally.
            val airPodsPort = knownMediaPort(module, audio) ?: return@runCatching false

            val call = mediaCall
            if (call != null && call.port == airPodsPort && call.token.isBinderAlive) return@runCatching true
            val route = synchronized(lock) { active }
            if (route != null && route.deviceId == airPodsPort) return@runCatching true

            // VoIP apps (e.g. WhatsApp / MBWhatsApp) often acquire PROXIMITY_SCREEN_OFF_WAKE_LOCK
            // slightly *before* calling AudioManager.setMode(MODE_IN_COMMUNICATION). Allow blocking
            // only if HQ Two-Way is explicitly enabled AND AirPods are already the active A2DP port.
            val prefs = module.getRemotePreferences(VirtualMicIpc.TARGET_PACKAGE)
            prefs.getBoolean("vendor_id_hook", false) &&
                prefs.getBoolean(VoipCapture.CENTRAL, false) &&
                prefs.getBoolean(VirtualMicPrefs.KEY_ENABLED, false) &&
                prefs.getBoolean(VirtualMicPrefs.KEY_SPOOF_CALL_MODE, false)
        }.getOrDefault(false)
    }

    private fun installProximityBlockHooks(module: XposedModule, loader: ClassLoader) {
        val proximityFlag = android.os.PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK
        // 1) Block PROXIMITY_SCREEN_OFF_WAKE_LOCK acquisitions in PowerManagerService for user apps
        runCatching {
            val pms = loader.loadClass("com.android.server.power.PowerManagerService")
            val acquireMethods = pms.declaredMethods.filter { m ->
                m.name == "acquireWakeLockInternal" &&
                    m.parameterTypes.size >= 2 &&
                    m.parameterTypes[0] == IBinder::class.java &&
                    m.parameterTypes[1] == Integer.TYPE
            }
            for (method in acquireMethods) {
                module.hook(method).intercept { chain ->
                    val flags = chain.args[1] as? Int ?: 0
                    val callingUid = Binder.getCallingUid()
                    if ((flags and proximityFlag) != 0 && callingUid >= 10000) {
                        val identity = Binder.clearCallingIdentity()
                        val block = try {
                            isAirPodsVoipProximityBlocked(module)
                        } finally {
                            Binder.restoreCallingIdentity(identity)
                        }
                        if (block) {
                            Log.i(TAG, "Blocked PROXIMITY_SCREEN_OFF_WAKE_LOCK uid=$callingUid during AirPods HQ Two-Way")
                            return@intercept null
                        }
                    }
                    chain.proceed()
                }
            }
            module.log(Log.INFO, TAG, "Proximity WakeLock hook installed (${acquireMethods.size} method(s))")
        }.onFailure {
            module.log(Log.WARN, TAG, "Proximity WakeLock hook unavailable: ${it.javaClass.simpleName}")
        }

        // 2) Suppress proximity sensor enablement & positive events in DisplayPowerProximityStateController
        //    (Android 14/15/16/17/ColorOS) and legacy DisplayPowerController(2)
        for (className in listOf(
            "com.android.server.display.DisplayPowerProximityStateController",
            "com.android.server.display.DisplayPowerController",
            "com.android.server.display.DisplayPowerController2"
        )) {
            runCatching {
                val cls = loader.loadClass(className)
                val enableMethods = cls.declaredMethods.filter { m ->
                    m.name == "setProximitySensorEnabled" &&
                        m.parameterTypes.size == 1 &&
                        m.parameterTypes[0] == java.lang.Boolean.TYPE
                }
                for (method in enableMethods) {
                    module.hook(method).intercept { chain ->
                        val enable = chain.args[0] as? Boolean ?: false
                        if (enable && isAirPodsVoipProximityBlocked(module)) {
                            Log.i(TAG, "Suppressed $className.setProximitySensorEnabled(true) during AirPods HQ Two-Way")
                            val args = chain.args.toTypedArray()
                            args[0] = false
                            return@intercept chain.proceed(args)
                        }
                        chain.proceed()
                    }
                }
                val eventMethods = cls.declaredMethods.filter { m ->
                    m.name == "handleProximitySensorEvent" &&
                        m.parameterTypes.size == 2 &&
                        m.parameterTypes[1] == java.lang.Boolean.TYPE
                }
                for (method in eventMethods) {
                    module.hook(method).intercept { chain ->
                        val positive = chain.args[1] as? Boolean ?: false
                        if (positive && isAirPodsVoipProximityBlocked(module)) {
                            Log.i(TAG, "Suppressed $className.handleProximitySensorEvent(positive=true) during AirPods HQ Two-Way")
                            val args = chain.args.toTypedArray()
                            args[1] = false
                            return@intercept chain.proceed(args)
                        }
                        chain.proceed()
                    }
                }
                if (enableMethods.isNotEmpty() || eventMethods.isNotEmpty()) {
                    module.log(
                        Log.INFO,
                        TAG,
                        "Display proximity hook installed on $className (enable=${enableMethods.size}, event=${eventMethods.size})"
                    )
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun eligible(app: Context, module: XposedModule, caller: Caller, starting: Boolean = false, ringtone: Boolean = false): Boolean {
        val prefs = module.getRemotePreferences(VirtualMicIpc.TARGET_PACKAGE)
        if (!prefs.getBoolean("vendor_id_hook", false) ||
            !prefs.getBoolean(VoipCapture.CENTRAL, false) ||
            !prefs.getBoolean(VirtualMicPrefs.KEY_ENABLED, false) ||
            !prefs.getBoolean(VirtualMicPrefs.KEY_SPOOF_CALL_MODE, false)) return false
        val phone = app.getSystemService(TelephonyManager::class.java) ?: return false
        val telecom = app.getSystemService(TelecomManager::class.java) ?: return false
        val audio = app.getSystemService(AudioManager::class.java) ?: return false
        val request = communication
        // ColorOS can dispatch the SCO selection while setMode is still queued.
        val mode = audio.mode
        val pending = mode == AudioManager.MODE_NORMAL && (starting || mediaCall?.caller == caller ||
            android.os.SystemClock.elapsedRealtime() < (request?.expiresAt ?: 0L))
        return (starting || caller == request?.caller) && (mode == AudioManager.MODE_IN_COMMUNICATION || pending ||
            (ringtone && mode == AudioManager.MODE_RINGTONE)) &&
            phone.callState == TelephonyManager.CALL_STATE_IDLE && !telecom.isInCall &&
            app.packageManager.getPackagesForUid(caller.uid)?.let { packages ->
                packages.isNotEmpty() && packages.none { it == telecom.defaultDialerPackage || it == "com.android.phone" }
            } == true
    }

    private fun isWhatsAppVariant(packages: Array<String>?): Boolean {
        if (packages.isNullOrEmpty()) return false
        return packages.any { pkg ->
            val lower = pkg.lowercase(java.util.Locale.US)
            lower == "com.whatsapp" ||
                lower == "com.whatsapp.w4b" ||
                lower == "com.whatsamb" ||
                lower.contains("whatsapp") ||
                lower.contains("whatsamb")
        }
    }

    private fun handleLegacySco(module: XposedModule, caller: Caller, ring: RingRequest?, call: MediaCall?): Boolean {
        val app = Class.forName("android.app.ActivityThread")
            .getMethod("currentApplication").invoke(null) as? Context ?: return false
        if (!isWhatsAppVariant(app.packageManager.getPackagesForUid(caller.uid))) return false
        val audio = app.getSystemService(AudioManager::class.java) ?: return false
        if (!eligible(app, module, caller, starting = true, ringtone = ring != null)) return false
        val port = knownMediaPort(module, audio) ?: return false
        if (call != null) {
            if (mediaCall !== call || call.port != port) return false
        } else {
            if (ring == null || ringings[caller] !== ring || !ring.token.isBinderAlive) return false
            ring.port = port
        }
        Log.i(TAG, "WhatsApp legacy SCO kept on A2DP port=$port ringing=${call == null} uid=${caller.uid}")
        return true
    }

    /**
     * Outgoing WhatsApp / MBWhatsApp calls invoke startBluetoothSco() ~50-100 ms BEFORE
     * setMode(MODE_IN_COMMUNICATION), without any prior MODE_RINGTONE. Also handles a
     * second WhatsApp variant ringing concurrently. Suppressing that early SCO request
     * keeps A2DP active so beginMediaCall() takes over cleanly on A2DP.
     */
    private fun handlePreCallLegacySco(module: XposedModule, caller: Caller): Boolean {
        val app = Class.forName("android.app.ActivityThread")
            .getMethod("currentApplication").invoke(null) as? Context ?: return false
        if (!isWhatsAppVariant(app.packageManager.getPackagesForUid(caller.uid))) return false
        val audio = app.getSystemService(AudioManager::class.java) ?: return false
        val mode = audio.mode
        if (mode != AudioManager.MODE_NORMAL && mode != AudioManager.MODE_RINGTONE) return false
        if (!eligible(app, module, caller, starting = true, ringtone = mode == AudioManager.MODE_RINGTONE)) return false
        val port = knownMediaPort(module, audio) ?: return false
        Log.i(TAG, "WhatsApp pre-call legacy SCO kept on A2DP port=$port mode=$mode uid=${caller.uid}")
        return true
    }

    private fun knownMediaPort(module: XposedModule, audio: AudioManager): Int? {
        val port = mediaPort(audio) ?: run {
            Log.i(TAG, "Central VoIP fallback: no unique media port")
            return null
        }
        val target = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).singleOrNull {
            it.id == port && it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
        } ?: run {
            Log.i(TAG, "Central VoIP fallback: media port $port is not A2DP")
            return null
        }
        val known = module.getRemotePreferences(me.kavishdevar.librepods.xposed.coloros.PREFS)
            .getString(me.kavishdevar.librepods.xposed.coloros.KNOWN_AIRPODS, null).orEmpty().split(',')
        val isNamedAirPods = target.productName?.toString()?.contains("AirPods", ignoreCase = true) == true
        if (!isNamedAirPods && (target.address.isBlank() || known.none { it.trim().equals(target.address, true) })) {
            Log.i(TAG, "Central VoIP fallback: unknown A2DP device")
            return null
        }
        return port
    }

    private fun beginMediaCall(module: XposedModule, caller: Caller, binder: IBinder, ring: RingRequest?): Boolean {
        val app = Class.forName("android.app.ActivityThread")
            .getMethod("currentApplication").invoke(null) as? Context ?: return false
        if (app.checkPermission(android.Manifest.permission.MODIFY_AUDIO_SETTINGS, caller.pid, caller.uid)
            != android.content.pm.PackageManager.PERMISSION_GRANTED) return false
        val audio = app.getSystemService(AudioManager::class.java) ?: return false
        val fromRing = ring?.port != null && audio.mode == AudioManager.MODE_RINGTONE
        if ((!fromRing && audio.mode != AudioManager.MODE_NORMAL) ||
            !eligible(app, module, caller, starting = true, ringtone = fromRing)) return false
        val port = knownMediaPort(module, audio) ?: return false
        if (fromRing && ring.port != port) return false
        synchronized(lock) {
            val current = mediaCall
            if (current != null) return current.caller == caller && current.port == port && current.token == binder
            if (active != null || !binder.isBinderAlive) return false
            val call = MediaCall(caller, binder, port)
            communication = ModeRequest(caller, 0L)
            latestCall = call
            mediaCall = call
            Log.i(TAG, "Central VoIP using normal media mode uid=${caller.uid} port=$port")
            watchMediaCall(module, app, audio, call)
        }
        return true
    }

    private fun watchMediaCall(module: XposedModule, app: Context, audio: AudioManager, call: MediaCall) {
        handler.post(object : Runnable {
            val transitionDeadline = android.os.SystemClock.elapsedRealtime() + 1000L
            var signalled = false
            var idleSince = android.os.SystemClock.elapsedRealtime()
            var confirmed = false
            var hadCapture = false
            var attemptedMix = false
            var mediaRoute: Route? = null

            fun signal(until: Long) {
                val data = android.os.Bundle().apply { putLong("until", until) }
                checkNotNull(app.contentResolver.call(VoipRingProvider.URI, VoipRingProvider.UPDATE_MEDIA_CALL, null, data))
                if (signalled != (until != 0L)) Log.i(TAG, "Central media microphone demand=${until != 0L}")
                signalled = until != 0L
            }

            override fun run() {
                try {
                    if (mediaCall === call && audio.mode == AudioManager.MODE_RINGTONE &&
                        android.os.SystemClock.elapsedRealtime() < transitionDeadline) {
                        handler.postDelayed(this, 100L)
                        return
                    }
                    if (mediaCall === call && call.token.isBinderAlive &&
                        audio.mode == AudioManager.MODE_NORMAL && eligible(app, module, call.caller) &&
                        mediaPort(audio) == call.port
                    ) {
                        val now = android.os.SystemClock.elapsedRealtime()
                        val voice = audio.activeRecordingConfigurations.singleOrNull {
                            it.clientAudioSource == android.media.MediaRecorder.AudioSource.VOICE_COMMUNICATION &&
                                !it.isClientSilenced
                        }
                        val ownRecording = voice != null && !audio.isMicrophoneMute &&
                            voice.javaClass.getMethod("getClientUid").invoke(voice) == call.caller.uid
                        val output = playback(audio, call.caller, call.port)
                        // Some OEMs retain the earpiece even in normal mode. Only
                        // redirect an actual voice player, never a speaker selection.
                        if (output == Playback.EARPIECE && !attemptedMix &&
                            audio.communicationDevice?.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
                        ) {
                            attemptedMix = true
                            val target = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).singleOrNull {
                                it.id == call.port && it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
                            }
                            synchronized(lock) {
                                if (target != null && mediaCall === call && active == null) {
                                    val route = Route(call.caller, target.id, register(app, audio, call.caller.uid, target))
                                    mediaRoute = route
                                    active = route
                                    Log.i(TAG, "Media call on earpiece, verifying UID render mix")
                                    monitor(route, module, app, audio)
                                }
                            }
                        }
                        if (output == Playback.MATCHED && !confirmed) {
                            Log.i(TAG, "Central VoIP player verified on A2DP port ${call.port}")
                            confirmed = true
                        }
                        if (ownRecording || output == Playback.MATCHED) idleSince = now
                        if (ownRecording && output == Playback.MATCHED && mediaCall === call) {
                            signal(now + 1500L)
                            hadCapture = true
                        } else if (signalled) signal(0L)
                        if (now - idleSince < 30_000L && mediaCall === call) {
                            handler.postDelayed(this, 500L)
                            return
                        }
                    }
                } catch (e: Throwable) {
                    Log.w(TAG, "Ending media call check", e)
                }
                synchronized(lock) {
                    mediaRoute?.takeIf { active === it }?.let(::stop)
                    if (mediaCall === call) {
                        mediaCall = null
                        communication = null
                    }
                }
                if (signalled && mediaCall == null) runCatching { signal(0L) }
                Log.i(TAG, "Media call monitoring ended, playbackConfirmed=$confirmed hadCapture=$hadCapture")
                if ((confirmed || hadCapture) && mediaCall == null) {
                    refreshPostCallStream(module, app, audio, call)
                }
            }
        })
    }

    // Post-call stereo recovery is now performed via a clean A2DP profile reconnect in
    // VirtualMicManager.stop() once the call and AACP mic teardown have fully settled.
    private fun refreshPostCallStream(
        @Suppress("UNUSED_PARAMETER") module: XposedModule,
        @Suppress("UNUSED_PARAMETER") app: Context,
        @Suppress("UNUSED_PARAMETER") audio: AudioManager,
        call: MediaCall
    ) {
        Log.i(TAG, "Post-call stereo: delegated to VirtualMicManager A2DP reconnect (port=${call.port})")
    }

    private fun playback(audio: AudioManager, caller: Caller, id: Int): Playback = runCatching {
        val ports = audio.activePlaybackConfigurations.filter { player ->
            player.audioAttributes.usage == AudioAttributes.USAGE_VOICE_COMMUNICATION &&
                player.javaClass.getMethod("getClientUid").invoke(player) == caller.uid
        }.flatMap { player ->
            val ids = runCatching { player.javaClass.getMethod("getDeviceIds").invoke(player) }.getOrNull()
            if (ids is IntArray) ids.toList() else {
                val device = player.javaClass.getMethod("getAudioDeviceInfo").invoke(player) as? AudioDeviceInfo
                listOfNotNull(device?.id)
            }
        }
        val earpieces = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .filter { it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE }.map { it.id }
        when {
            ports.isEmpty() -> Playback.WAITING
            ports.all { it == id } -> Playback.MATCHED
            ports.all { it in earpieces } -> Playback.EARPIECE
            // ColorOS initially reports the earpiece while opening the VoIP track.
            // Only tolerate this during the bounded startup check on active AirPods.
            ports.all { it == id || it <= 0 || it in earpieces } -> Playback.WAITING
            else -> Playback.OTHER
        }
    }.getOrElse {
        Log.w(TAG, "Playback route unverified, retaining Android routing", it)
        Playback.OTHER
    }

    private fun mediaPort(audio: AudioManager): Int? {
        val media = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build()
        return audio.getAudioDevicesForAttributes(media).singleOrNull()?.id
    }

    // An explicit headset selection identifies the VoIP destination even when
    // ColorOS still reports the handset (or no media port) during setMode.
    private fun canRouteSelection(audio: AudioManager, target: AudioDeviceInfo, address: String?): Boolean {
        val media = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build()
        val ports = audio.getAudioDevicesForAttributes(media)
        if (ports.singleOrNull()?.id == target.id) return true
        if (address == null || !address.equals(target.address, true)) return false
        return ports.all { port ->
            port.id == target.id || port.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE ||
                port.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER ||
                (port.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO && address.equals(port.address, true))
        }
    }

    private fun selectRoute(module: XposedModule, caller: Caller, request: Any?, prepare: Boolean = false, generation: Long = 0L): Boolean {
        val app = Class.forName("android.app.ActivityThread")
            .getMethod("currentApplication").invoke(null) as? Context ?: return false
        val audio = app.getSystemService(AudioManager::class.java) ?: return false
        val devices = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        // ColorOS supplies attributes directly. SCO may have no port until the link opens.
        val scoPort = if (request is Int) devices.find {
            it.id == request && it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
        } else null
        val attrs = request?.takeUnless { it is Int }?.takeIf {
            it.javaClass.getMethod("getType").invoke(it) == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
        }
        fun attribute(name: String) = attrs?.let {
            runCatching { it.javaClass.getMethod(name).invoke(it)?.toString() }.getOrNull()
        }
        fun usableAddress(value: String?) = value?.trim()?.uppercase()?.takeIf {
            android.bluetooth.BluetoothAdapter.checkBluetoothAddress(it) &&
                it != "00:00:00:00:00:00" && it != "02:00:00:00:00:00"
        }
        val sco = scoPort != null || attrs != null
        val name = (scoPort?.productName?.toString() ?: attribute("getName")).orEmpty().trim()
        val address = usableAddress(scoPort?.address ?: attribute("getAddress"))
            ?: devices.singleOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO &&
                name.isNotEmpty() && name.equals(it.productName.toString(), true) }
                ?.let { usableAddress(it.address) }
        val outputs = devices.filter { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP }
        val known by lazy {
            module.getRemotePreferences(me.kavishdevar.librepods.xposed.coloros.PREFS)
                .getString(me.kavishdevar.librepods.xposed.coloros.KNOWN_AIRPODS, null)
                .orEmpty().split(',').mapNotNull(::usableAddress)
        }
        fun isPods(output: AudioDeviceInfo) =
            output.productName.toString().contains("AirPods", true) ||
                usableAddress(output.address)?.let { it in known } == true
        val target = if (prepare) {
            if (Build.VERSION.SDK_INT < 33 || !eligible(app, module, caller)) return false
            val media = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build()
            val device = audio.getAudioDevicesForAttributes(media).singleOrNull() ?: return false
            outputs.singleOrNull { it.id == device.id && isPods(it) }
        } else outputs.singleOrNull { output ->
            val outName = output.productName.toString().trim()
            val outAddress = usableAddress(output.address)
            val namedPods = name.contains("AirPods", true)
            val outputPods = isPods(output)
            when {
                !sco -> false
                address != null && outAddress != null ->
                    address == outAddress && (namedPods || outputPods)
                namedPods -> name.equals(outName, true) ||
                    (outputs.size == 1 && outAddress != null && outAddress in known &&
                        mediaPort(audio) == output.id && devices.count {
                            it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                        } <= 1)
                else -> name.isBlank() && outputPods && outputs.size == 1
            }
        }
        if (sco) module.log(Log.INFO, TAG, "SCO request: addressKnown=${address != null} " +
            "namedPods=${name.contains("AirPods", true)} a2dpPorts=${outputs.size} matched=${target != null}")
        synchronized(lock) {
            if (generation != selection.get() || communication?.caller != caller) return false
            val current = active
            if (current != null && current.caller != caller) {
                if (!prepare || !eligible(app, module, caller)) return false
                stop(current)
            }
            val call = mediaCall
            if (call?.caller == caller) {
                if (sco && target != null && target.id == call.port && address != null &&
                    address.equals(target.address, true) && mediaPort(audio) == call.port &&
                    eligible(app, module, caller)
                ) {
                    Log.i(TAG, "Keeping selected AirPods media port ${call.port} without SCO")
                    return true
                }
                if (request != null && request != 0) {
                    mediaCall = null
                    active?.takeIf { it.caller == caller }?.let(::stop)
                }
                return false
            }
            val ready = target != null && (prepare || canRouteSelection(audio, target, address))
            // Once Android accepts SCO, a late render mix can send voice to a
            // suspended A2DP device. Only retry on a new explicit selection.
            if ((!prepare && !sco) || target == null || !eligible(app, module, caller)) {
                if (sco) Log.i(TAG, "SCO retained uid=${caller.uid} matchingA2dp=${target != null}")
                active?.let(::stop)
                return false
            }
            if (!ready) {
                active?.let(::stop)
                Log.i(TAG, "SCO retained: A2DP destination not verified")
                return false
            }
            if (active?.deviceId != target.id) {
                active?.let(::stop)
                active = Route(caller, target.id, register(app, audio, caller.uid, target))
                monitor(checkNotNull(active), module, app, audio)
            }
            val route = checkNotNull(active)
            if (prepare) return false
            // Returning true consumes the original Binder call. A watcher cannot
            // replay it with the original caller identity after a timeout.
            val result = playback(audio, caller, target.id)
            if (result == Playback.MATCHED && generation == selection.get()) {
                route.waitingUntil = 0L
                Log.i(TAG, "VoIP playback confirmed on AirPods A2DP")
                return true
            }
            Log.i(TAG, "Forwarding original SCO request to Android: playback=$result")
            stop(route)
            val mode = communication
            if (mode != null && mode.caller == caller && address != null &&
                address.equals(target.address, true) && result != Playback.OTHER &&
                android.os.SystemClock.elapsedRealtime() <= mode.expiresAt
            ) {
                watchStartupFallback(module, app, audio, mode, generation, address)
            }
            return false
        }
    }

    // Some clients clear the initial SCO override a few seconds into startup.
    // Never consume the clear or force another SCO connection. Only try the
    // calling UID's render mix once Android has restored the same media device.
    private fun watchStartupFallback(
        module: XposedModule, app: Context, audio: AudioManager, mode: ModeRequest,
        generation: Long, address: String
    ) {
        val deadline = android.os.SystemClock.elapsedRealtime() + 12_000L
        fun current() = generation == selection.get() && communication === mode
        handler.postDelayed(object : Runnable {
            var sawSco = false

            override fun run() {
                if (!current()) return
                if (android.os.SystemClock.elapsedRealtime() >= deadline) {
                    Log.i(TAG, "Startup check ended without A2DP recovery, sawSco=$sawSco")
                    return
                }
                try {
                    if (!eligible(app, module, mode.caller)) return
                    val output = audio.communicationDevice
                    when (output?.type) {
                        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> {
                            if (!address.equals(output.address, true)) return
                            sawSco = true
                        }
                        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> if (sawSco) {
                            val target = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).singleOrNull {
                                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP && address.equals(it.address, true)
                            }
                            if (target != null && mediaPort(audio) == target.id &&
                                playback(audio, mode.caller, target.id) == Playback.EARPIECE
                            ) {
                                synchronized(lock) {
                                    if (!current() || active != null) return
                                    val route = Route(mode.caller, target.id, register(app, audio, mode.caller.uid, target))
                                    if (!current()) return stop(route)
                                    active = route
                                    Log.i(TAG, "SCO fell back to earpiece, checking A2DP port ${target.id}")
                                    monitor(route, module, app, audio)
                                }
                                return
                            }
                        }
                        null -> Unit
                        else -> return
                    }
                    handler.postDelayed(this, 250L)
                } catch (e: Throwable) {
                    Log.w(TAG, "Startup route check failed, retaining Android routing", e)
                }
            }
        }, 250L)
    }

    private fun monitor(route: Route, module: XposedModule, app: Context, audio: AudioManager) {
        val caller = route.caller
        Log.i(TAG, "Requested VoIP A2DP playback")
        handler.postDelayed(object : Runnable {
            override fun run() {
                val keep = runCatching {
                    val target = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                        .firstOrNull { it.id == route.deviceId }
                    target != null && eligible(app, module, caller)
                }.getOrDefault(false)
                synchronized(lock) {
                    if (active !== route) return
                    if (!keep) return stop(route)
                    if (route.waitingUntil != 0L) {
                        when (playback(audio, caller, route.deviceId)) {
                            Playback.MATCHED -> {
                                module.log(Log.INFO, TAG, "First VoIP player confirmed on AirPods A2DP")
                                route.waitingUntil = 0L
                            }
                            Playback.OTHER -> return stop(route)
                            Playback.EARPIECE, Playback.WAITING -> if (android.os.SystemClock.elapsedRealtime() >= route.waitingUntil) {
                                module.log(Log.WARN, TAG, "VoIP startup timed out, releasing media policy")
                                return stop(route)
                            }
                        }
                    }
                    handler.postDelayed(this, 250)
                }
            }
        }, 250)
    }

    private fun stop(route: Route) {
        active = null
        runCatching { route.release() }
            .onSuccess { Log.i(TAG, "VoIP route released") }
            .onFailure { Log.w(TAG, "VoIP release failed", it) }
    }

    private fun register(app: Context, audio: AudioManager, uid: Int, device: AudioDeviceInfo): () -> Unit {
        fun type(name: String) = Class.forName("android.media.audiopolicy.$name")
        val rule = type("AudioMixingRule")
        val mix = type("AudioMix")
        val policy = type("AudioPolicy")
        val rules = type("AudioMixingRule\$Builder").getConstructor().newInstance()
        val attrs = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION).build()
        rules.javaClass.getMethod("addRule", AudioAttributes::class.java, Integer.TYPE)
            .invoke(rules, attrs, rule.getField("RULE_MATCH_ATTRIBUTE_USAGE").getInt(null))
        rules.javaClass.getMethod("addMixRule", Integer.TYPE, Any::class.java)
            .invoke(rules, rule.getField("RULE_MATCH_UID").getInt(null), uid)
        val builder = type("AudioMix\$Builder").getConstructor(rule)
            .newInstance(rules.javaClass.getMethod("build").invoke(rules))
        builder.javaClass.getMethod("setRouteFlags", Integer.TYPE)
            .invoke(builder, mix.getField("ROUTE_FLAG_RENDER").getInt(null))
        builder.javaClass.getMethod("setDevice", AudioDeviceInfo::class.java).invoke(builder, device)
        val config = type("AudioPolicy\$Builder").getConstructor(Context::class.java).newInstance(app)
        config.javaClass.getMethod("addMix", mix).invoke(config, builder.javaClass.getMethod("build").invoke(builder))
        val instance = config.javaClass.getMethod("build").invoke(config)
        val remove = AudioManager::class.java.getMethod("unregisterAudioPolicy", policy)
        val status = AudioManager::class.java.getMethod("registerAudioPolicy", policy).invoke(audio, instance)
        check(status == 0) { "VoIP render registration failed ($status)" }
        return { remove.invoke(audio, instance) }
    }
}
