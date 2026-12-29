// GPL-3.0 – ColorOS integration adapted from nicochanyo/sonypods-coloros.
package me.kavishdevar.librepods.xposed.coloros

import android.app.Activity
import android.bluetooth.BluetoothDevice
import android.content.SharedPreferences
import android.database.MatrixCursor
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import io.github.libxposed.api.XposedInterface.Chain
import io.github.libxposed.api.XposedModule
import org.json.JSONObject
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap

internal const val TAG = "LibrePodsHook"
internal const val MY_DEVICES = "com.heytap.mydevices"
internal const val HIDE_LAUNCHER_ICON = "hide_launcher_icon"
private const val LIBREPODS_PKG = "me.kavishdevar.librepods"
private const val VENDOR_ID_HOOK_KEY = "vendor_id_hook"

internal object ColorOsLauncherHide {
    fun installInLauncher(module: XposedModule, loader: ClassLoader) {
        runCatching {
            val prefs = module.getRemotePreferences(PREFS)
            val mainPrefs = module.getRemotePreferences(LIBREPODS_PKG)
            fun shouldHide(): Boolean =
                mainPrefs.getBoolean(VENDOR_ID_HOOK_KEY, false) &&
                    prefs.getBoolean(HIDE_LAUNCHER_ICON, false)
            val cls = loader.loadClass("android.content.pm.LauncherApps")
            val getList = cls.getDeclaredMethod(
                "getActivityList",
                String::class.java,
                android.os.UserHandle::class.java
            )
            module.hook(getList).intercept { chain ->
                val result = chain.proceed()
                if (!shouldHide()) return@intercept result
                @Suppress("UNCHECKED_CAST")
                val list = result as? List<android.content.pm.LauncherActivityInfo> ?: return@intercept result
                list.filterNot { info ->
                    runCatching { info.componentName?.packageName == LIBREPODS_PKG }.getOrDefault(false)
                }
            }
            val resolve = cls.getDeclaredMethod(
                "resolveActivity",
                android.content.Intent::class.java,
                android.os.UserHandle::class.java
            )
            module.hook(resolve).intercept { chain ->
                val result = chain.proceed()
                if (!shouldHide()) return@intercept result
                val info = result as? android.content.pm.LauncherActivityInfo ?: return@intercept result
                if (runCatching { info.componentName?.packageName == LIBREPODS_PKG }.getOrDefault(false)) {
                    null
                } else {
                    result
                }
            }
            Log.i(TAG, "Launcher icon hide hooks installed in com.android.launcher")
        }.onFailure { Log.w(TAG, "Failed to install launcher icon hide hooks", it) }
    }

    fun installInSystemServer(module: XposedModule, loader: ClassLoader) {
        runCatching {
            val prefs = module.getRemotePreferences(PREFS)
            val mainPrefs = module.getRemotePreferences(LIBREPODS_PKG)
            fun shouldHide(): Boolean =
                mainPrefs.getBoolean(VENDOR_ID_HOOK_KEY, false) &&
                    prefs.getBoolean(HIDE_LAUNCHER_ICON, false)
            val cls = loader.loadClass("com.android.server.pm.LauncherAppsService\$LauncherAppsImpl")
            for (m in cls.declaredMethods) {
                if (m.name == "shouldShowSyntheticActivity" || m.name == "isAppDetailsActivityEnabled") {
                    module.hook(m).intercept { chain ->
                        if (shouldHide()) {
                            val isLibrePods = chain.args.any { arg ->
                                arg == LIBREPODS_PKG ||
                                    (arg as? android.content.pm.ApplicationInfo)?.packageName == LIBREPODS_PKG
                            }
                            if (isLibrePods) return@intercept false
                        }
                        chain.proceed()
                    }
                } else if (m.name == "generateApplicationInfoForSyntheticActivity") {
                    module.hook(m).intercept { chain ->
                        if (shouldHide()) {
                            val isLibrePods = chain.args.any { arg ->
                                arg == LIBREPODS_PKG ||
                                    (arg as? android.content.pm.ApplicationInfo)?.packageName == LIBREPODS_PKG
                            }
                            if (isLibrePods) return@intercept null
                        }
                        chain.proceed()
                    }
                }
            }
            Log.i(TAG, "System-server synthetic launcher icon hide hooks installed")
        }.onFailure { Log.w(TAG, "Failed to install system_server launcher hide hooks", it) }
    }
}

internal object ColorOsHooks {
    // Keep listeners alive even if the SharedPreferences implementation uses weak references.
    private val hosts = ConcurrentHashMap<String, ColorOsHost>()
    private val packages = setOf(
        MY_DEVICES, "com.android.systemui", "com.oplus.melody", "com.heytap.accessory",
        "com.android.settings", "com.oplus.wirelesssettings"
    )

    fun install(module: XposedModule, pkg: String, loader: ClassLoader) {
        if (pkg == "com.android.bluetooth") {
            ColorOsBluetooth.install(module, loader)
            return
        }
        if (pkg == "com.android.launcher") {
            ColorOsLauncherHide.installInLauncher(module, loader)
            return
        }
        if (pkg !in packages) return
        runCatching {
            hosts.computeIfAbsent(pkg) { ColorOsHost(module, pkg, loader).apply { start() } }
        }.onFailure { Log.w(TAG, "ColorOS unavailable in $pkg", it) }
    }
}

internal class ColorOsHost(val module: XposedModule, val pkg: String, val loader: ClassLoader) {
    val main = Handler(Looper.getMainLooper())
    private val prefs = module.getRemotePreferences(PREFS)
    private val mainPrefs = module.getRemotePreferences(LIBREPODS_PKG)
    private var lastTime = 0L
    private var lastPopupTime = 0L
    @Volatile private var current: MockRequest? = null
    private val mainListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == VENDOR_ID_HOOK_KEY) {
            main.post { refresh() }
        }
    }
    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        when (key) {
            REQUEST, LIVE_STATE, COLOROS_ENABLED -> main.post { refresh() }
            WORKOUT_LIVE_STATE -> if (pkg == "com.android.systemui" &&
                android.app.Application.getProcessName() == pkg
            ) {
                main.post { workoutFluidCloud?.onWorkoutStateJson(prefs.getString(WORKOUT_LIVE_STATE, null)) }
            }
            POPUP_REQUEST -> when (pkg) {
                MY_DEVICES -> main.post { showNativePopup() }
                "com.android.systemui" -> if (android.app.Application.getProcessName() == pkg) {
                    main.post { wakeMyDevices() }
                }
            }
        }
    }
    private var capsule: ColorOsCapsule? = null
    private var sysUi: ColorOsSystemUi? = null
    private var workoutFluidCloud: ColorOsWorkoutFluidCloud? = null
    internal var nativePrefs: ColorOsNativeBluetoothPrefs? = null
    @Volatile internal var activeDiscoveryActivity: java.lang.ref.WeakReference<android.app.Activity>? = null
    @Volatile internal var lastDiscoveryLaunchedAt: Long = 0L
    @Volatile internal var lastDiscoveryShownAt: Long = 0L
    @Volatile internal var lastDiscoveryClosedAt: Long = 0L

    private fun showNativePopup(fromStart: Boolean = false) {
        val proc = android.app.Application.getProcessName() ?: return
        runCatching {
            val raw = prefs.getString(POPUP_REQUEST, null) ?: return
            val json = JSONObject(raw)
            val time = json.optLong("time", 0L)
            val now = System.currentTimeMillis()
            val maxAge = if (fromStart) 2_500L else 10_000L
            if (time == lastPopupTime || now - time !in 0L..maxAge) return
            val action = json.optString("action", "open")
            if (action == "close") {
                // AirpodsDiscoveryActivity runs in com.heytap.mydevices:ui, not the main process.
                if (!proc.startsWith(MY_DEVICES)) return
                lastPopupTime = time
                val lidClosed = json.optBoolean("lidClosed", false)
                lastDiscoveryClosedAt = if (lidClosed) 0L else now
                if (lidClosed || now - lastDiscoveryLaunchedAt >= 4_000L) lastDiscoveryLaunchedAt = 0L
                if (lidClosed || now - lastDiscoveryShownAt >= 4_000L) lastDiscoveryShownAt = 0L
                val act = activeDiscoveryActivity?.get() ?: return
                if (!act.isFinishing && !act.isDestroyed) {
                    runCatching {
                        act.javaClass.getDeclaredMethod("dismissDialog").apply { isAccessible = true }.invoke(act)
                    }
                    act.finish()
                    Log.i(TAG, "Dismissed native ColorOS AirpodsDiscoveryActivity in $proc")
                }
                return
            }
            if (proc != MY_DEVICES) return
            lastPopupTime = time
            if (now - lastDiscoveryLaunchedAt in 0L..12_000L || now - lastDiscoveryClosedAt in 0L..3_500L) {
                Log.d(TAG, "Skipping duplicate/rapid AirpodsDiscoveryActivity launch in $proc")
                return
            }
            val mac = json.optString("mac").takeIf { it.isNotBlank() } ?: return
            val model = json.optString("model", "AirPods Pro").ifBlank { "AirPods Pro" }
            val app = Class.forName("android.app.ActivityThread")
                .getMethod("currentApplication")
                .invoke(null) as? android.app.Application ?: return
            if (isDisplayLandscape(app)) {
                Log.i(TAG, "Skipping native AirpodsDiscoveryActivity launch in landscape")
                return
            }
            val adapter = app.getSystemService(android.bluetooth.BluetoothManager::class.java)?.adapter ?: return
            val btDevice = adapter.getRemoteDevice(mac)
            val intent = android.content.Intent("com.oplus.mydevices.AIRPODS_DISCOVERY")
                .setClassName(MY_DEVICES, "com.heytap.mydevices.plugin.airpods.ui.AirpodsDiscoveryActivity")
                .putExtra("bluetooth_device", btDevice)
                .putExtra("device_model", model)
                .putExtra("lp_origin", true)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP)
            lastDiscoveryLaunchedAt = now
            app.startActivity(intent)
            // The app process uses this acknowledgement to distinguish a hook which merely
            // exists from one which really handled the request. Without it the app-side
            // fallback was suppressed even when ColorOS ignored the request.
            prefs.edit().putLong(POPUP_LAUNCH_ACK, now).commit()
            Log.i(TAG, "Launched native ColorOS AirpodsDiscoveryActivity ($model)")
        }.onFailure { Log.w(TAG, "Failed to handle AirpodsDiscoveryActivity request", it) }
    }

    fun isEnabled(): Boolean = runCatching {
        mainPrefs.getBoolean(VENDOR_ID_HOOK_KEY, false) &&
            prefs.getBoolean(COLOROS_ENABLED, true)
    }.getOrDefault(false)

    fun isSettingsSavedToastEnabled(): Boolean =
        runCatching { prefs.getBoolean(SETTINGS_SAVED_TOAST_ENABLED, true) }.getOrDefault(true)

    fun active(): MockRequest? {
        if (!isEnabled()) return null
        return current?.takeIf {
            System.currentTimeMillis() - it.time in 0L..TTL
        }
    }

    private fun refresh() {
        runCatching {
            if (!isEnabled()) {
                current = null
                capsule?.hide()
                sysUi?.onLiveStateUpdated()
                workoutFluidCloud?.onWorkoutStateJson(JSONObject().put("active", false).toString())
                return
            }
            val liveJson = prefs.getString(LIVE_STATE, null)?.let(::JSONObject)
            val liveConnected = liveJson?.optBoolean("connected", false) == true
            val liveTime = liveJson?.optLong("time", 0L) ?: 0L
            val mockJson = prefs.getString(REQUEST, null)?.let(::JSONObject)
            val mockTime = mockJson?.optLong("time", 0L) ?: 0L
            val mockFresh = System.currentTimeMillis() - mockTime in 0L..TTL
            val persistent = if (mockFresh && !liveConnected) false else liveTime > mockTime
            val json = (if (persistent) liveJson else mockJson) ?: return
            val time = json.optLong("time", 0L)
            if (time == lastTime || System.currentTimeMillis() - time !in 0L..TTL) return
            val request = MockRequest(time, ColorOsPodsState.decode(json), persistent)
            lastTime = time
            current = request
            main.postDelayed({ if (current === request) current = null }, TTL)
            Log.i(TAG, "ColorOS ${if (persistent) "live state" else "mock"} received by $pkg")
            if (pkg == "com.android.systemui" && android.app.Application.getProcessName() == pkg) {
                wakeMyDevices()
                CompactPodsLayout.observe(main)
                sysUi?.onLiveStateUpdated()
            }
            nativePrefs?.onLiveStateUpdated()
            capsule?.show(request)
        }.onFailure { Log.w(TAG, "Cannot read ColorOS mock in $pkg", it) }
    }

    fun start() {
        when (pkg) {
            MY_DEVICES -> {
                installBatteryLevelHooks()
                ColorOsPanel(this).installRecognition()
                capsule = ColorOsCapsule(this).apply { install() }
            }
            "com.android.systemui" -> {
                installBatteryLevelHooks()
                systemUi()
            }
            "com.oplus.melody" -> melody()
            "com.heytap.accessory" -> accessory()
            "com.oplus.wirelesssettings" -> {
                installBatteryLevelHooks()
                ColorOsPanel(this).installRecognition()
                wireless()
            }
            // The existing KotlinModule controller owns Settings.updateIcon.
            "com.android.settings" -> return
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        mainPrefs.registerOnSharedPreferenceChangeListener(mainListener)
        main.post { refresh() }
        if (pkg == "com.android.systemui" && android.app.Application.getProcessName() == pkg) {
            main.post { workoutFluidCloud?.onWorkoutStateJson(prefs.getString(WORKOUT_LIVE_STATE, null)) }
        }
        if (pkg == MY_DEVICES) main.post { showNativePopup(fromStart = true) }
        Log.i(TAG, "ColorOS ready in $pkg")
    }

    private fun unifiedBattery(state: ColorOsPodsState): Int {
        val valid = listOf(state.leftBattery, state.rightBattery).filter { it in 1..100 }
        if (valid.isNotEmpty()) return valid.min()
        return state.caseBattery.takeIf { it in 1..100 } ?: -1
    }

    private fun installBatteryLevelHooks() {
        runCatching {
            val cachedCls = loader.loadClass("com.android.settingslib.bluetooth.CachedBluetoothDevice")
            val getAddr = cachedCls.getMethod("getAddress")
            val getBat = cachedCls.getMethod("getBatteryLevel")
            module.hook(getBat).intercept { chain ->
                val original = (chain.proceed() as? Int) ?: -1
                if (original in 1..100) return@intercept original
                val podState = active()?.state?.takeIf { it.isConnected } ?: return@intercept original
                val addr = runCatching { getAddr.invoke(chain.thisObject) as? String }.getOrNull()
                if (addr.equals(podState.macAddress, ignoreCase = true)) {
                    val level = unifiedBattery(podState)
                    if (level in 1..100) return@intercept level
                }
                original
            }
            Log.i(TAG, "CachedBluetoothDevice.getBatteryLevel hook installed in $pkg")
        }.onFailure { Log.d(TAG, "CachedBluetoothDevice unavailable in $pkg", it) }

        runCatching {
            val getBat = BluetoothDevice::class.java.getMethod("getBatteryLevel")
            module.hook(getBat).intercept { chain ->
                val original = (chain.proceed() as? Int) ?: -1
                if (original in 1..100) return@intercept original
                val podState = active()?.state?.takeIf { it.isConnected } ?: return@intercept original
                val dev = chain.thisObject as? BluetoothDevice ?: return@intercept original
                if (dev.address.equals(podState.macAddress, ignoreCase = true)) {
                    val level = unifiedBattery(podState)
                    if (level in 1..100) return@intercept level
                }
                original
            }
        }.onFailure { Log.d(TAG, "BluetoothDevice.getBatteryLevel unavailable in $pkg", it) }
    }

    // A null override always falls through to the original exactly once.
    fun before(owner: String, name: String, override: (Chain, MockRequest) -> Any?) {
        runCatching {
            val methods = loader.loadClass(owner).declaredMethods.filter { it.name == name }
            if (methods.isEmpty()) Log.d(TAG, "Missing $owner.$name")
            for (method in methods) runCatching {
                module.hook(method).intercept { chain ->
                    val result = active()?.let { request ->
                        runCatching { override(chain, request) }
                            .onFailure { Log.w(TAG, "Skipped $owner.$name", it) }.getOrNull()
                    }
                    when {
                        result == null -> chain.proceed()
                        result === Unit && method.returnType == Void.TYPE -> null
                        method.returnType.isInstance(result) -> result
                        method.returnType == Integer.TYPE && result is Int -> result
                        method.returnType == java.lang.Boolean.TYPE && result is Boolean -> result
                        else -> chain.proceed()
                    }
                }
            }.onFailure { Log.w(TAG, "Cannot hook $method", it) }
        }.onFailure { Log.d(TAG, "Unavailable $owner.$name") }
    }

    // RemotePreferences cannot start a stopped host. Acquire only the fixed native
    // provider, without querying any device data or forwarding caller-supplied URIs.
    private fun wakeMyDevices() {
        kotlin.concurrent.thread(name = "LibrePods-MyDevices") {
            runCatching {
                val app = loader.loadClass("android.app.ActivityThread")
                    .getMethod("currentApplication").invoke(null) as android.app.Application
                val authority = "com.oplus.mydevices.authority.seedling_cards"
                val provider = app.packageManager.resolveContentProvider(authority, 0)
                check(provider?.packageName == MY_DEVICES) { "Seedling provider unavailable" }
                checkNotNull(app.contentResolver.acquireUnstableContentProviderClient(authority)).use {
                    Log.i(TAG, "ColorOS Seedling provider ready")
                }
            }.onFailure { Log.w(TAG, "Could not start MyDevices", it) }
        }
    }

    private fun systemUi() {
        sysUi = ColorOsSystemUi(this).apply { install() }
        if (android.app.Application.getProcessName() == pkg) {
            workoutFluidCloud = ColorOsWorkoutFluidCloud(this).apply { install() }
        }
    }

    private fun melody() {
        for (provider in listOf("BatteryProvider", "EarphoneControlProvider")) {
            before("com.oplus.melody.provider.$provider", "query") { chain, request ->
                val uri = chain.args.firstOrNull() as? Uri ?: return@before null
                val selection = chain.args.getOrNull(3) as? Array<*> ?: return@before null
                val s = request.state
                if (selection.firstOrNull() != s.macAddress) return@before null
                when {
                    provider == "BatteryProvider" ->
                        MatrixCursor(arrayOf("macAddress", "headsetLeftBattery", "headsetRightBattery")).apply {
                            addRow(arrayOf<Any>(s.macAddress, s.leftBattery, s.rightBattery))
                        }
                    uri.lastPathSegment == "melody_method_noise_reduction" ->
                        MatrixCursor(arrayOf("name", "address", "type", "supports")).apply {
                            addRow(arrayOf<Any>(s.deviceName, s.macAddress, s.colorOsNoiseMode, "[5,2,1]"))
                        }
                    uri.lastPathSegment == "melody_method_active_device" ->
                        MatrixCursor(arrayOf("name", "address")).apply {
                            addRow(arrayOf(s.deviceName, s.macAddress))
                        }
                    else -> null
                }
            }
        }
    }

    fun isPro3(address: String): Boolean =
        prefs.getString(PRO_3_ADDRESSES, null)?.split(',')?.any { it.equals(address, true) } == true

    fun matchesPods(address: String?): Boolean =
        isEnabled() && !address.isNullOrBlank() &&
            (active()?.state?.macAddress.equals(address, ignoreCase = true) || prefs.knowsAirPods(address))

    fun hasKnownPods(): Boolean =
        isEnabled() && (active() != null || !prefs.getString(KNOWN_AIRPODS, null).isNullOrBlank())

    private fun wireless() {
        ColorOsPanel(this).install()
        runCatching {
            val method = loader.loadClass("com.oplus.wirelesssettings.api.BluetoothNative")
                .getDeclaredMethod("getDeviceVendorId", BluetoothDevice::class.java)
            if (method.returnType != Integer.TYPE) return
            val allowed = runCatching {
                val csv = loader.loadClass("android.os.SystemProperties")
                    .getMethod("get", String::class.java)
                    .invoke(null, "persist.bluetooth.3rd_earbuds_hfp_at_vendor") as String
                csv.split(',').mapNotNull { it.trim().toIntOrNull() }
            }.getOrDefault(emptyList()).ifEmpty { listOf(2688, 1356, 301, 2016, 3686) }

            // Only the WirelessSettings UI sees this fallback. Leave SDP and metadata intact.
            module.hook(method).intercept { chain ->
                val original = chain.proceed()
                if (original !is Int || original in allowed) return@intercept original
                val device = chain.args.firstOrNull() as? BluetoothDevice
                if (runCatching { matchesPods(device?.address) }.getOrDefault(false)) allowed.first()
                else original
            }
        }.onFailure { Log.d(TAG, "ColorOS vendor UI unavailable", it) }
    }

    private fun accessory() {
        val dialog = "com.oplus.pantaconnect.appcore.devicediscovery.ui.DialogActivity"
        val touches = WeakHashMap<Activity, Long>()
        before(dialog, "dispatchTouchEvent") { chain, request ->
            val activity = chain.thisObject as? Activity ?: return@before null
            if (activity.intent?.dataString?.contains(request.state.macAddress) == true)
                touches[activity] = SystemClock.uptimeMillis()
            null
        }
        for (method in listOf("g", "h")) before(dialog, method) { chain, _ ->
            val activity = chain.args.singleOrNull() as? Activity ?: return@before null
            val last = touches[activity] ?: return@before null
            Unit.takeIf { SystemClock.uptimeMillis() - last < 1000 }
        }
    }
}
