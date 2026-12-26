// GPL-3.0 – ColorOS integration adapted from nicochanyo/sonypods-coloros.
package me.kavishdevar.librepods.xposed.coloros

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import me.kavishdevar.librepods.core.bluetooth.MacAddress
import me.kavishdevar.librepods.core.bluetooth.aacp.types.ControlCommandIdentifier
import me.kavishdevar.librepods.core.devices.AirPodsModel
import me.kavishdevar.librepods.core.devices.AppleDevice
import me.kavishdevar.librepods.core.devices.BatteryComponent
import me.kavishdevar.librepods.core.devices.BatteryStatus
import me.kavishdevar.librepods.core.devices.ComponentStatus
import me.kavishdevar.librepods.core.devices.ConnectionState
import me.kavishdevar.librepods.core.devices.Device
import me.kavishdevar.librepods.utils.XposedServiceHolder
import org.json.JSONObject
import kotlin.time.Duration.Companion.seconds

internal const val KNOWN_AIRPODS = "known_airpods"
internal const val PRO_3_ADDRESSES = "pro_3_addresses"

object ColorOsIntegrationPrefs {
    private const val LOCAL_PREFS = "librepods_coloros_ui"
    private const val KEY_ENABLED = "enabled"
    private val _enabled = kotlinx.coroutines.flow.MutableStateFlow<Boolean?>(null)

    fun isEnabled(context: android.content.Context): Boolean {
        _enabled.value?.let { return it }
        val stored = context.applicationContext
            .getSharedPreferences(LOCAL_PREFS, android.content.Context.MODE_PRIVATE)
            .getBoolean(KEY_ENABLED, true)
        _enabled.value = stored
        return stored
    }

    fun enabledFlow(context: android.content.Context): kotlinx.coroutines.flow.StateFlow<Boolean> {
        val current = isEnabled(context)
        return object : kotlinx.coroutines.flow.StateFlow<Boolean> by kotlinx.coroutines.flow.MutableStateFlow(current) {}.let {
            // Mirror _enabled cleanly via backing flow
            backingFlow(context)
        }
    }

    private var _publicFlow: kotlinx.coroutines.flow.MutableStateFlow<Boolean>? = null

    private fun backingFlow(context: android.content.Context): kotlinx.coroutines.flow.StateFlow<Boolean> {
        val existing = _publicFlow
        if (existing != null) return existing
        val created = kotlinx.coroutines.flow.MutableStateFlow(isEnabled(context))
        _publicFlow = created
        return created
    }

    fun setEnabled(context: android.content.Context, enabled: Boolean) {
        context.applicationContext
            .getSharedPreferences(LOCAL_PREFS, android.content.Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_ENABLED, enabled)
            .apply()
        _enabled.value = enabled
        _publicFlow?.value = enabled
        runCatching {
            val service = XposedServiceHolder.bindings.value ?: return@runCatching
            val prefs = service.getRemotePreferences(PREFS)
            val editor = prefs.edit().putBoolean(COLOROS_ENABLED, enabled)
            if (!enabled) {
                val closePayload = JSONObject()
                    .put("time", System.currentTimeMillis())
                    .put("action", "close")
                    .toString()
                editor.putString(POPUP_REQUEST, closePayload)
            }
            editor.commit()
        }.onFailure { Log.w(TAG, "Could not sync ColorOS toggle to RemotePreferences", it) }
        Log.i(TAG, "ColorOS integration set to $enabled")
    }

    fun isHideLauncherIcon(context: android.content.Context): Boolean {
        return context.applicationContext
            .getSharedPreferences(LOCAL_PREFS, android.content.Context.MODE_PRIVATE)
            .getBoolean(HIDE_LAUNCHER_ICON, false)
    }

    fun setHideLauncherIcon(context: android.content.Context, hide: Boolean) {
        context.applicationContext
            .getSharedPreferences(LOCAL_PREFS, android.content.Context.MODE_PRIVATE)
            .edit()
            .putBoolean(HIDE_LAUNCHER_ICON, hide)
            .apply()
        runCatching {
            val service = XposedServiceHolder.bindings.value ?: return@runCatching
            service.getRemotePreferences(PREFS)
                .edit()
                .putBoolean(HIDE_LAUNCHER_ICON, hide)
                .commit()
        }.onFailure { Log.w(TAG, "Could not sync hide_launcher_icon to RemotePreferences", it) }
        Log.i(TAG, "Hide launcher icon set to $hide")
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
internal fun publishAirPodsAddresses(
    context: android.content.Context,
    scope: CoroutineScope,
    devices: StateFlow<Map<MacAddress, Device<*, *, *>>>
) = scope.launch {
    val appleDevices = devices.flatMapLatest { map ->
        flowOf(map.values.filterIsInstance<AppleDevice>())
    }
    val known = appleDevices.flatMapLatest { current ->
        val sources = current.map { device ->
            device.metadata.map { metadata ->
                val model = metadata.model
                (device.macAddress.value.uppercase() to model)
                    .takeIf { model != AirPodsModel.UNKNOWN }
            }
        }
        if (sources.isEmpty()) flowOf(emptyMap<String, AirPodsModel>())
        else combine(sources) { entries -> entries.filterNotNull().toMap() }
    }.distinctUntilChanged()

    val live = appleDevices.flatMapLatest { current ->
        val sources = current.map { device ->
            combine(
                device.state,
                device.connectionState,
                device.metadata,
                device.settings
            ) { _, _, _, _ ->
                buildColorOsPodsState(device, context)
            }
        }
        if (sources.isEmpty()) flowOf(null)
        else combine(sources) { states ->
            states.filterNotNull().firstOrNull { it.isConnected } ?: states.filterNotNull().firstOrNull()
        }
    }.distinctUntilChanged()

    // Observe BLE / persisted Case battery updates from OwnerKeepAliveManager so ColorOS
    // immediately reflects new CaseAdv / GATT / AAP Case readings without waiting for heartbeat.
    (context.applicationContext as? me.kavishdevar.librepods.LibrePodsApplication)
        ?.ownerKeepAliveManager
        ?.state
        ?.let { kaFlow ->
            scope.launch {
                kaFlow
                    .map { it.effectiveCaseBattery }
                    .distinctUntilChanged()
                    .collect {
                        colorOsForceSyncFlow.value = System.nanoTime()
                    }
            }
        }

    // Fast poll + explicit trigger so preference-backed toggles (High quality two-way, Flip Pitch/Roll,
    // Auto-Recenter, etc.) sync immediately in both directions between LibrePods and ColorOS settings.
    val heartbeat = flow {
        while (true) {
            emit(Unit)
            delay(2.seconds)
        }
    }
    combine(
        known,
        live,
        XposedServiceHolder.bindings,
        ColorOsIntegrationPrefs.enabledFlow(context),
        heartbeat,
        colorOsForceSyncFlow
    ) { tuple ->
        val addresses = tuple[0] as Map<String, AirPodsModel>
        val latestDevice = devices.value.values.filterIsInstance<AppleDevice>()
            .let { list -> list.firstOrNull { it.connectionState.value == ConnectionState.CONNECTED } ?: list.firstOrNull() }
        val state = latestDevice?.let { buildColorOsPodsState(it, context) } ?: (tuple[1] as? ColorOsPodsState)
        val service = tuple[2]
        val enabled = tuple[3]
        arrayOf(addresses, state, service, enabled)
    }.collect { tuple ->
        @Suppress("UNCHECKED_CAST")
        val addresses = tuple[0] as Map<String, AirPodsModel>
        val state = tuple[1] as ColorOsPodsState?
        val service = tuple[2] as io.github.libxposed.service.XposedService? ?: return@collect
        val enabled = tuple[3] as Boolean
        runCatching {
            val prefs = service.getRemotePreferences(PREFS)
            val editor = prefs.edit()
            if (prefs.getBoolean(COLOROS_ENABLED, true) != enabled) {
                editor.putBoolean(COLOROS_ENABLED, enabled)
            }
            val toastEnabled = me.kavishdevar.librepods.utils.SettingsSavedToast.isEnabled(context)
            if (prefs.getBoolean(SETTINGS_SAVED_TOAST_ENABLED, true) != toastEnabled) {
                editor.putBoolean(SETTINGS_SAVED_TOAST_ENABLED, toastEnabled)
            }
            if (enabled) {
                val encoded = addresses.keys.sorted().joinToString(",")
                val pro3 = addresses.filterValues { it == AirPodsModel.AIRPODS_PRO_3 }
                    .keys.sorted().joinToString(",")
                val payload = state?.encode(System.currentTimeMillis())
                if (prefs.getString(KNOWN_AIRPODS, "") != encoded) editor.putString(KNOWN_AIRPODS, encoded)
                if (prefs.getString(PRO_3_ADDRESSES, "") != pro3) editor.putString(PRO_3_ADDRESSES, pro3)
                if (payload != null) editor.putString(LIVE_STATE, payload)
                check(editor.commit())
                if (payload != null) Log.d(TAG, "ColorOS live AirPods state published")
            } else {
                check(editor.commit())
            }
        }.onFailure { Log.w(TAG, "Cannot publish ColorOS AirPods state", it) }
    }
}

@Volatile private var lastCapsuleTriggerTime: Long = 0L
@Volatile private var lastNativePopupRequestAt: Long = 0L
@Volatile private var lastNativePopupClosedAt: Long = 0L
@Volatile private var lastNativePopupMac: String? = null

/**
 * Real-time landscape check that works reliably from background Services, Application contexts,
 * Activities, and Xposed host processes without relying on potentially stale Service Configurations.
 */
internal fun isDisplayLandscape(context: android.content.Context): Boolean {
    val byDisplay = runCatching {
        val dm = context.getSystemService(android.hardware.display.DisplayManager::class.java)
        val display = dm?.getDisplay(android.view.Display.DEFAULT_DISPLAY) ?: return@runCatching null
        val mode = display.mode
        val naturallyLandscape = mode.physicalWidth > mode.physicalHeight
        val rotation = display.rotation
        val rotated = rotation == android.view.Surface.ROTATION_90 ||
            rotation == android.view.Surface.ROTATION_270
        naturallyLandscape xor rotated
    }.getOrNull()
    if (byDisplay != null) return byDisplay
    return context.resources.configuration.orientation ==
        android.content.res.Configuration.ORIENTATION_LANDSCAPE
}

/**
 * Trigger the ColorOS Connected Live Alert (Fluid Cloud capsule) ONLY when LibrePods' own
 * in-ear-on-connect Island logic fires, avoiding random triggers while already connected.
 */
internal fun triggerColorOsConnectedCapsule(
    context: android.content.Context,
    device: AppleDevice
) {
    if (!ColorOsIntegrationPrefs.isEnabled(context)) return
    lastCapsuleTriggerTime = System.currentTimeMillis()
    colorOsForceSyncFlow.value = System.nanoTime()
    Log.i(TAG, "Triggered ColorOS Connected Live Alert for ${device.macAddress.value}")
}

internal fun buildColorOsPodsState(
    device: AppleDevice,
    context: android.content.Context? = null
): ColorOsPodsState {
    val state = device.state.value
    val metadata = device.metadata.value
    val settings = device.settings.value
    val connection = device.connectionState.value
    if (connection != ConnectionState.CONNECTED) {
        lastCapsuleTriggerTime = 0L
    }
    val batteries = state.battery.associateBy { it.component }
    fun level(component: BatteryComponent) =
        batteries[component]?.level?.takeIf { it in 0..100 && batteries[component]?.status != BatteryStatus.DISCONNECTED } ?: -1
    fun charging(component: BatteryComponent) = batteries[component]?.status in
        setOf(BatteryStatus.CHARGING, BatteryStatus.OPTIMIZED_CHARGING)
    val liveCaseEntry = batteries[BatteryComponent.CASE]
    val liveCaseLevel = level(BatteryComponent.CASE)
    val liveCaseCharging = charging(BatteryComponent.CASE)
    val bestExactCase = (context?.applicationContext as? me.kavishdevar.librepods.LibrePodsApplication)
        ?.ownerKeepAliveManager
        ?.bestExactCaseBattery()
    val (resolvedCaseBattery, resolvedCaseCharging) = when {
        liveCaseLevel in 1..100 && (bestExactCase == null || (liveCaseEntry?.timestamp ?: 0L) >= bestExactCase.timestampMs) ->
            liveCaseLevel to liveCaseCharging
        bestExactCase != null && bestExactCase.isExact ->
            bestExactCase.percent!! to (bestExactCase.chargingStatus in setOf(BatteryStatus.CHARGING, BatteryStatus.OPTIMIZED_CHARGING))
        liveCaseEntry != null && liveCaseEntry.level in 1..100 ->
            liveCaseEntry.level to false
        else -> -1 to false
    }
    fun ctrlBool(id: ControlCommandIdentifier, defaultVal: Boolean = false): Boolean {
        val raw = state.controlStates[id]?.firstOrNull()?.toInt() ?: return defaultVal
        return raw == 1
    }
    return ColorOsPodsState(
        deviceName = metadata.name.ifBlank { device.bluetoothDevice.alias ?: "AirPods" },
        macAddress = device.macAddress.value.uppercase(),
        isConnected = connection == ConnectionState.CONNECTED,
        leftBattery = level(BatteryComponent.LEFT),
        rightBattery = level(BatteryComponent.RIGHT),
        caseBattery = resolvedCaseBattery,
        leftCharging = charging(BatteryComponent.LEFT),
        rightCharging = charging(BatteryComponent.RIGHT),
        caseCharging = resolvedCaseCharging,
        ancMode = state.controlStates[ControlCommandIdentifier.LISTENING_MODE]?.firstOrNull()?.toInt()
            ?.and(0xff)?.takeIf { it in 1..4 } ?: 1,
        inEar = state.componentState.any { it.status == ComponentStatus.IN_EAR },
        earDetection = state.controlStates[ControlCommandIdentifier.EAR_DETECTION_CONFIG]
            ?.firstOrNull()?.toInt() != 2,
        conversationAwareness = ctrlBool(ControlCommandIdentifier.CONVERSATION_DETECT_CONFIG),
        adaptiveVolume = ctrlBool(ControlCommandIdentifier.ADAPTIVE_VOLUME_CONFIG),
        loudSoundReduction = state.loudSoundReductionEnabled,
        caPauseMusic = settings.conversationAwarenessPauseMusicEnabled,
        smartRouting = run {
            val uiPrefs = context?.getSharedPreferences("coloros_ui_prefs", android.content.Context.MODE_PRIVATE)
            val key = "smart_routing_${device.macAddress.value.uppercase()}"
            val liveRaw = state.controlStates[ControlCommandIdentifier.SMART_ROUTING_MODE]?.firstOrNull()?.toInt()
            if (liveRaw != null) {
                val on = liveRaw == 1
                uiPrefs?.edit()?.putBoolean(key, on)?.apply()
                on
            } else {
                uiPrefs?.getBoolean(key, false) ?: false
            }
        },
        disconnectNotWearing = settings.disconnectWhenNotWearing,
        sleepDetection = ctrlBool(ControlCommandIdentifier.SLEEP_DETECTION_CONFIG),
        optimizedCharging = ctrlBool(ControlCommandIdentifier.DYNAMIC_END_OF_CHARGE),
        caseChargingSounds = context
            ?.getSharedPreferences("case_charging_sounds_prefs", android.content.Context.MODE_PRIVATE)
            ?.getBoolean("last_enabled", true) ?: true,
        allowOffMode = ctrlBool(ControlCommandIdentifier.ALLOW_OFF_OPTION),
        modelNumber = metadata.modelNumber,
        firmwareVersion = metadata.version3,
        micMode = state.controlStates[ControlCommandIdentifier.MIC_MODE]?.firstOrNull()?.toInt() ?: 0,
        callFlipped = state.controlStates[ControlCommandIdentifier.CALL_MANAGEMENT_CONFIG]?.getOrNull(1) == 0x02.toByte(),
        pressSpeed = state.controlStates[ControlCommandIdentifier.DOUBLE_CLICK_INTERVAL]?.firstOrNull()?.toInt() ?: 0,
        holdDuration = state.controlStates[ControlCommandIdentifier.CLICK_HOLD_INTERVAL]?.firstOrNull()?.toInt() ?: 0,
        oneBudAnc = ctrlBool(ControlCommandIdentifier.ONE_BUD_ANC_MODE),
        chimeVolume = state.controlStates[ControlCommandIdentifier.CHIME_VOLUME]?.firstOrNull()?.toInt()?.and(0xFF) ?: 80,
        volumeSwipe = ctrlBool(ControlCommandIdentifier.VOLUME_SWIPE_MODE, true),
        swipeInterval = state.controlStates[ControlCommandIdentifier.VOLUME_SWIPE_INTERVAL]?.firstOrNull()?.toInt() ?: 1,
        ppeEnabled = ctrlBool(ControlCommandIdentifier.PPE_TOGGLE_CONFIG),
        leftLongPress = if (settings.leftLongPressAction == me.kavishdevar.librepods.core.data.StemAction.DIGITAL_ASSISTANT) 1 else 0,
        rightLongPress = if (settings.rightLongPressAction == me.kavishdevar.librepods.core.data.StemAction.DIGITAL_ASSISTANT) 1 else 0,
        cycleMask = run {
            val uiPrefs = context?.getSharedPreferences("coloros_ui_prefs", android.content.Context.MODE_PRIVATE)
            val key = "cycle_mask_${device.macAddress.value.uppercase()}"
            val raw = state.controlStates[ControlCommandIdentifier.LISTENING_MODE_CONFIGS]
                ?.firstOrNull()?.toInt()?.and(0xFF) ?: 0
            if (raw != 0 && Integer.bitCount(raw and 0x0F) >= 2) {
                uiPrefs?.edit()?.putInt(key, raw)?.apply()
                raw
            } else {
                uiPrefs?.getInt(key, 0x0E) ?: 0x0E
            }
        },
        eqEnabled = state.customEq.isEnabled(),
        eqLow = state.customEq.low,
        eqMid = state.customEq.mid,
        eqHigh = state.customEq.high,
        hearingAidEnabled = (state.controlStates[ControlCommandIdentifier.HEARING_AID]?.getOrNull(1) == 0x01.toByte()) &&
            (state.controlStates[ControlCommandIdentifier.HEARING_ASSIST_CONFIG]?.getOrNull(0) == 0x01.toByte()),
        headGesturesEnabled = settings.headGesturesEnabled,
        headGesturesOffset = settings.headGesturesHorizontalOffset,
        heartRateBpm = state.currentHeartRate?.bpm ?: 0,
        isRecording = state.recordingState.isRecording,
        trEnabled = me.kavishdevar.librepods.core.bluetooth.att.types
            .parseTransparencySettingsResponse(state.transparencyData)?.enabled == true,
        trAmp = ((me.kavishdevar.librepods.core.bluetooth.att.types
            .parseTransparencySettingsResponse(state.transparencyData)?.netAmplification ?: 0.5f) * 100f).toInt().coerceIn(-100, 100),
        trBal = ((me.kavishdevar.librepods.core.bluetooth.att.types
            .parseTransparencySettingsResponse(state.transparencyData)?.balance ?: 0f) * 100f).toInt().coerceIn(-100, 100),
        trTone = ((me.kavishdevar.librepods.core.bluetooth.att.types
            .parseTransparencySettingsResponse(state.transparencyData)?.leftTone ?: 0f) * 100f).toInt().coerceIn(-100, 100),
        trAnr = ((me.kavishdevar.librepods.core.bluetooth.att.types
            .parseTransparencySettingsResponse(state.transparencyData)?.leftAmbientNoiseReduction ?: 0f) * 100f).toInt().coerceIn(0, 100),
        trBoost = me.kavishdevar.librepods.core.bluetooth.att.types
            .parseTransparencySettingsResponse(state.transparencyData)?.leftConversationBoost == true,
        hrmAutoStart = settings.hrmAutoStart,
        adaptiveStrength = (100 - (state.controlStates[ControlCommandIdentifier.AUTO_ANC_STRENGTH]?.firstOrNull()?.toInt()?.and(0xFF) ?: 50)).coerceIn(0, 100),
        highQualityTwoWay = runCatching {
            val p = me.kavishdevar.librepods.data.xposed.XposedRemotePrefProvider.create()
            p.getBoolean(me.kavishdevar.librepods.audio.virtualmic.VirtualMicPrefs.KEY_ENABLED, false) &&
                p.getBoolean(me.kavishdevar.librepods.audio.virtualmic.VirtualMicPrefs.KEY_SPOOF_CALL_MODE, false)
        }.getOrDefault(false),
        flipPitchRoll = runCatching {
            val primaryRight = state.primaryComponent == me.kavishdevar.librepods.core.devices.DeviceComponent.RIGHT
            val key = if (primaryRight) me.kavishdevar.librepods.services.SpatialHeadTrackingController.MIRROR_EAR_RIGHT_PREF_KEY
                else me.kavishdevar.librepods.services.SpatialHeadTrackingController.MIRROR_EAR_LEFT_PREF_KEY
            context?.getSharedPreferences("settings", android.content.Context.MODE_PRIVATE)?.getBoolean(key, false) ?: false
        }.getOrDefault(false),
        appleRecenter = runCatching {
            context?.getSharedPreferences("settings", android.content.Context.MODE_PRIVATE)
                ?.getBoolean(me.kavishdevar.librepods.services.SpatialHeadTrackingController.APPLE_RECENTER_PREF_KEY, false)
                ?: false
        }.getOrDefault(false),
        recordingsList = runCatching {
            val repo = (context?.applicationContext as? me.kavishdevar.librepods.LibrePodsApplication)?.recordingRepository
            val fmt = java.text.SimpleDateFormat("dd.MM HH:mm", java.util.Locale.getDefault())
            repo?.recordings()?.take(15)?.joinToString("\n") { rec ->
                "${rec.file.nameWithoutExtension}|${fmt.format(java.util.Date(rec.file.lastModified()))}|${rec.file.absolutePath}"
            } ?: ""
        }.getOrDefault(""),
        findMySignedIn = runCatching {
            context != null && me.kavishdevar.librepods.debug.FindMyKeyVault(context).exists()
        }.getOrDefault(false),
        findMyAutoSync = runCatching {
            context != null && me.kavishdevar.librepods.debug.FindMyAutoRefresh.isEnabled(context)
        }.getOrDefault(false),
        findMyAutoInfo = runCatching {
            context?.let { me.kavishdevar.librepods.debug.FindMyAutoRefresh.lastRun(it) } ?: ""
        }.getOrDefault(""),
        findMyItemsJson = runCatching {
            if (context == null) "" else {
                val keys = me.kavishdevar.librepods.debug.FindMyKeyVault(context)
                val locs = me.kavishdevar.librepods.debug.FindMyKeyVault.forLocation(context)
                val items = me.kavishdevar.librepods.presentation.components.apple.readItems(keys, locs).first
                val lbState = (context.applicationContext as? me.kavishdevar.librepods.LibrePodsApplication)
                    ?.leftBehindMonitor?.state?.value
                val sightings = lbState?.targetSightings.orEmpty()
                val anchor = lbState?.lastSeenAnchor
                val arr = org.json.JSONArray()
                items.forEach { item ->
                    val kind = when (item.record.lowercase(java.util.Locale.ROOT)) {
                        "left" -> me.kavishdevar.librepods.findmy.NearbyTargetKind.LEFT_BUD
                        "right" -> me.kavishdevar.librepods.findmy.NearbyTargetKind.RIGHT_BUD
                        else -> me.kavishdevar.librepods.findmy.NearbyTargetKind.CASE
                    }
                    val localSighting = sightings[kind]
                    val localLat = localSighting?.location?.latitude ?: anchor?.location?.latitude
                    val localLon = localSighting?.location?.longitude ?: anchor?.location?.longitude
                    val localTs = localSighting?.timestampMs ?: anchor?.timestampMs ?: 0L
                    val icloudPt = item.latest
                    val useLocal = localLat != null && localLon != null && localTs > 0L &&
                        (icloudPt == null || localTs > icloudPt.publishedAtEpochMs)

                    val o = JSONObject().put("label", item.label)
                    if (useLocal) {
                        o.put("lat", localLat).put("lon", localLon).put("ts", localTs).put("src", "Local")
                    } else if (icloudPt != null) {
                        o.put("lat", icloudPt.latitude).put("lon", icloudPt.longitude)
                            .put("ts", icloudPt.publishedAtEpochMs).put("src", "iCloud")
                    }
                    arr.put(o)
                }
                arr.toString()
            }
        }.getOrDefault(""),
        leftBehindEnabled = runCatching {
            (context?.applicationContext as? me.kavishdevar.librepods.LibrePodsApplication)
                ?.leftBehindMonitor?.state?.value?.enabled == true
        }.getOrDefault(false),
        leftBehindRadiusMeters = runCatching {
            (context?.applicationContext as? me.kavishdevar.librepods.LibrePodsApplication)
                ?.leftBehindMonitor?.state?.value?.exitRadiusMeters?.toInt() ?: 135
        }.getOrDefault(135),
        leftBehindStatus = runCatching {
            val st = (context?.applicationContext as? me.kavishdevar.librepods.LibrePodsApplication)
                ?.leftBehindMonitor?.state?.value
            when (st?.triggerStatus) {
                null, me.kavishdevar.librepods.findmy.LeftBehindTriggerStatus.DISABLED -> "Off"
                me.kavishdevar.librepods.findmy.LeftBehindTriggerStatus.MISSING_KEYS -> "Find My keys required"
                me.kavishdevar.librepods.findmy.LeftBehindTriggerStatus.CONNECTED -> "Connected • Anchor active"
                me.kavishdevar.librepods.findmy.LeftBehindTriggerStatus.ARMED_EXIT_TRIGGER -> "Armed (${st.exitRadiusMeters.toInt()} m)"
                me.kavishdevar.librepods.findmy.LeftBehindTriggerStatus.VERIFYING_15S -> "Verifying nearby…"
                me.kavishdevar.librepods.findmy.LeftBehindTriggerStatus.SUPPRESSED_SAFE_ZONE ->
                    st.matchingSafeZoneName?.let { "Safe Zone: $it" } ?: "In Safe Zone"
                me.kavishdevar.librepods.findmy.LeftBehindTriggerStatus.ALERTED -> "Left behind alert sent"
                me.kavishdevar.librepods.findmy.LeftBehindTriggerStatus.WAITING_FOR_ANCHOR -> "Waiting for location"
            }
        }.getOrDefault("Off"),
        leftBehindSafeZonesJson = runCatching {
            val zones = (context?.applicationContext as? me.kavishdevar.librepods.LibrePodsApplication)
                ?.leftBehindMonitor?.state?.value?.safeZones.orEmpty()
            val arr = org.json.JSONArray()
            zones.forEach { z ->
                arr.put(
                    JSONObject()
                        .put("id", z.id)
                        .put("name", z.name)
                        .put("radius", z.radiusMeters.toInt())
                        .put("lat", z.latitude)
                        .put("lon", z.longitude)
                        .apply { if (!z.wifiSsid.isNullOrBlank()) put("wifi", z.wifiSsid) }
                )
            }
            arr.toString()
        }.getOrDefault("[]"),
        capsuleTriggerTime = if (connection == ConnectionState.CONNECTED) lastCapsuleTriggerTime else 0L
    )
}

/**
 * Request the native ColorOS AirPods bottom popup (AirpodsDiscoveryActivity) via our hook
 * inside com.heytap.mydevices (which owns the non-exported activity and holds background
 * activity start privileges). Atomically writes the latest LIVE_STATE alongside POPUP_REQUEST
 * so battery levels are immediately available when the popup opens.
 */
internal fun tryShowColorOsNativePopup(
    context: android.content.Context,
    device: AppleDevice
): Boolean = runCatching {
    if (!ColorOsIntegrationPrefs.isEnabled(context)) return@runCatching false
    if (isDisplayLandscape(context)) {
        Log.i(TAG, "Skipping native ColorOS popup: device is in landscape orientation")
        return@runCatching true
    }
    val service = XposedServiceHolder.bindings.value ?: return@runCatching false
    // Verify AirpodsDiscoveryActivity exists in the installed MyDevices APK.
    context.packageManager.getActivityInfo(
        android.content.ComponentName(
            MY_DEVICES,
            "com.heytap.mydevices.plugin.airpods.ui.AirpodsDiscoveryActivity"
        ),
        0
    )
    val now = System.currentTimeMillis()
    val mac = device.macAddress.value.uppercase()
    if (now - lastNativePopupRequestAt in 0L..12_000L && lastNativePopupMac.equals(mac, ignoreCase = true)) {
        Log.d(TAG, "Suppressing duplicate native ColorOS popup request for $mac")
        return@runCatching true
    }
    if (now - lastNativePopupClosedAt in 0L..3_500L && lastNativePopupMac.equals(mac, ignoreCase = true)) {
        Log.d(TAG, "Suppressing rapid reopen of native ColorOS popup for $mac")
        return@runCatching true
    }
    val modelName = me.kavishdevar.librepods.core.devices.AirPodsSpecs
        .getSpec(device.metadata.value.model).name
    val podsState = buildColorOsPodsState(device, context)
    if (listOf(podsState.leftBattery, podsState.rightBattery, podsState.caseBattery).none { it in 1..100 }) {
        Log.i(TAG, "Skipping native ColorOS popup: no valid battery levels yet")
        return@runCatching true
    }
    val livePayload = podsState.encode(now)
    val popupPayload = JSONObject()
        .put("time", now)
        .put("action", "open")
        .put("mac", mac)
        .put("model", modelName)
        .toString()
    val prefs = service.getRemotePreferences(PREFS)
    check(
        prefs.edit()
            .putString(LIVE_STATE, livePayload)
            .putString(POPUP_REQUEST, popupPayload)
            .commit()
    )
    lastNativePopupRequestAt = now
    lastNativePopupMac = mac
    Log.i(TAG, "Requested native ColorOS AirPods bottom popup ($modelName, L=${podsState.leftBattery} R=${podsState.rightBattery} C=${podsState.caseBattery})")
    true
}.onFailure { Log.w(TAG, "Native ColorOS AirPods popup unavailable", it) }.getOrDefault(false)

/** Dismiss the active native ColorOS AirPods bottom popup (e.g. on lid close or in-ear). */
internal fun closeColorOsNativePopup() {
    val now = System.currentTimeMillis()
    lastNativePopupClosedAt = now
    // Keep duplicate guard intact if the popup was just opened (< 4s ago) so a brief BLE lid
    // flicker (open -> close -> open) cannot launch a second popup immediately.
    if (now - lastNativePopupRequestAt >= 4_000L) {
        lastNativePopupRequestAt = 0L
    }
    runCatching {
        val service = XposedServiceHolder.bindings.value ?: return
        val payload = JSONObject()
            .put("time", now)
            .put("action", "close")
            .toString()
        service.getRemotePreferences(PREFS).edit().putString(POPUP_REQUEST, payload).commit()
    }
}

/** Publish live workout telemetry to ColorOS 17 Fluid Cloud inside SystemUI via Xposed RemotePreferences. */
internal fun publishColorOsWorkoutState(state: WorkoutFluidState): Boolean = runCatching {
    val service = XposedServiceHolder.bindings.value ?: return false
    service.getRemotePreferences(PREFS).edit()
        .putString(WORKOUT_LIVE_STATE, state.encode().toString())
        .commit()
    true
}.onFailure { Log.w(TAG, "Failed to publish workout state to ColorOS Fluid Cloud", it) }.getOrDefault(false)

private val colorOsForceSyncFlow = kotlinx.coroutines.flow.MutableStateFlow(0L)

fun notifyColorOsFindMyAccountChanged(context: android.content.Context, signedIn: Boolean) {
    colorOsForceSyncFlow.value = System.nanoTime()
    runCatching {
        context.applicationContext.sendBroadcast(
            android.content.Intent("me.kavishdevar.librepods.COLOROS_FINDMY_UPDATED")
                .setPackage(MY_DEVICES)
                .putExtra("signed_in", signedIn)
                .putExtra("account_changed", true)
                .putExtra("status", if (signedIn) "Signed in with iCloud" else "Signed out of iCloud")
        )
    }
}
private var headPoseStreamJob: kotlinx.coroutines.Job? = null
private var activeRecPlayer: android.media.MediaPlayer? = null
private var activeRecIndex: Int = -1
private var activeNearbyFinder: me.kavishdevar.librepods.findmy.NearbyFinder? = null
private var activeBudSoundPlayer: me.kavishdevar.librepods.findmy.BudSoundPlayer? = null
private var activeCaseSoundPlayer: me.kavishdevar.librepods.findmy.CaseSoundPlayer? = null
private var nearbyCollectJob: kotlinx.coroutines.Job? = null
private var colorOsCaseSoundsController: me.kavishdevar.librepods.findmy.CaseChargingSoundsController? = null
private var colorOsCaseSoundsCollectJob: kotlinx.coroutines.Job? = null

private fun getOrCreateColorOsCaseSoundsController(
    context: android.content.Context
): me.kavishdevar.librepods.findmy.CaseChargingSoundsController {
    colorOsCaseSoundsController?.let { return it }
    val ctrl = me.kavishdevar.librepods.findmy.CaseChargingSoundsController.getInstance(context.applicationContext)
    colorOsCaseSoundsController = ctrl
    colorOsCaseSoundsCollectJob?.cancel()
    colorOsCaseSoundsCollectJob = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default).launch {
        var lastSynced: Boolean? = null
        var lastErr: String? = null
        ctrl.state.collect { st ->
            if (st.isSyncedWithCase && st.enabled != null && st.enabled != lastSynced) {
                lastSynced = st.enabled
                colorOsForceSyncFlow.value = System.nanoTime()
            }
            if (st.errorMessage != null && st.errorMessage != lastErr) {
                lastErr = st.errorMessage
                colorOsForceSyncFlow.value = System.nanoTime()
            } else if (st.errorMessage == null) {
                lastErr = null
            }
        }
    }
    return ctrl
}

private fun startColorOsNearbyStream(context: android.content.Context) {
    stopColorOsNearbyStream()
    val appCtx = context.applicationContext
    val finder = me.kavishdevar.librepods.findmy.NearbyFinder(appCtx)
    val budPlayer = me.kavishdevar.librepods.findmy.BudSoundPlayer(appCtx).apply {
        startMonitoring()
    }
    val casePlayer = me.kavishdevar.librepods.findmy.CaseSoundPlayer(appCtx).apply {
        setMode(me.kavishdevar.librepods.findmy.CaseSoundMode.AUTO)
        refreshOwnerBridgeStatus()
    }
    activeNearbyFinder = finder
    activeBudSoundPlayer = budPlayer
    activeCaseSoundPlayer = casePlayer
    finder.start()
    nearbyCollectJob = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default).launch {
        val startedAt = android.os.SystemClock.elapsedRealtime()
        kotlinx.coroutines.flow.combine(
            finder.state,
            budPlayer.state,
            casePlayer.state
        ) { st, budSt, caseSt -> Triple(st, budSt, caseSt) }.collect { (st, budSt, caseSt) ->
            // Safety cap: auto-stop after 10 minutes if UI died without sending nearby_stop
            if (android.os.SystemClock.elapsedRealtime() - startedAt > 10 * 60_000L) {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main.immediate) {
                    stopColorOsNearbyStream()
                }
                return@collect
            }
            runCatching {
                val root = JSONObject()
                    .put("scanning", st.isScanning)
                    .put("btOn", st.bluetoothEnabled)
                    .put("hasPerm", st.hasScanPermission)
                    .put("hasKeys", st.hasBeaconKeys)
                    .put("macCount", st.derivedMacCount)
                    .put("records", st.loadedRecordSummary)
                    .put("unmatched", st.unmatchedDultSummary)
                    .put("devName", st.activeDeviceName ?: "")
                    .put("devConn", st.activeDeviceConnected)
                    .put("err", st.errorMessage ?: "")
                val targetsObj = JSONObject()
                st.targets.forEach { (kind, r) ->
                    val key = when (kind) {
                        me.kavishdevar.librepods.findmy.NearbyTargetKind.CASE -> "case"
                        me.kavishdevar.librepods.findmy.NearbyTargetKind.LEFT_BUD -> "left"
                        me.kavishdevar.librepods.findmy.NearbyTargetKind.RIGHT_BUD -> "right"
                    }
                    val o = JSONObject()
                        .put("label", kind.label)
                        .put("hasKey", r.hasBeaconKey)
                        .put("out", r.isOutOfCase)
                        .put("compStatus", r.componentStatus?.name ?: "")
                        .put("prox", r.proximity.name)
                        .put("proxLabel", r.proximity.label)
                        .put("level", r.signalLevel.toDouble())
                        .put("stale", r.isStale)
                        .put("src", r.source.label)
                        .put("mac", r.matchedMac ?: "")
                        .put("ratchet", r.ratchetInfo ?: "")
                        .put("pkts", r.packetCount)
                    if (r.rawRssi != null) o.put("raw", r.rawRssi)
                    if (r.smoothedRssi != null) o.put("smooth", r.smoothedRssi.toDouble())
                    if (r.msSinceLastPacket != null) o.put("age", r.msSinceLastPacket)
                    targetsObj.put(key, o)
                }
                root.put("targets", targetsObj)
                val leftPlaying = budSt.isPlaying && (
                    budSt.activeTarget == me.kavishdevar.librepods.findmy.BudSoundTarget.LEFT ||
                        budSt.activeTarget == me.kavishdevar.librepods.findmy.BudSoundTarget.BOTH
                )
                val rightPlaying = budSt.isPlaying && (
                    budSt.activeTarget == me.kavishdevar.librepods.findmy.BudSoundTarget.RIGHT ||
                        budSt.activeTarget == me.kavishdevar.librepods.findmy.BudSoundTarget.BOTH
                )
                val soundMsg = when {
                    caseSt.errorMessage != null -> caseSt.errorMessage
                    budSt.warningMessage != null -> budSt.warningMessage
                    caseSt.isPlaying || caseSt.isBusy ||
                        caseSt.phase == me.kavishdevar.librepods.findmy.CaseSoundPhase.REJECTED ->
                        caseSt.userMessage ?: ""
                    budSt.isPlaying -> budSt.statusMessage ?: ""
                    else -> ""
                }
                val soundIsError = caseSt.errorMessage != null ||
                    budSt.warningMessage != null ||
                    caseSt.phase == me.kavishdevar.librepods.findmy.CaseSoundPhase.REJECTED
                val soundObj = JSONObject()
                    .put("casePlaying", caseSt.isPlaying)
                    .put("caseBusy", caseSt.isBusy && !caseSt.isPlaying)
                    .put("leftPlaying", leftPlaying)
                    .put("rightPlaying", rightPlaying)
                    .put("leftBlocked", budSt.leftInEar || !budSt.bluetoothAudioConnected)
                    .put("rightBlocked", budSt.rightInEar || !budSt.bluetoothAudioConnected)
                    .put("msg", soundMsg)
                    .put("isErr", soundIsError)
                root.put("sound", soundObj)
                context.sendBroadcast(
                    android.content.Intent("me.kavishdevar.librepods.COLOROS_NEARBY_STATE")
                        .setPackage(MY_DEVICES)
                        .putExtra("json", root.toString())
                )
            }
        }
    }
    Log.i(TAG, "ColorOS native NearbyFinder stream started")
}

private fun handleColorOsNearbyPlaySound(context: android.content.Context, targetCode: Int) {
    if (activeNearbyFinder == null) {
        startColorOsNearbyStream(context)
    }
    val finder = activeNearbyFinder
    val budPlayer = activeBudSoundPlayer ?: return
    val casePlayer = activeCaseSoundPlayer ?: return
    when (targetCode) {
        0 -> { // Charging Case (Auto: Path A Owner -> Path B DULT fallback)
            val st = casePlayer.state.value
            if (st.isPlaying || st.isBusy) {
                casePlayer.stopSound()
            } else {
                budPlayer.stop()
                val caseReading = finder?.state?.value?.targets?.get(
                    me.kavishdevar.librepods.findmy.NearbyTargetKind.CASE
                )
                casePlayer.startSound(
                    preferredDevice = finder?.latestDeviceFor(me.kavishdevar.librepods.findmy.NearbyTargetKind.CASE),
                    preferredMac = caseReading?.matchedMac,
                    fmnaState = finder?.latestFmnaStateFor(me.kavishdevar.librepods.findmy.NearbyTargetKind.CASE)
                )
            }
        }
        1 -> { // Left AirPod
            val st = budPlayer.state.value
            val leftActive = st.isPlaying && (
                st.activeTarget == me.kavishdevar.librepods.findmy.BudSoundTarget.LEFT ||
                    st.activeTarget == me.kavishdevar.librepods.findmy.BudSoundTarget.BOTH
            )
            if (leftActive) {
                budPlayer.stop()
            } else {
                casePlayer.stopSound()
                budPlayer.toggle(me.kavishdevar.librepods.findmy.BudSoundTarget.LEFT)
            }
        }
        2 -> { // Right AirPod
            val st = budPlayer.state.value
            val rightActive = st.isPlaying && (
                st.activeTarget == me.kavishdevar.librepods.findmy.BudSoundTarget.RIGHT ||
                    st.activeTarget == me.kavishdevar.librepods.findmy.BudSoundTarget.BOTH
            )
            if (rightActive) {
                budPlayer.stop()
            } else {
                casePlayer.stopSound()
                budPlayer.toggle(me.kavishdevar.librepods.findmy.BudSoundTarget.RIGHT)
            }
        }
        else -> {
            budPlayer.stop()
            casePlayer.stopSound()
        }
    }
}

private fun stopColorOsNearbyStream() {
    nearbyCollectJob?.cancel()
    nearbyCollectJob = null
    activeNearbyFinder?.stop()
    activeNearbyFinder = null
    activeBudSoundPlayer?.release()
    activeBudSoundPlayer = null
    activeCaseSoundPlayer?.close()
    activeCaseSoundPlayer = null
}

private fun broadcastRecordingsList(context: android.content.Context) {
    runCatching {
        val repo = (context.applicationContext as? me.kavishdevar.librepods.LibrePodsApplication)?.recordingRepository
        val fmt = java.text.SimpleDateFormat("dd.MM HH:mm", java.util.Locale.getDefault())
        val payload = repo?.recordings()?.take(15)?.joinToString("\n") { rec ->
            "${rec.file.nameWithoutExtension}|${fmt.format(java.util.Date(rec.file.lastModified()))}|${rec.file.absolutePath}"
        } ?: ""
        context.sendBroadcast(
            android.content.Intent("me.kavishdevar.librepods.COLOROS_RECORDINGS_UPDATED")
                .setPackage(MY_DEVICES)
                .putExtra("list", payload)
        )
    }
}

/** Receive native ColorOS control broadcasts and forward them through LibrePods' AACP path. */
internal fun registerColorOsControlReceiver(
    context: android.content.Context,
    devices: StateFlow<Map<MacAddress, Device<*, *, *>>>
): android.content.BroadcastReceiver {
    val receiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(ctx: android.content.Context?, intent: android.content.Intent?) {
            if (intent?.action != ACTION_COLOROS_CONTROL) return
            val kind = intent.getStringExtra("kind") ?: return
            val mac = intent.getStringExtra("mac")
            val value = intent.getIntExtra("value", -1)
            if (kind == "workout_pause" || kind == "workout_resume" || kind == "open_workout" ||
                (kind == "workout_toggle" && value == 0)
            ) {
                val wm = (context.applicationContext as? me.kavishdevar.librepods.LibrePodsApplication)?.workoutManager
                when (kind) {
                    "workout_pause" -> wm?.pause()
                    "workout_resume" -> wm?.resume()
                    "workout_toggle" -> wm?.stop()
                    "open_workout" -> {
                        val activeMac = (devices.value.values.firstOrNull { it is AppleDevice } as? AppleDevice)
                            ?.macAddress?.value
                        me.kavishdevar.librepods.presentation.activities.ColorOsFeatureActivity.launch(
                            context,
                            me.kavishdevar.librepods.presentation.activities.ColorOsFeatureActivity.FEATURE_HEART_RATE,
                            activeMac
                        )
                    }
                }
                return
            }
            // Saved-recording playback/management works even without any active AirPods device/L2CAP link
            if (kind == "play_recording" || kind == "delete_recording" || kind == "rename_recording" || kind == "share_recording") {
                val repo = (context.applicationContext as? me.kavishdevar.librepods.LibrePodsApplication)?.recordingRepository
                val list = repo?.recordings().orEmpty()
                when (kind) {
                    "play_recording" -> {
                        runCatching { activeRecPlayer?.stop(); activeRecPlayer?.release() }
                        activeRecPlayer = null
                        if (activeRecIndex == value) {
                            activeRecIndex = -1
                        } else if (value in list.indices) {
                            activeRecIndex = value
                            runCatching {
                                activeRecPlayer = android.media.MediaPlayer().apply {
                                    setDataSource(list[value].file.absolutePath)
                                    prepare()
                                    setOnCompletionListener {
                                        activeRecIndex = -1
                                        release()
                                        activeRecPlayer = null
                                    }
                                    start()
                                }
                            }
                        }
                    }
                    "delete_recording" -> {
                        if (value in list.indices) {
                            if (activeRecIndex == value) {
                                runCatching { activeRecPlayer?.stop(); activeRecPlayer?.release() }
                                activeRecPlayer = null
                                activeRecIndex = -1
                            }
                            repo?.delete(list[value])
                            broadcastRecordingsList(context)
                        }
                    }
                    "rename_recording" -> {
                        val newName = intent.getStringExtra("extra_text")?.trim()?.replace(Regex("[^a-zA-Z0-9 _-]"), "")
                        if (!newName.isNullOrBlank() && value in list.indices) {
                            val file = list[value].file
                            val ext = file.extension.ifBlank { "wav" }
                            val target = java.io.File(file.parentFile, "$newName.$ext")
                            if (!target.exists()) file.renameTo(target)
                            broadcastRecordingsList(context)
                        }
                    }
                    "share_recording" -> {
                        if (value in list.indices) {
                            runCatching {
                                val file = list[value].file
                                val uri = androidx.core.content.FileProvider.getUriForFile(
                                    context,
                                    "${me.kavishdevar.librepods.BuildConfig.APPLICATION_ID}.provider",
                                    file
                                )
                                val share = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                                    type = "audio/wav"
                                    putExtra(android.content.Intent.EXTRA_STREAM, uri)
                                    clipData = android.content.ClipData.newRawUri(file.name, uri)
                                    addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                }
                                context.startActivity(
                                    android.content.Intent.createChooser(share, file.nameWithoutExtension)
                                        .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                )
                            }.onFailure { Log.w(TAG, "Share recording failed", it) }
                        }
                    }
                }
                return
            }
            val device = (mac?.let { devices.value[MacAddress(it)] }
                ?: devices.value.values.firstOrNull {
                    it is AppleDevice && it.connectionState.value == ConnectionState.CONNECTED
                }
                ?: devices.value.values.firstOrNull { it is AppleDevice }) as? AppleDevice ?: return
            if (kind == "popup") {
                tryShowColorOsNativePopup(context, device)
                return
            }
            if (kind == "popup_close") {
                closeColorOsNativePopup()
                return
            }
            val offlineKinds = setOf(
                "smart_routing", "disconnect_not_wearing", "ca_pause", "hrm_auto_start",
                "flip_pitch_roll", "apple_recenter", "workout_toggle",
                "play_recording", "delete_recording", "rename_recording", "share_recording",
                "findmy_auto_sync", "findmy_sync_now", "findmy_sign_out", "nearby_start", "nearby_stop", "nearby_play_sound",
                "case_sounds", "case_sounds_refresh",
                "leftbehind_enabled", "leftbehind_radius",
                "leftbehind_add_safe_zone", "leftbehind_delete_safe_zone", "leftbehind_update_safe_zone"
            )
            if (kind !in offlineKinds && device.connectionState.value != ConnectionState.CONNECTED) return
            when (kind) {
                "anc" -> {
                    if (value !in 1..4) return
                    device.setControlCommand(ControlCommandIdentifier.LISTENING_MODE, value)
                    Log.i(TAG, "ColorOS listening mode $value applied to AirPods")
                }
                "ca" -> {
                    val cmd = if (value == 1) 1 else 2
                    device.setControlCommand(ControlCommandIdentifier.CONVERSATION_DETECT_CONFIG, cmd)
                    Log.i(TAG, "ColorOS conversation awareness ($cmd) applied to AirPods")
                }
                "ear" -> {
                    val enabled = value == 1
                    device.setControlCommand(ControlCommandIdentifier.EAR_DETECTION_CONFIG, enabled)
                    device.updateSettings { it.copy(earDetectionEnabled = enabled) }
                    Log.i(TAG, "ColorOS ear detection ($enabled) applied to AirPods")
                }
                "adaptive_vol" -> {
                    device.setControlCommand(ControlCommandIdentifier.ADAPTIVE_VOLUME_CONFIG, value == 1)
                    Log.i(TAG, "ColorOS adaptive volume (${value == 1}) applied")
                }
                "loud_sound" -> {
                    val on = value == 1
                    kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
                        runCatching {
                            device.writeATTCharacteristic(
                                me.kavishdevar.librepods.core.bluetooth.att.ATTHandle.LOUD_SOUND_REDUCTION,
                                byteArrayOf(if (on) 0x01.toByte() else 0x00.toByte())
                            )
                        }
                    }
                    Log.i(TAG, "ColorOS loud sound reduction ($on) applied")
                }
                "ca_pause" -> {
                    device.updateSettings { it.copy(conversationAwarenessPauseMusicEnabled = value == 1) }
                    Log.i(TAG, "ColorOS CA pause music (${value == 1}) applied")
                }
                "smart_routing" -> {
                    val on = value == 1
                    context.getSharedPreferences("coloros_ui_prefs", android.content.Context.MODE_PRIVATE)
                        .edit()
                        .putBoolean("smart_routing_${device.macAddress.value.uppercase()}", on)
                        .apply()
                    if (device.connectionState.value == ConnectionState.CONNECTED) {
                        device.setControlCommand(ControlCommandIdentifier.SMART_ROUTING_MODE, on)
                    }
                    colorOsForceSyncFlow.value = System.nanoTime()
                    Log.i(TAG, "ColorOS smart routing ($on) applied")
                }
                "disconnect_not_wearing" -> {
                    device.updateSettings { it.copy(disconnectWhenNotWearing = value == 1) }
                    Log.i(TAG, "ColorOS disconnect-when-not-wearing (${value == 1}) applied")
                }
                "sleep_detect" -> {
                    device.setControlCommand(ControlCommandIdentifier.SLEEP_DETECTION_CONFIG, value == 1)
                    Log.i(TAG, "ColorOS sleep detection (${value == 1}) applied")
                }
                "opt_charging" -> {
                    device.setControlCommand(ControlCommandIdentifier.DYNAMIC_END_OF_CHARGE, value == 1)
                    Log.i(TAG, "ColorOS optimized charging (${value == 1}) applied")
                }
                "case_sounds" -> {
                    val on = value == 1
                    getOrCreateColorOsCaseSoundsController(context).setCaseChargingSoundsEnabled(on)
                    Log.i(TAG, "ColorOS charging case sounds ($on) requested")
                }
                "case_sounds_refresh" -> {
                    getOrCreateColorOsCaseSoundsController(context).refreshState()
                }
                "allow_off" -> {
                    val on = value == 1
                    device.setControlCommand(ControlCommandIdentifier.ALLOW_OFF_OPTION, on)
                    val curMask = device.state.value.controlStates[ControlCommandIdentifier.LISTENING_MODE_CONFIGS]
                        ?.firstOrNull()?.toInt()?.and(0xFF) ?: 0x0E
                    val newMask = if (on) (curMask or 0x01) else (curMask and 0x01.inv())
                    if (newMask != curMask && Integer.bitCount(newMask and 0x0F) >= 2) {
                        device.setControlCommand(ControlCommandIdentifier.LISTENING_MODE_CONFIGS, newMask)
                    }
                    if (!on && device.state.value.controlStates[ControlCommandIdentifier.LISTENING_MODE]
                            ?.firstOrNull()?.toInt() == 1
                    ) {
                        device.setControlCommand(ControlCommandIdentifier.LISTENING_MODE, 3)
                    }
                    Log.i(TAG, "ColorOS allow off listening mode ($on) applied")
                }
                "mic_mode" -> {
                    if (value in 0..2) device.setControlCommand(ControlCommandIdentifier.MIC_MODE, value)
                }
                "call_flipped" -> {
                    device.setControlCommand(
                        ControlCommandIdentifier.CALL_MANAGEMENT_CONFIG,
                        if (value == 1) byteArrayOf(0x00, 0x02) else byteArrayOf(0x00, 0x03)
                    )
                }
                "press_speed" -> {
                    if (value in 0..2) device.setControlCommand(ControlCommandIdentifier.DOUBLE_CLICK_INTERVAL, value.toByte())
                }
                "hold_duration" -> {
                    if (value in 0..2) device.setControlCommand(ControlCommandIdentifier.CLICK_HOLD_INTERVAL, value.toByte())
                }
                "one_bud_anc" -> {
                    device.setControlCommand(ControlCommandIdentifier.ONE_BUD_ANC_MODE, value == 1)
                }
                "chime_vol" -> {
                    // AirPods AACP CHIME_VOLUME raw byte is 15..100 (80 = 100% default, 100 = 125% max).
                    val raw = value.coerceIn(15, 100)
                    device.setControlCommand(
                        ControlCommandIdentifier.CHIME_VOLUME,
                        byteArrayOf(raw.toByte(), 0x50)
                    )
                }
                "vol_swipe" -> {
                    device.setControlCommand(ControlCommandIdentifier.VOLUME_SWIPE_MODE, value == 1)
                }
                "swipe_interval" -> {
                    if (value in 1..3) device.setControlCommand(ControlCommandIdentifier.VOLUME_SWIPE_INTERVAL, value.toByte())
                }
                "ppe" -> {
                    device.setControlCommand(ControlCommandIdentifier.PPE_TOGGLE_CONFIG, value == 1)
                }
                "left_lp" -> {
                    device.setLongPressAction(
                        "left",
                        if (value == 1) me.kavishdevar.librepods.core.data.StemAction.DIGITAL_ASSISTANT
                        else me.kavishdevar.librepods.core.data.StemAction.CYCLE_listening_mode_MODES
                    )
                }
                "right_lp" -> {
                    device.setLongPressAction(
                        "right",
                        if (value == 1) me.kavishdevar.librepods.core.data.StemAction.DIGITAL_ASSISTANT
                        else me.kavishdevar.librepods.core.data.StemAction.CYCLE_listening_mode_MODES
                    )
                }
                "cycle_toggle" -> {
                    if (value in listOf(0x01, 0x02, 0x04, 0x08)) {
                        device.toggleListeningMode(value)
                        colorOsForceSyncFlow.value = System.nanoTime()
                    }
                }
                "cycle_anc", "cycle_adp", "cycle_trp", "cycle_off" -> {
                    val bit = when (kind) {
                        "cycle_anc" -> 0x02
                        "cycle_adp" -> 0x08
                        "cycle_trp" -> 0x04
                        else -> 0x01
                    }
                    val uiPrefs = context.getSharedPreferences("coloros_ui_prefs", android.content.Context.MODE_PRIVATE)
                    val key = "cycle_mask_${device.macAddress.value.uppercase()}"
                    val liveRaw = device.state.value.controlStates[ControlCommandIdentifier.LISTENING_MODE_CONFIGS]
                        ?.firstOrNull()?.toInt()?.and(0xFF) ?: 0
                    val currentMask = if (liveRaw != 0 && Integer.bitCount(liveRaw and 0x0F) >= 2) {
                        liveRaw
                    } else {
                        uiPrefs.getInt(key, 0x0E)
                    }
                    val desired = if (value == 1) {
                        currentMask or bit
                    } else {
                        val cleared = currentMask and bit.inv()
                        if (Integer.bitCount(cleared and 0x0F) >= 2) cleared else currentMask
                    }
                    uiPrefs.edit().putInt(key, desired).apply()
                    device.setControlCommand(ControlCommandIdentifier.LISTENING_MODE_CONFIGS, desired)
                    colorOsForceSyncFlow.value = System.nanoTime()
                    Log.i(TAG, "ColorOS cycleMask updated ($kind=$value): 0x${currentMask.toString(16)} -> 0x${desired.toString(16)}")
                }
                "eq_enabled" -> device.setCustomEqEnabled(value == 1)
                "eq_all" -> {
                    val low = ((value shr 16) and 0xFF).coerceIn(0, 100)
                    val mid = ((value shr 8) and 0xFF).coerceIn(0, 100)
                    val high = (value and 0xFF).coerceIn(0, 100)
                    device.setCustomEqEnabled(true)
                    device.setCustomEq(low, mid, high)
                    Log.i(TAG, "ColorOS EQ applied atomically: low=$low mid=$mid high=$high")
                }
                "eq_low" -> {
                    val eq = device.state.value.customEq
                    device.setCustomEqEnabled(true)
                    device.setCustomEq(value.coerceIn(0, 100), eq.mid, eq.high)
                }
                "eq_mid" -> {
                    val eq = device.state.value.customEq
                    device.setCustomEqEnabled(true)
                    device.setCustomEq(eq.low, value.coerceIn(0, 100), eq.high)
                }
                "eq_high" -> {
                    val eq = device.state.value.customEq
                    device.setCustomEqEnabled(true)
                    device.setCustomEq(eq.low, eq.mid, value.coerceIn(0, 100))
                }
                "eq_preset" -> {
                    device.setCustomEqEnabled(true)
                    when (value) {
                        0 -> device.setCustomEq(50, 50, 50)
                        1 -> device.setCustomEq(80, 50, 45)
                        2 -> device.setCustomEq(40, 75, 55)
                        3 -> device.setCustomEq(45, 55, 80)
                    }
                }
                "hearing_aid" -> {
                    if (value == 1) {
                        device.setControlCommand(ControlCommandIdentifier.HEARING_AID, byteArrayOf(0x01, 0x01))
                        device.setControlCommand(ControlCommandIdentifier.HEARING_ASSIST_CONFIG, 0x01.toByte())
                    } else {
                        device.setControlCommand(ControlCommandIdentifier.HEARING_AID, byteArrayOf(0x01, 0x02))
                        device.setControlCommand(ControlCommandIdentifier.HEARING_ASSIST_CONFIG, 0x02.toByte())
                    }
                }
                "head_gestures" -> device.setHeadGesturesEnabled(value == 1)
                "hg_offset" -> device.setHeadGesturesHorizontalOffset(if (value == 1) 26 else 28)
                "flip_pitch_roll" -> {
                    val primaryRight = device.state.value.primaryComponent == me.kavishdevar.librepods.core.devices.DeviceComponent.RIGHT
                    val key = if (primaryRight) me.kavishdevar.librepods.services.SpatialHeadTrackingController.MIRROR_EAR_RIGHT_PREF_KEY
                        else me.kavishdevar.librepods.services.SpatialHeadTrackingController.MIRROR_EAR_LEFT_PREF_KEY
                    context.getSharedPreferences("settings", android.content.Context.MODE_PRIVATE)
                        .edit().putBoolean(key, value == 1).apply()
                    colorOsForceSyncFlow.value = System.nanoTime()
                }
                "apple_recenter" -> {
                    context.getSharedPreferences("settings", android.content.Context.MODE_PRIVATE)
                        .edit()
                        .putBoolean(
                            me.kavishdevar.librepods.services.SpatialHeadTrackingController.APPLE_RECENTER_PREF_KEY,
                            value == 1
                        )
                        .apply()
                    colorOsForceSyncFlow.value = System.nanoTime()
                }
                "test_head_gesture" -> {
                    device.detectHeadGestures { yes ->
                        runCatching {
                            context.sendBroadcast(
                                android.content.Intent("me.kavishdevar.librepods.COLOROS_GESTURE_RESULT")
                                    .setPackage(MY_DEVICES)
                                    .putExtra("yes", yes)
                            )
                        }
                    }
                }
                "head_tracking" -> {
                    if (value == 1) {
                        device.startHeadTracking()
                        headPoseStreamJob?.cancel()
                        headPoseStreamJob = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default).launch {
                            var lastSentMs = 0L
                            // Subscribing to HeadPoseTelemetry.latest flips telemetryActive=true in AACPManager!
                            me.kavishdevar.librepods.core.privileged.HeadPoseTelemetry.latest.collect { s ->
                                if (s == null) return@collect
                                val now = android.os.SystemClock.elapsedRealtime()
                                if (now - lastSentMs < 60L) return@collect
                                lastSentMs = now
                                runCatching {
                                    context.sendBroadcast(
                                        android.content.Intent("me.kavishdevar.librepods.COLOROS_HEAD_POSE")
                                            .setPackage(MY_DEVICES)
                                            .putExtra("x", s.headX)
                                            .putExtra("y", s.headY)
                                            .putExtra("z", s.headZ)
                                    )
                                }
                            }
                        }
                    } else {
                        headPoseStreamJob?.cancel()
                        headPoseStreamJob = null
                        device.stopHeadTracking()
                    }
                }
                "recenter_head" -> me.kavishdevar.librepods.data.xposed.XposedRemotePrefProvider.create()
                    .putBoolean("apple_recenter", true)
                "hr_measure" -> if (value == 1) device.startHr() else device.stopHr()
                "hrm_auto_start" -> device.updateSettings { it.copy(hrmAutoStart = value == 1) }
                "workout_toggle" -> {
                    val wm = (context.applicationContext as? me.kavishdevar.librepods.LibrePodsApplication)?.workoutManager
                    if (value == 1) {
                        device.startHr()
                        wm?.start()
                    } else {
                        wm?.stop()
                    }
                }
                "auto_anc_strength" -> {
                    device.setControlCommand(
                        ControlCommandIdentifier.AUTO_ANC_STRENGTH,
                        (100 - value.coerceIn(0, 100)).coerceIn(0, 100)
                    )
                }
                "high_quality_two_way" -> {
                    val on = value == 1
                    val p = me.kavishdevar.librepods.data.xposed.XposedRemotePrefProvider.create()
                    p.putBoolean(me.kavishdevar.librepods.audio.virtualmic.VirtualMicPrefs.KEY_ENABLED, on)
                    p.putBoolean(me.kavishdevar.librepods.audio.virtualmic.VirtualMicPrefs.KEY_SPOOF_CALL_MODE, on)
                    colorOsForceSyncFlow.value = System.nanoTime()
                }
                "findmy_auto_sync" -> {
                    me.kavishdevar.librepods.debug.FindMyAutoRefresh.setEnabled(context, value == 1)
                    colorOsForceSyncFlow.value = System.nanoTime()
                }
                "findmy_sign_out" -> {
                    kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
                        runCatching {
                            me.kavishdevar.librepods.findmy.FindMyAccountManager.signOutAndForgetKeys(context)
                        }.onFailure { err ->
                            Log.w(TAG, "Find My sign-out failed", err)
                        }
                    }
                }
                "nearby_start" -> {
                    startColorOsNearbyStream(context)
                }
                "nearby_stop" -> {
                    stopColorOsNearbyStream()
                    Log.i(TAG, "ColorOS native NearbyFinder stream stopped")
                }
                "nearby_play_sound" -> {
                    handleColorOsNearbyPlaySound(context, value)
                }
                "leftbehind_enabled" -> {
                    val mon = (context.applicationContext as? me.kavishdevar.librepods.LibrePodsApplication)?.leftBehindMonitor
                    mon?.setEnabled(value == 1)
                    colorOsForceSyncFlow.value = System.nanoTime()
                }
                "leftbehind_radius" -> {
                    val mon = (context.applicationContext as? me.kavishdevar.librepods.LibrePodsApplication)?.leftBehindMonitor
                    mon?.setExitRadiusMeters(value.toFloat())
                    colorOsForceSyncFlow.value = System.nanoTime()
                }
                "leftbehind_add_safe_zone" -> {
                    val mon = (context.applicationContext as? me.kavishdevar.librepods.LibrePodsApplication)?.leftBehindMonitor
                    val zoneName = intent.getStringExtra("name")?.takeIf { it.isNotBlank() } ?: "Safe Zone"
                    val radius = if (value in 50..1000) value.toFloat() else 150f
                    val includeWifi = intent.getIntExtra("wifi", 1) == 1
                    kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Main.immediate).launch {
                        val res = mon?.addCurrentLocationAsSafeZone(zoneName, radius, includeWifi)
                        colorOsForceSyncFlow.value = System.nanoTime()
                        val msg = res?.fold(
                            onSuccess = { "Safe Zone \"${it.name}\" added" },
                            onFailure = { "Could not get current location. Check location permission in LibrePods." }
                        ) ?: "Unavailable"
                        android.widget.Toast.makeText(context.applicationContext, msg, android.widget.Toast.LENGTH_SHORT).show()
                        context.sendBroadcast(
                            android.content.Intent("me.kavishdevar.librepods.COLOROS_FINDMY_UPDATED")
                                .setPackage(MY_DEVICES)
                                .putExtra("status", msg)
                        )
                    }
                }
                "leftbehind_update_safe_zone" -> {
                    val mon = (context.applicationContext as? me.kavishdevar.librepods.LibrePodsApplication)?.leftBehindMonitor
                    val zoneId = intent.getStringExtra("zone_id").orEmpty()
                    if (zoneId.isNotBlank() && value in 50..1000) {
                        mon?.updateSafeZoneRadius(zoneId, value.toFloat())
                        colorOsForceSyncFlow.value = System.nanoTime()
                        context.sendBroadcast(
                            android.content.Intent("me.kavishdevar.librepods.COLOROS_FINDMY_UPDATED")
                                .setPackage(MY_DEVICES)
                        )
                    }
                }
                "leftbehind_delete_safe_zone" -> {
                    val mon = (context.applicationContext as? me.kavishdevar.librepods.LibrePodsApplication)?.leftBehindMonitor
                    val zoneId = intent.getStringExtra("zone_id").orEmpty()
                    if (zoneId.isNotBlank()) {
                        mon?.removeSafeZone(zoneId)
                        colorOsForceSyncFlow.value = System.nanoTime()
                        context.sendBroadcast(
                            android.content.Intent("me.kavishdevar.librepods.COLOROS_FINDMY_UPDATED")
                                .setPackage(MY_DEVICES)
                        )
                    }
                }
                "findmy_sync_now" -> {
                    kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
                        var statusMsg = ""
                        runCatching {
                            val keys = me.kavishdevar.librepods.debug.FindMyKeyVault(context)
                            val account = me.kavishdevar.librepods.debug.FindMyKeyVault.forAccount(context)
                            val locs = me.kavishdevar.librepods.debug.FindMyKeyVault.forLocation(context)
                            val importer = me.kavishdevar.librepods.debug.PythonFindMyCloudImporter(context)
                            me.kavishdevar.librepods.findmy.FindMyPython.ensureStarted(context)
                            var newest = ""
                            var reports = 0
                            var lastLine = ""
                            me.kavishdevar.librepods.debug.CaseLocationFetcher(
                                context,
                                keys,
                                account,
                                locs,
                                me.kavishdevar.librepods.findmy.FindMyPython.anisette(),
                                refreshToken = {
                                    val body = importer.refreshTokens()
                                    val json = runCatching { JSONObject(body) }.getOrNull()
                                    if (json?.optBoolean("ok") == true && json.optBoolean("hasToken")) {
                                        account.save(body)
                                        body
                                    } else null
                                }
                            ).run(24) { line ->
                                lastLine = line
                                if (line.startsWith("neuester:")) newest = line.removePrefix("neuester:").trim()
                                if (line.contains("Report(s)")) {
                                    reports = Regex("""(\d+) Report\(s\)""")
                                        .find(line)?.groupValues?.get(1)?.toIntOrNull() ?: reports
                                }
                            }
                            statusMsg = when {
                                newest.isNotEmpty() -> newest
                                reports > 0 -> "$reports Report(s)"
                                else -> lastLine.ifBlank { "No new sighting" }
                            }
                            me.kavishdevar.librepods.debug.FindMyAutoRefresh.recordRun(context, statusMsg)
                            Log.i(TAG, "Find My sync finished: $statusMsg")
                        }.onFailure { err ->
                            statusMsg = "Error: ${err.message ?: err.javaClass.simpleName}"
                            me.kavishdevar.librepods.debug.FindMyAutoRefresh.recordRun(context, statusMsg)
                            Log.w(TAG, "Find My sync failed", err)
                        }
                        colorOsForceSyncFlow.value = System.nanoTime()
                        runCatching {
                            context.sendBroadcast(
                                android.content.Intent("me.kavishdevar.librepods.COLOROS_FINDMY_UPDATED")
                                    .setPackage(MY_DEVICES)
                                    .putExtra("status", statusMsg)
                            )
                        }
                    }
                }
                "record_toggle" -> {
                    val repo = (context.applicationContext as? me.kavishdevar.librepods.LibrePodsApplication)?.recordingRepository
                    if (value == 1) {
                        if (device.connectionState.value == ConnectionState.CONNECTED && repo != null) {
                            device.startRecording(repo.createRecording())
                        } else {
                            colorOsForceSyncFlow.value = System.nanoTime()
                        }
                    } else {
                        device.stopRecording()
                        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
                            delay(1300)
                            broadcastRecordingsList(context)
                        }
                    }
                }
                "play_recording" -> {
                    val repo = (context.applicationContext as? me.kavishdevar.librepods.LibrePodsApplication)?.recordingRepository
                    val list = repo?.recordings().orEmpty()
                    runCatching { activeRecPlayer?.stop(); activeRecPlayer?.release() }
                    activeRecPlayer = null
                    if (activeRecIndex == value) {
                        activeRecIndex = -1
                    } else if (value in list.indices) {
                        activeRecIndex = value
                        runCatching {
                            activeRecPlayer = android.media.MediaPlayer().apply {
                                setDataSource(list[value].file.absolutePath)
                                prepare()
                                setOnCompletionListener {
                                    activeRecIndex = -1
                                    release()
                                    activeRecPlayer = null
                                }
                                start()
                            }
                        }
                    }
                }
                "delete_recording" -> {
                    val repo = (context.applicationContext as? me.kavishdevar.librepods.LibrePodsApplication)?.recordingRepository
                    val list = repo?.recordings().orEmpty()
                    if (value in list.indices) {
                        if (activeRecIndex == value) {
                            runCatching { activeRecPlayer?.stop(); activeRecPlayer?.release() }
                            activeRecPlayer = null
                            activeRecIndex = -1
                        }
                        repo?.delete(list[value])
                        broadcastRecordingsList(context)
                    }
                }
                "rename_recording" -> {
                    val newName = intent.getStringExtra("extra_text")?.trim()?.replace(Regex("[^a-zA-Z0-9 _-]"), "")
                    val repo = (context.applicationContext as? me.kavishdevar.librepods.LibrePodsApplication)?.recordingRepository
                    val list = repo?.recordings().orEmpty()
                    if (!newName.isNullOrBlank() && value in list.indices) {
                        val file = list[value].file
                        val ext = file.extension.ifBlank { "wav" }
                        val target = java.io.File(file.parentFile, "$newName.$ext")
                        if (!target.exists()) file.renameTo(target)
                        broadcastRecordingsList(context)
                    }
                }
                "share_recording" -> {
                    val repo = (context.applicationContext as? me.kavishdevar.librepods.LibrePodsApplication)?.recordingRepository
                    val list = repo?.recordings().orEmpty()
                    if (value in list.indices) {
                        runCatching {
                            val file = list[value].file
                            val uri = androidx.core.content.FileProvider.getUriForFile(
                                context,
                                "${me.kavishdevar.librepods.BuildConfig.APPLICATION_ID}.provider",
                                file
                            )
                            val share = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                                type = "audio/wav"
                                putExtra(android.content.Intent.EXTRA_STREAM, uri)
                                clipData = android.content.ClipData.newRawUri(file.name, uri)
                                addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            }
                            context.startActivity(
                                android.content.Intent.createChooser(share, file.nameWithoutExtension)
                                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            )
                        }.onFailure { Log.w(TAG, "Share recording failed", it) }
                    }
                }
                "tr_enabled", "tr_amp", "tr_bal", "tr_tone", "tr_anr", "tr_boost" -> {
                    val cur = me.kavishdevar.librepods.core.bluetooth.att.types
                        .parseTransparencySettingsResponse(device.state.value.transparencyData)
                    val en = if (kind == "tr_enabled") value == 1 else (cur?.enabled ?: false)
                    val amp = if (kind == "tr_amp") value.coerceIn(-100, 100) / 100f else (cur?.netAmplification ?: 0.5f)
                    val bal = if (kind == "tr_bal") value.coerceIn(-100, 100) / 100f else (cur?.balance ?: 0f)
                    val tone = if (kind == "tr_tone") value.coerceIn(-100, 100) / 100f else (cur?.leftTone ?: 0f)
                    val anr = if (kind == "tr_anr") value.coerceIn(0, 100) / 100f else (cur?.leftAmbientNoiseReduction ?: 0f)
                    val boost = if (kind == "tr_boost") value == 1 else (cur?.leftConversationBoost ?: false)
                    val eqArr = cur?.leftEQ ?: FloatArray(8)
                    val updated = me.kavishdevar.librepods.core.bluetooth.att.types.TransparencySettings(
                        enabled = en,
                        leftEQ = eqArr,
                        rightEQ = eqArr,
                        leftAmplification = amp + if (bal < 0f) -bal else 0f,
                        rightAmplification = amp + if (bal > 0f) bal else 0f,
                        leftTone = tone,
                        rightTone = tone,
                        leftConversationBoost = boost,
                        rightConversationBoost = boost,
                        leftAmbientNoiseReduction = anr,
                        rightAmbientNoiseReduction = anr,
                        netAmplification = amp,
                        balance = bal
                    )
                    me.kavishdevar.librepods.core.bluetooth.att.types.sendTransparencySettings(
                        writer = { handle, bytes ->
                            kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
                                device.writeATTCharacteristic(handle, bytes)
                            }
                        },
                        transparencySettings = updated
                    )
                }
                "media" -> {
                    val enabled = value == 1
                    me.kavishdevar.librepods.services.PrivilegedServiceHolder.setConnectionPolicy(
                        context,
                        device.macAddress.value,
                        android.bluetooth.BluetoothProfile.A2DP,
                        if (enabled) 100 else 0
                    )
                    if (enabled) device.connectA2dp() else device.disconnectAudio()
                    Log.i(TAG, "ColorOS Media Audio (A2DP) set to $enabled")
                }
                "phone" -> {
                    val enabled = value == 1
                    device.setHfpEnabled(enabled)
                    me.kavishdevar.librepods.services.PrivilegedServiceHolder.setConnectionPolicy(
                        context,
                        device.macAddress.value,
                        android.bluetooth.BluetoothProfile.HEADSET,
                        if (enabled) 100 else 0
                    )
                    Log.i(TAG, "ColorOS Phone calls (HFP) set to $enabled")
                }
                "volsync" -> {
                    val enabled = value == 1
                    Thread {
                        runCatching {
                            val appliedLive = runCatching {
                                val cls = Class.forName("android.bluetooth.OplusBluetoothDevice")
                                val inst = cls.getConstructor(android.bluetooth.BluetoothDevice::class.java)
                                    .newInstance(device.bluetoothDevice)
                                cls.getMethod("setAbsoluteVolumeOn", java.lang.Boolean.TYPE)
                                    .invoke(inst, enabled) as? Boolean ?: false
                            }.getOrDefault(false)
                            if (!appliedLive) {
                                me.kavishdevar.librepods.presentation.activities
                                    .writeAbsoluteVolumeToXml(device.macAddress.value, enabled)
                            }
                            Log.i(TAG, "ColorOS Device volume sync set to $enabled (live=$appliedLive)")
                        }.onFailure { Log.w(TAG, "Could not set Device volume sync", it) }
                    }.start()
                }
            }
            val nonSettingKinds = setOf(
                "test_head_gesture", "head_tracking", "recenter_head",
                "hr_measure", "workout_toggle",
                "nearby_start", "nearby_stop", "nearby_play_sound", "findmy_sync_now", "findmy_sign_out",
                "case_sounds", "case_sounds_refresh",
                "record_toggle", "play_recording", "delete_recording", "rename_recording", "share_recording"
            )
            if (kind !in nonSettingKinds) {
                me.kavishdevar.librepods.utils.SettingsSavedToast.show(context)
            }
        }
    }
    context.registerReceiver(
        receiver,
        android.content.IntentFilter(ACTION_COLOROS_CONTROL),
        android.content.Context.RECEIVER_EXPORTED
    )
    return receiver
}
