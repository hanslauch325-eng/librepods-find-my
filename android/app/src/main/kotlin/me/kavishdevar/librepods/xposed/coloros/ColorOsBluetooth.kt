// GPL-3.0 – ColorOS integration adapted from nicochanyo/sonypods-coloros.
package me.kavishdevar.librepods.xposed.coloros

import android.bluetooth.BluetoothDevice
import android.content.SharedPreferences
import android.util.Log
import io.github.libxposed.api.XposedModule
import org.json.JSONObject
import java.lang.reflect.Method

internal fun SharedPreferences.knowsAirPods(address: String?): Boolean =
    !address.isNullOrBlank() && getString(KNOWN_AIRPODS, null)?.split(',')
        ?.any { it.equals(address, ignoreCase = true) } == true

internal object ColorOsBluetooth {
    private const val MANAGER = "com.oplus.bluetooth.feature.airpods.AirPodsManager"
    private const val REMOTE_EXT = "com.oplus.bluetooth.btservice.OplusRemoteDevicesExtImpl"
    private const val FEATURE_HELPER = "com.oplus.bluetooth.utils.OplusBtFeatureConfigHelper"
    private const val ADAPTER_ENHANCER = "com.oplus.bluetooth.btservice.AdapterServiceEnhancer"
    private const val CACHE = "com.oplus.bluetooth.common.OplusFeatureCache"

    private const val FEAT_BATTERY = 0x0001
    private const val FEAT_ANC = 0x0004
    private const val FEAT_SPEAK_TO_CHAT = 0x0010
    private const val FEAT_OPLUS_SPEAK_TO_CHAT = 0x0020
    private const val FEAT_MODE_OFF = 0x0200
    private const val FEAT_MODE_TRANSPARENT = 0x0400
    private const val FEAT_WEAR_DETECT = 0x0800
    private const val FEAT_EAR_STATUS = 0x1000
    private const val FEAT_ONE_POD_NC = 0x2000

    private const val FULL_FEATURE_MASK =
        FEAT_BATTERY or FEAT_ANC or FEAT_MODE_OFF or FEAT_MODE_TRANSPARENT or
            FEAT_SPEAK_TO_CHAT or FEAT_WEAR_DETECT or FEAT_ONE_POD_NC

    private val installed = mutableSetOf<Method>()
    @Volatile private var mainPrefs: SharedPreferences? = null

    @Synchronized
    fun install(module: XposedModule, loader: ClassLoader) {
        runCatching {
            val prefs = module.getRemotePreferences(PREFS)
            mainPrefs = module.getRemotePreferences("me.kavishdevar.librepods")
            installSystemBatteryLevel(module, loader, prefs)
            if (attach(module, loader, prefs)) return
            resolveFromCache(module, loader, prefs)
            val cache = loader.loadClass(CACHE)
            for (method in cache.declaredMethods.filter { it.name == "set" && it.parameterCount >= 1 }) {
                if (method in installed) continue
                module.hook(method).intercept { chain ->
                    val impl = chain.args.firstOrNull()
                    val extLoader = impl?.javaClass?.classLoader
                    if (extLoader != null && extLoader !== loader) {
                        runCatching { attach(module, extLoader, prefs) }
                            .onFailure { Log.w(TAG, "ColorOS extension unavailable", it) }
                    }
                    chain.proceed()
                }
                installed.add(method)
            }
        }.onFailure { Log.d(TAG, "No compatible ColorOS Bluetooth extension", it) }
    }

    private fun resolveFromCache(module: XposedModule, loader: ClassLoader, prefs: SharedPreferences) {
        runCatching {
            val cache = loader.loadClass(CACHE)
            val get = cache.methods.firstOrNull { it.name == "get" && it.parameterCount == 1 } ?: return
            for (ifaceName in listOf(
                "com.oplus.bluetooth.common.interfaces.IOplusRemoteDevice",
                "com.oplus.bluetooth.common.interfaces.IOplusExtendFeature"
            )) {
                val defaultObj = runCatching { loader.loadClass(ifaceName).getField("DEFAULT").get(null) }
                    .getOrNull() ?: continue
                val resolved = runCatching { get.invoke(null, defaultObj) }.getOrNull() ?: continue
                val extLoader = resolved.javaClass.classLoader ?: continue
                if (attach(module, extLoader, prefs)) return
            }
        }.onFailure { Log.d(TAG, "OplusFeatureCache lookup skipped", it) }
    }

    private fun installFeatureConfigHelper(module: XposedModule, loader: ClassLoader, prefs: SharedPreferences): Int {
        val helper = runCatching { loader.loadClass(FEATURE_HELPER) }.getOrNull() ?: return 0
        var count = 0
        for (method in helper.declaredMethods) {
            if (method.name != "hasAirpodsFeature" || method.parameterCount != 0) continue
            if (method.returnType != java.lang.Boolean.TYPE) continue
            if (method in installed) continue
            module.hook(method).intercept { chain ->
                if (isEnabled(prefs)) true else chain.proceed()
            }
            installed.add(method)
            count++
            Log.i(TAG, "Hooked OplusBtFeatureConfigHelper.hasAirpodsFeature() -> native ColorOS AirPods enabled")
        }
        return count
    }

    @Synchronized
    private fun attach(module: XposedModule, loader: ClassLoader, prefs: SharedPreferences): Boolean {
        installFeatureConfigHelper(module, loader, prefs)
        installAbsoluteVolumeHooks(module, loader, prefs)
        val manager = runCatching { loader.loadClass(MANAGER) }.getOrNull()
        val remoteExt = runCatching { loader.loadClass(REMOTE_EXT) }.getOrNull()
        if (manager == null && remoteExt == null) return false

        var hooked = 0
        if (manager != null) {
            hooked += hookTargetClass(module, manager, prefs, includeIdentify = true)
        }
        if (remoteExt != null) {
            hooked += hookTargetClass(module, remoteExt, prefs, includeIdentify = false)
        }
        if (hooked > 0) {
            Log.i(TAG, "ColorOS AirPods Bluetooth hooks installed ($hooked methods)")
        }
        return hooked > 0
    }

    /**
     * Authorizes LibrePods and My Devices to call ColorOS's per-device Absolute Volume APIs
     * (`OplusBluetoothDevice.isAbsoluteVolumeOn` / `setAbsoluteVolumeOn` / `isSupportAbsoluteVolume`),
     * which `AdapterServiceEnhancer` otherwise rejects with `com.oplus.permission.safe.SECURITY`.
     * Also falls back to `bluetooth_abs_whilelist_map` SharedPreferences when the AirPods are
     * currently disconnected so reading/saving the toggle works offline too.
     */
    private fun installAbsoluteVolumeHooks(
        module: XposedModule,
        loader: ClassLoader,
        prefs: SharedPreferences
    ) {
        val enhancer = runCatching { loader.loadClass(ADAPTER_ENHANCER) }.getOrNull() ?: return
        val extField = runCatching {
            enhancer.getDeclaredField("mAdapterServiceExtImpl").apply { isAccessible = true }
        }.getOrNull() ?: return

        fun adapterContext(): android.content.Context? = runCatching {
            val svcCls = loader.loadClass("com.android.bluetooth.btservice.AdapterService")
            svcCls.getMethod("deprecatedGetAdapterService").invoke(null) as? android.content.Context
        }.getOrNull()

        fun isAuthorizedCaller(): Boolean {
            val uid = android.os.Binder.getCallingUid()
            val ctx = adapterContext() ?: return false
            val pkgs = runCatching { ctx.packageManager.getPackagesForUid(uid) }.getOrNull() ?: return false
            return pkgs.any { it == "me.kavishdevar.librepods" || it == MY_DEVICES }
        }

        fun absPrefs(): SharedPreferences? = runCatching {
            adapterContext()?.getSharedPreferences("bluetooth_abs_whilelist_map", 0)
        }.getOrNull()

        var hooked = 0
        for (method in enhancer.declaredMethods) {
            if (method in installed) continue
            when {
                method.name == "isSupportAbsoluteVolume" && method.parameterCount == 1 -> {
                    module.hook(method).intercept { chain ->
                        if (!isEnabled(prefs) || !isAuthorizedCaller()) return@intercept chain.proceed()
                        val device = chain.args.firstOrNull() as? BluetoothDevice ?: return@intercept false
                        val ext = extField.get(null)
                        val live = if (ext != null) {
                            runCatching {
                                ext.javaClass.getMethod("isSupportAbsoluteVolume", BluetoothDevice::class.java)
                                    .invoke(ext, device) as? Boolean ?: false
                            }.getOrDefault(false)
                        } else false
                        live || isKnown(prefs, device) || absPrefs()?.contains(device.address) == true
                    }
                    installed.add(method)
                    hooked++
                }
                method.name == "isAbsoluteVolumeOn" && method.parameterCount == 1 -> {
                    module.hook(method).intercept { chain ->
                        if (!isEnabled(prefs) || !isAuthorizedCaller()) return@intercept chain.proceed()
                        val device = chain.args.firstOrNull() as? BluetoothDevice ?: return@intercept false
                        val ext = extField.get(null)
                        val live = if (ext != null) {
                            runCatching {
                                ext.javaClass.getMethod("isAbsoluteVolumeOn", BluetoothDevice::class.java)
                                    .invoke(ext, device) as? Boolean ?: false
                            }.getOrDefault(false)
                        } else false
                        if (live) return@intercept true
                        // When AirPods are not currently connected via AVRCP, fall back to the persisted map.
                        val connectedSupport = if (ext != null) {
                            runCatching {
                                ext.javaClass.getMethod("isSupportAbsoluteVolume", BluetoothDevice::class.java)
                                    .invoke(ext, device) as? Boolean ?: false
                            }.getOrDefault(false)
                        } else false
                        if (connectedSupport) false else (absPrefs()?.getBoolean(device.address, false) == true)
                    }
                    installed.add(method)
                    hooked++
                }
                method.name == "setAbsoluteVolumeOn" && method.parameterCount == 2 -> {
                    module.hook(method).intercept { chain ->
                        if (!isEnabled(prefs) || !isAuthorizedCaller()) return@intercept chain.proceed()
                        val device = chain.args.getOrNull(0) as? BluetoothDevice ?: return@intercept false
                        val enabled = chain.args.getOrNull(1) as? Boolean ?: return@intercept false
                        val ext = extField.get(null)
                        val appliedLive = if (ext != null) {
                            runCatching {
                                ext.javaClass.getMethod(
                                    "setAbsoluteVolumeOn",
                                    BluetoothDevice::class.java,
                                    java.lang.Boolean.TYPE
                                ).invoke(ext, device, enabled) as? Boolean ?: false
                            }.getOrDefault(false)
                        } else false
                        if (appliedLive) {
                            Log.i(TAG, "AdapterServiceEnhancer.setAbsoluteVolumeOn(${device.address}, $enabled) applied live")
                            return@intercept true
                        }
                        // Persist offline into ColorOS's bluetooth_abs_whilelist_map so it applies on next connect.
                        val sp = absPrefs() ?: return@intercept false
                        val userSet = LinkedHashSet(sp.getStringSet("user_config_dynamic_abs_devices", emptySet()).orEmpty())
                        userSet.add(device.address)
                        sp.edit()
                            .putBoolean(device.address, enabled)
                            .putStringSet("user_config_dynamic_abs_devices", userSet)
                            .apply()
                        Log.i(TAG, "Persisted bluetooth_abs_whilelist_map[${device.address}]=$enabled (offline)")
                        true
                    }
                    installed.add(method)
                    hooked++
                }
            }
        }
        if (hooked > 0) {
            Log.i(TAG, "Hooked AdapterServiceEnhancer Absolute Volume bridge ($hooked methods)")
        }
    }

    private fun hookTargetClass(
        module: XposedModule,
        cls: Class<*>,
        prefs: SharedPreferences,
        includeIdentify: Boolean
    ): Int {
        var count = 0
        for (method in cls.declaredMethods) {
            if (method in installed) continue
            val hasDevice = method.parameterTypes.any { BluetoothDevice::class.java.isAssignableFrom(it) }
            if (!hasDevice) continue
            when {
                includeIdentify && method.name in setOf("isAirPodsDevice", "checkIsAirpodsDevice") &&
                    method.returnType == java.lang.Boolean.TYPE -> {
                    installIdentify(module, method, prefs)
                    count++
                }
                // Prevent ColorOS's built-in L2CAP client from fighting LibrePods for the AACP channel
                // while still keeping ColorOS's full native AirPods UI/metadata pipeline active.
                includeIdentify && method.name == "connectToAirPodsSocket" -> {
                    module.hook(method).intercept { chain ->
                        val device = chain.args.filterIsInstance<BluetoothDevice>().firstOrNull()
                        if (runCatching { isKnown(prefs, device) }.getOrDefault(false)) {
                            Log.d(TAG, "Skipped ColorOS competing L2CAP socket for LibrePods-managed AirPods")
                            if (method.returnType == java.lang.Boolean.TYPE) true else null
                        } else {
                            chain.proceed()
                        }
                    }
                    installed.add(method)
                    count++
                }
                method.name == "getBatteryInfo" && method.returnType == IntArray::class.java -> {
                    installBattery(module, method, prefs)
                    count++
                }
                method.name == "getDeviceExtendFeatureMask" && method.returnType == Int::class.javaPrimitiveType -> {
                    installFeatureMask(module, method, prefs)
                    count++
                }
                method.name == "getExtendFeatureStatus" && method.returnType == Int::class.javaPrimitiveType -> {
                    installFeatureRead(module, method, prefs)
                    count++
                }
                method.name == "setExtendFeatureStatus" -> {
                    installFeatureWrite(module, method, prefs)
                    count++
                }
                method.name == "getNoiseMode" && method.returnType == Int::class.javaPrimitiveType -> {
                    installNoiseRead(module, method, prefs)
                    count++
                }
                method.name == "setNoiseMode" -> {
                    installNoiseWrite(module, method, prefs)
                    count++
                }
                method.name == "setConversationAwareStatus" -> {
                    installConversationWrite(module, method, prefs)
                    count++
                }
            }
        }
        return count
    }

    private fun isEnabled(prefs: SharedPreferences): Boolean =
        runCatching {
            (mainPrefs?.getBoolean("vendor_id_hook", false) == true) &&
                prefs.getBoolean(COLOROS_ENABLED, true)
        }.getOrDefault(false)

    private fun state(
        prefs: SharedPreferences,
        device: BluetoothDevice?,
        requireConnected: Boolean = true
    ): ColorOsPodsState? {
        if (!isEnabled(prefs)) return null
        val address = device?.address ?: return null
        return runCatching {
            val raw = prefs.getString(LIVE_STATE, null) ?: return null
            val json = JSONObject(raw)
            val time = json.optLong("time", 0L)
            if (time > 0L && System.currentTimeMillis() - time !in 0L..TTL) return null
            val decoded = ColorOsPodsState.decode(json)
            decoded.takeIf {
                (!requireConnected || it.isConnected) && it.macAddress.equals(address, true)
            }
        }.getOrNull()
    }

    private fun isKnown(prefs: SharedPreferences, device: BluetoothDevice?): Boolean =
        isEnabled(prefs) && (state(prefs, device, requireConnected = false) != null || prefs.knowsAirPods(device?.address))

    private fun installIdentify(module: XposedModule, method: Method, prefs: SharedPreferences) {
        module.hook(method).intercept { chain ->
            val original = chain.proceed()
            val device = chain.args.filterIsInstance<BluetoothDevice>().firstOrNull()
            if (runCatching { isKnown(prefs, device) }.getOrDefault(false)) true else original
        }
        installed.add(method)
    }

    private fun installBattery(module: XposedModule, method: Method, prefs: SharedPreferences) {
        module.hook(method).intercept { chain ->
            val device = chain.args.filterIsInstance<BluetoothDevice>().firstOrNull()
            // Allow BLE-only battery snapshots when the lid opens before AACP finishes connecting.
            val live = state(prefs, device, requireConnected = false)
            if (live != null && listOf(live.leftBattery, live.rightBattery, live.caseBattery).any { it in 1..100 }) {
                live.batteries()
            } else {
                chain.proceed()
            }
        }
        installed.add(method)
    }

    private fun installFeatureMask(module: XposedModule, method: Method, prefs: SharedPreferences) {
        module.hook(method).intercept { chain ->
            val original = (chain.proceed() as? Int) ?: 0
            val device = chain.args.filterIsInstance<BluetoothDevice>().firstOrNull()
            if (isKnown(prefs, device)) {
                val base = if (original > 0) original else 0
                base or FULL_FEATURE_MASK
            } else {
                original
            }
        }
        installed.add(method)
    }

    private fun installFeatureRead(module: XposedModule, method: Method, prefs: SharedPreferences) {
        module.hook(method).intercept { chain ->
            val device = chain.args.filterIsInstance<BluetoothDevice>().firstOrNull()
            val feature = chain.args.filterIsInstance<Int>().lastOrNull() ?: return@intercept chain.proceed()
            val live = state(prefs, device) ?: return@intercept chain.proceed()
            when (feature) {
                FEAT_ANC -> live.colorOsNoiseMode
                FEAT_SPEAK_TO_CHAT, FEAT_OPLUS_SPEAK_TO_CHAT -> if (live.conversationAwareness) 1 else 0
                FEAT_WEAR_DETECT -> if (live.earDetection) 1 else 0
                FEAT_EAR_STATUS -> 0
                FEAT_ONE_POD_NC -> 1
                else -> chain.proceed()
            }
        }
        installed.add(method)
    }

    @Volatile private var lastBroadcastBattery = -1
    private var batteryListenerInstalled = false

    private fun installSystemBatteryLevel(module: XposedModule, loader: ClassLoader, prefs: SharedPreferences) {
        for (clsName in listOf(
            "com.android.bluetooth.btservice.AdapterService",
            "com.android.bluetooth.btservice.RemoteDevices"
        )) {
            runCatching {
                val cls = loader.loadClass(clsName)
                for (method in cls.declaredMethods) {
                    if (method.name != "getBatteryLevel" || method.returnType != Int::class.javaPrimitiveType) continue
                    if (method in installed) continue
                    val hasDev = method.parameterTypes.any { BluetoothDevice::class.java.isAssignableFrom(it) }
                    if (!hasDev) continue
                    module.hook(method).intercept { chain ->
                        val original = (chain.proceed() as? Int) ?: -1
                        if (original in 1..100) return@intercept original
                        val dev = chain.args.filterIsInstance<BluetoothDevice>().firstOrNull()
                        val live = state(prefs, dev) ?: return@intercept original
                        val valid = listOf(live.leftBattery, live.rightBattery).filter { it in 1..100 }
                        val level = if (valid.isNotEmpty()) valid.min() else live.caseBattery.takeIf { it in 1..100 } ?: -1
                        if (level in 1..100) level else original
                    }
                    installed.add(method)
                    Log.i(TAG, "Hooked $clsName.getBatteryLevel for system-wide AirPods battery")
                }
            }
        }
        if (!batteryListenerInstalled) {
            batteryListenerInstalled = true
            prefs.registerOnSharedPreferenceChangeListener { _, key ->
                if (key != LIVE_STATE) return@registerOnSharedPreferenceChangeListener
                runCatching {
                    val raw = prefs.getString(LIVE_STATE, null) ?: return@runCatching
                    val live = ColorOsPodsState.decode(JSONObject(raw))
                    if (!live.isConnected) return@runCatching
                    val valid = listOf(live.leftBattery, live.rightBattery).filter { it in 1..100 }
                    val level = if (valid.isNotEmpty()) valid.min() else live.caseBattery.takeIf { it in 1..100 } ?: -1
                    if (level !in 1..100 || level == lastBroadcastBattery) return@runCatching
                    lastBroadcastBattery = level
                    val app = Class.forName("android.app.ActivityThread")
                        .getMethod("currentApplication")
                        .invoke(null) as? android.app.Application ?: return@runCatching
                    val adapter = app.getSystemService(android.bluetooth.BluetoothManager::class.java)?.adapter ?: return@runCatching
                    val btDevice = adapter.getRemoteDevice(live.macAddress)
                    val intent = android.content.Intent("android.bluetooth.device.action.BATTERY_LEVEL_CHANGED")
                        .putExtra(BluetoothDevice.EXTRA_DEVICE, btDevice)
                        .putExtra("android.bluetooth.device.extra.BATTERY_LEVEL", level)
                        .addFlags(android.content.Intent.FLAG_RECEIVER_REGISTERED_ONLY)
                    app.sendBroadcast(intent, android.Manifest.permission.BLUETOOTH_CONNECT)
                }
            }
        }
    }

    private fun sendCommand(mac: String, kind: String, value: Int) {
        runCatching {
            val app = Class.forName("android.app.ActivityThread")
                .getMethod("currentApplication")
                .invoke(null) as android.app.Application
            val intent = android.content.Intent(ACTION_COLOROS_CONTROL)
                .setPackage("me.kavishdevar.librepods")
                .putExtra("mac", mac)
                .putExtra("kind", kind)
                .putExtra("value", value)
            app.sendColorOsControl(intent)
            Log.i(TAG, "Broadcast ColorOS control $kind=$value for $mac")
        }.onFailure { Log.w(TAG, "Could not broadcast ColorOS $kind command", it) }
    }

    private fun installFeatureWrite(module: XposedModule, method: Method, prefs: SharedPreferences) {
        module.hook(method).intercept { chain ->
            val device = chain.args.filterIsInstance<BluetoothDevice>().firstOrNull()
            val ints = chain.args.filterIsInstance<Int>()
            val feature = ints.getOrNull(0)
            val requested = ints.getOrNull(1)
            val live = state(prefs, device)
            if (live == null || feature == null || requested == null) return@intercept chain.proceed()
            // Ignore internal com.android.bluetooth self-calls (e.g. ColorOS AirPodsManager
            // restoring a cached preset on connection). Real user changes arrive over Binder IPC
            // from Settings, MyDevices, or SystemUI (callingUid != myUid).
            if (android.os.Binder.getCallingUid() == android.os.Process.myUid()) {
                Log.d(TAG, "Ignoring internal ColorOS preset write feature=0x${feature.toString(16)} val=$requested")
                return@intercept if (method.returnType == java.lang.Boolean.TYPE) true else chain.proceed()
            }
            when (feature) {
                FEAT_ANC -> {
                    val mode = when (requested) {
                        1, 2, 3, 4 -> requested
                        else -> return@intercept chain.proceed()
                    }
                    sendCommand(live.macAddress, "anc", mode)
                }
                FEAT_SPEAK_TO_CHAT, FEAT_OPLUS_SPEAK_TO_CHAT -> {
                    // Apple/ColorOS AACP uses 1 = ON, 2 = OFF (and 0 = OFF). Never treat 2 as ON!
                    sendCommand(live.macAddress, "ca", if (requested == 1) 1 else 0)
                }
                FEAT_WEAR_DETECT -> {
                    sendCommand(live.macAddress, "ear", if (requested == 1) 1 else 0)
                }
                else -> return@intercept chain.proceed()
            }
            if (method.returnType == java.lang.Boolean.TYPE) true else chain.proceed()
        }
        installed.add(method)
    }

    private fun installNoiseRead(module: XposedModule, method: Method, prefs: SharedPreferences) {
        module.hook(method).intercept { chain ->
            val device = chain.args.filterIsInstance<BluetoothDevice>().firstOrNull()
            state(prefs, device)?.colorOsNoiseMode ?: chain.proceed()
        }
        installed.add(method)
    }

    private fun installNoiseWrite(module: XposedModule, method: Method, prefs: SharedPreferences) {
        module.hook(method).intercept { chain ->
            val device = chain.args.filterIsInstance<BluetoothDevice>().firstOrNull()
            val requested = chain.args.filterIsInstance<Int>().lastOrNull()
            val live = state(prefs, device)
            if (live == null || requested !in 1..4) return@intercept chain.proceed()
            if (android.os.Binder.getCallingUid() == android.os.Process.myUid()) {
                Log.d(TAG, "Ignoring internal ColorOS preset noise mode=$requested on connect")
                return@intercept if (method.returnType == java.lang.Boolean.TYPE) true else chain.proceed()
            }
            sendCommand(live.macAddress, "anc", requested!!)
            if (method.returnType == java.lang.Boolean.TYPE) true else chain.proceed()
        }
        installed.add(method)
    }

    private fun installConversationWrite(module: XposedModule, method: Method, prefs: SharedPreferences) {
        module.hook(method).intercept { chain ->
            val device = chain.args.filterIsInstance<BluetoothDevice>().firstOrNull()
            val live = state(prefs, device) ?: return@intercept chain.proceed()
            if (android.os.Binder.getCallingUid() == android.os.Process.myUid()) {
                Log.d(TAG, "Ignoring internal ColorOS preset setConversationAwareStatus on connect")
                return@intercept if (method.returnType == java.lang.Boolean.TYPE) true else chain.proceed()
            }
            // Apple/ColorOS uses 1 = ON, 2 = OFF for integer status arguments.
            val enabled = chain.args.filterIsInstance<Boolean>().lastOrNull()
                ?: (chain.args.filterIsInstance<Int>().lastOrNull()?.let { it == 1 })
                ?: return@intercept chain.proceed()
            sendCommand(live.macAddress, "ca", if (enabled) 1 else 0)
            if (method.returnType == java.lang.Boolean.TYPE) true else chain.proceed()
        }
        installed.add(method)
    }
}
