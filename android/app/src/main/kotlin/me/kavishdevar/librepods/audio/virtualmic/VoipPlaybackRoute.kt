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

/** Prepare the calling UID before its player starts. Only suppress SCO for verified A2DP playback. */
@SuppressLint("PrivateApi", "MissingPermission")
internal object VoipPlaybackRoute {
    private const val TAG = "LibrePodsVoipRoute"
    private data class Caller(val uid: Int, val pid: Int)
    private data class Route(val caller: Caller, val deviceId: Int, val release: () -> Unit)
    private val lock = Any()
    private var active: Route? = null
    private data class ModeRequest(val caller: Caller, val expiresAt: Long)
    @Volatile private var communication: ModeRequest? = null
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
            val mode = service.getDeclaredMethod("setMode", Integer.TYPE, IBinder::class.java, String::class.java)
            module.hook(mode).intercept { chain ->
                val caller = Caller(Binder.getCallingUid(), Binder.getCallingPid())
                val requested = chain.args[0] as Int
                val result = chain.proceed()
                if (requested == AudioManager.MODE_IN_COMMUNICATION) {
                    val first = communication?.caller != caller
                    communication = ModeRequest(caller, android.os.SystemClock.elapsedRealtime() + 1500L)
                    if (first && caller.uid >= 10000) {
                        val token = Binder.clearCallingIdentity()
                        try {
                            selectRoute(module, caller, null, prepare = true)
                        } catch (e: Throwable) {
                            Log.w(TAG, "Leaving default VoIP output in place", e.cause ?: e)
                        } finally {
                            Binder.restoreCallingIdentity(token)
                        }
                    }
                } else if (communication?.caller == caller || requested != AudioManager.MODE_NORMAL) {
                    communication = null
                }
                result
            }
            for (select in selections) module.hook(select).intercept { chain ->
                val caller = Caller(Binder.getCallingUid(), Binder.getCallingPid())
                val request = chain.args[1]
                val handled = if (caller.uid < 10000 || caller != communication?.caller) false else {
                    val identity = Binder.clearCallingIdentity()
                    try {
                        selectRoute(module, caller, request)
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
        } catch (e: Throwable) {
            module.log(Log.WARN, TAG, "VoIP playback hooks unavailable: ${e.javaClass.simpleName}")
        }
    }

    @Suppress("DEPRECATION")
    private fun eligible(app: Context, module: XposedModule, caller: Caller): Boolean {
        val prefs = module.getRemotePreferences(VirtualMicIpc.TARGET_PACKAGE)
        if (!prefs.getBoolean(VoipCapture.CENTRAL, false) ||
            !prefs.getBoolean(VirtualMicPrefs.KEY_ENABLED, false) ||
            !prefs.getBoolean(VirtualMicPrefs.KEY_SPOOF_CALL_MODE, false)) return false
        val phone = app.getSystemService(TelephonyManager::class.java) ?: return false
        val telecom = app.getSystemService(TelecomManager::class.java) ?: return false
        val audio = app.getSystemService(AudioManager::class.java) ?: return false
        val request = communication ?: return false
        // ColorOS can dispatch the SCO selection while setMode is still queued.
        val mode = audio.mode
        val pending = mode == AudioManager.MODE_NORMAL &&
            android.os.SystemClock.elapsedRealtime() < request.expiresAt
        return caller == request.caller && (mode == AudioManager.MODE_IN_COMMUNICATION || pending) &&
            phone.callState == TelephonyManager.CALL_STATE_IDLE && !telecom.isInCall &&
            app.packageManager.getPackagesForUid(caller.uid)?.let { packages ->
                packages.isNotEmpty() && packages.none { it == telecom.defaultDialerPackage || it == "com.android.phone" }
            } == true
    }

    private fun confirmed(audio: AudioManager, caller: Caller, id: Int): Boolean = runCatching {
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
        Log.i(TAG, "VoIP player ports=$ports expected=$id")
        ports.isNotEmpty() && ports.all { it == id }
    }.getOrElse {
        Log.w(TAG, "Playback route unverified, retaining Android routing", it)
        false
    }

    private fun selectRoute(module: XposedModule, caller: Caller, request: Any?, prepare: Boolean = false): Boolean {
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
        val target = if (prepare) {
            if (Build.VERSION.SDK_INT < 33 || !eligible(app, module, caller)) return false
            val media = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build()
            val device = audio.getAudioDevicesForAttributes(media).singleOrNull() ?: return false
            outputs.singleOrNull { it.id == device.id && it.productName.toString().contains("AirPods", true) }
        } else outputs.singleOrNull { output ->
            val outName = output.productName.toString().trim()
            val outAddress = usableAddress(output.address)
            val namedPods = name.contains("AirPods", true)
            val outputPods = outName.contains("AirPods", true)
            when {
                !sco -> false
                address != null && outAddress != null ->
                    address == outAddress && (namedPods || outputPods)
                namedPods -> name.equals(outName, true)
                else -> name.isBlank() && outputPods && outputs.size == 1
            }
        }
        if (sco) Log.i(TAG, "SCO request: addressKnown=${address != null} " +
            "namedPods=${name.contains("AirPods", true)} a2dpPorts=${outputs.size} matched=${target != null}")
        synchronized(lock) {
            val current = active
            if (current != null && current.caller != caller) return false
            if ((!prepare && !sco) || target == null || !eligible(app, module, caller)) {
                if (sco) Log.i(TAG, "SCO retained uid=${caller.uid} matchingA2dp=${target != null}")
                if (current != null) stop(current)
                return false
            }
            if (!prepare) {
                if (current?.deviceId == target.id && confirmed(audio, caller, target.id)) {
                    Log.i(TAG, "VoIP playing on AirPods, skipping SCO")
                    return true
                }
                if (current != null) stop(current)
                Log.i(TAG, "A2DP playback not confirmed; forwarding SCO to Android")
                return false
            }
            if (current?.deviceId == target.id) return false
            if (current != null) stop(current)
            val release = register(app, audio, caller.uid, target)
            val route = Route(caller, target.id, release)
            active = route
            Log.i(TAG, "Requested A2DP for VoIP uid=${caller.uid} port=${target.id}")
            handler.postDelayed(object : Runnable {
                override fun run() {
                    val keep = runCatching {
                        eligible(app, module, caller) &&
                            audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { it.id == target.id }
                    }.getOrDefault(false)
                    synchronized(lock) {
                        if (active !== route) return
                        if (keep) handler.postDelayed(this, 250) else stop(route)
                    }
                }
            }, 250)
            return false
        }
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
