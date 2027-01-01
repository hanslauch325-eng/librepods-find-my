package me.kavishdevar.librepods.xposed.findhub

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.location.LocationManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import me.kavishdevar.librepods.LibrePodsApplication
import me.kavishdevar.librepods.core.bluetooth.MacAddress
import me.kavishdevar.librepods.core.devices.AppleDevice
import me.kavishdevar.librepods.core.devices.BatteryComponent
import me.kavishdevar.librepods.core.devices.ConnectionState
import me.kavishdevar.librepods.core.devices.Device
import me.kavishdevar.librepods.debug.FindMyKeyVault
import me.kavishdevar.librepods.findmy.BudSoundPlayer
import me.kavishdevar.librepods.findmy.BudSoundTarget
import me.kavishdevar.librepods.findmy.CaseSoundMode
import me.kavishdevar.librepods.findmy.CaseSoundPlayer
import me.kavishdevar.librepods.findmy.NearbyFinder
import me.kavishdevar.librepods.findmy.NearbyTargetKind
import me.kavishdevar.librepods.presentation.components.apple.readItems
import me.kavishdevar.librepods.xposed.coloros.sendColorOsControl
import org.json.JSONObject
import kotlin.math.pow

private const val TAG = "FindHubBridge"

internal const val FINDHUB_PACKAGE = "com.google.android.apps.adm"
internal const val FINDHUB_CANONIC_PREFIX = "librepods-airpods-"

internal const val ACTION_FINDHUB_STATE = "me.kavishdevar.librepods.FINDHUB_STATE"
internal const val ACTION_FINDHUB_COMMAND = "me.kavishdevar.librepods.FINDHUB_COMMAND"
internal const val EXTRA_FINDHUB_STATE_JSON = "state_json"
internal const val EXTRA_FINDHUB_CMD_KIND = "kind"
internal const val EXTRA_FINDHUB_CMD_COMPONENT = "component"
internal const val EXTRA_FINDHUB_CMD_MAC = "mac"

internal const val PREF_FINDHUB_ENABLED = "findhub_integration_enabled"
internal const val PREF_FINDHUB_STATE = "findhub_airpods_state"

/** Component codes matching Google Spot's DeviceComponent enum (Lucm). */
internal object FindHubComponent {
    const val UNSPECIFIED = 0 // ALL / BOTH
    const val RIGHT = 1
    const val LEFT = 2
    const val CASE = 3
}

/** Ringing state codes matching Google Spot's LocalRingingState enum (Lqgy). */
internal object FindHubRingState {
    const val STOPPED = 0
    const val STARTING = 1
    const val RINGING = 2
    const val STOPPING = 3
}

object FindHubIntegrationPrefs {
    private const val LOCAL_PREFS = "librepods_findhub_ui"

    fun isEnabled(context: Context): Boolean =
        context.getSharedPreferences(LOCAL_PREFS, Context.MODE_PRIVATE)
            .getBoolean(PREF_FINDHUB_ENABLED, true)

    fun setEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(LOCAL_PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(PREF_FINDHUB_ENABLED, enabled).apply()
        runCatching {
            val service = me.kavishdevar.librepods.utils.XposedServiceHolder.bindings.value
                ?: return@runCatching
            service.getRemotePreferences("me.kavishdevar.librepods")
                .edit().putBoolean(PREF_FINDHUB_ENABLED, enabled).commit()
        }.onFailure { Log.w(TAG, "Failed to sync Find Hub toggle to RemotePreferences", it) }
    }
}

internal data class FindHubAirPodsState(
    val enabled: Boolean = true,
    val canonicId: String = "",
    val macAddress: String = "",
    val deviceName: String = "AirPods",
    val isConnected: Boolean = false,
    val leftBattery: Int = -1,
    val rightBattery: Int = -1,
    val caseBattery: Int = -1,
    val latitude: Double = Double.NaN,
    val longitude: Double = Double.NaN,
    val accuracyMeters: Float = 15f,
    val locationTimestampMs: Long = 0L,
    val ringingState: Int = FindHubRingState.STOPPED,
    val ringingComponent: Int = FindHubComponent.UNSPECIFIED,
    val nearbyActive: Boolean = false,
    val nearbyRssi: Int = -127,
    val nearbySignalStrength: Double = 0.0,
    val nearbyDistanceMeters: Double = -1.0,
    val updatedAtMs: Long = 0L
) {
    val hasValidLocation: Boolean
        get() = !latitude.isNaN() && !longitude.isNaN() &&
            (latitude != 0.0 || longitude != 0.0) &&
            latitude in -90.0..90.0 && longitude in -180.0..180.0

    fun encode(): String = JSONObject().apply {
        put("enabled", enabled)
        put("canonicId", canonicId)
        put("mac", macAddress)
        put("name", deviceName)
        put("connected", isConnected)
        put("leftBat", leftBattery)
        put("rightBat", rightBattery)
        put("caseBat", caseBattery)
        if (hasValidLocation) {
            put("lat", latitude)
            put("lng", longitude)
            put("acc", accuracyMeters.toDouble())
            put("locTs", locationTimestampMs)
        }
        put("ringState", ringingState)
        put("ringComp", ringingComponent)
        put("nearbyActive", nearbyActive)
        put("nearbyRssi", nearbyRssi)
        put("nearbySig", nearbySignalStrength)
        put("nearbyDist", nearbyDistanceMeters)
        put("ts", updatedAtMs)
    }.toString()

    companion object {
        fun decode(raw: String?): FindHubAirPodsState? {
            if (raw.isNullOrBlank()) return null
            return runCatching {
                val j = JSONObject(raw)
                FindHubAirPodsState(
                    enabled = j.optBoolean("enabled", true),
                    canonicId = j.optString("canonicId", ""),
                    macAddress = j.optString("mac", ""),
                    deviceName = j.optString("name", "AirPods"),
                    isConnected = j.optBoolean("connected", false),
                    leftBattery = j.optInt("leftBat", -1),
                    rightBattery = j.optInt("rightBat", -1),
                    caseBattery = j.optInt("caseBat", -1),
                    latitude = if (j.has("lat")) j.optDouble("lat", Double.NaN) else Double.NaN,
                    longitude = if (j.has("lng")) j.optDouble("lng", Double.NaN) else Double.NaN,
                    accuracyMeters = j.optDouble("acc", 15.0).toFloat(),
                    locationTimestampMs = j.optLong("locTs", 0L),
                    ringingState = j.optInt("ringState", FindHubRingState.STOPPED),
                    ringingComponent = j.optInt("ringComp", FindHubComponent.UNSPECIFIED),
                    nearbyActive = j.optBoolean("nearbyActive", false),
                    nearbyRssi = j.optInt("nearbyRssi", -127),
                    nearbySignalStrength = j.optDouble("nearbySig", 0.0),
                    nearbyDistanceMeters = j.optDouble("nearbyDist", -1.0),
                    updatedAtMs = j.optLong("ts", 0L)
                )
            }.getOrNull()
        }
    }
}

/**
 * Runs inside [me.kavishdevar.librepods.services.LibrePodsService]:
 * - Publishes live AirPods metadata, battery, Find My location, ringing state and BLE nearby
 *   proximity into RemotePreferences and live broadcasts for Google Find Hub.
 * - Handles Play Sound / Stop Sound and Nearby Finding start/stop commands sent by [FindHubHooks].
 */
class FindHubServiceBridge(
    private val context: Context,
    private val scope: CoroutineScope,
    private val devices: StateFlow<Map<MacAddress, Device<*, *, *>>>
) {
    private val appCtx = context.applicationContext
    private var publishJob: Job? = null
    private var nearbyCollectJob: Job? = null
    private var commandReceiver: BroadcastReceiver? = null

    private var nearbyFinder: NearbyFinder? = null
    private var budSoundPlayer: BudSoundPlayer? = null
    private var caseSoundPlayer: CaseSoundPlayer? = null

    private val liveRingingState = MutableStateFlow(FindHubRingState.STOPPED to FindHubComponent.UNSPECIFIED)
    private val liveNearbyState = MutableStateFlow(NearbySnapshot())

    private data class NearbySnapshot(
        val active: Boolean = false,
        val rssi: Int = -127,
        val signalStrength: Double = 0.0,
        val distanceMeters: Double = -1.0
    )

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    fun start() {
        registerCommandReceiver()
        startPublishing()
    }

    fun stop() {
        publishJob?.cancel()
        publishJob = null
        stopNearbySession()
        commandReceiver?.let { runCatching { context.unregisterReceiver(it) } }
        commandReceiver = null
    }

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    private fun registerCommandReceiver() {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                if (intent?.action != ACTION_FINDHUB_COMMAND) return
                val kind = intent.getStringExtra(EXTRA_FINDHUB_CMD_KIND) ?: return
                val component = intent.getIntExtra(EXTRA_FINDHUB_CMD_COMPONENT, FindHubComponent.UNSPECIFIED)
                Log.i(TAG, "Received Find Hub command: kind=$kind component=$component")
                when (kind) {
                    "ring_start" -> handleRingStart(component)
                    "ring_stop" -> handleRingStop()
                    "nearby_start" -> startNearbySession()
                    "nearby_stop" -> stopNearbySession()
                    "warm_up_and_refresh" -> {
                        scope.launch(Dispatchers.IO) { publishOnce() }
                        warmUpCasePlayer()
                    }
                    "refresh_state" -> scope.launch(Dispatchers.IO) { publishOnce() }
                }
            }
        }
        val filter = IntentFilter(ACTION_FINDHUB_COMMAND)
        if (Build.VERSION.SDK_INT >= 33) {
            context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            context.registerReceiver(receiver, filter)
        }
        commandReceiver = receiver
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private fun startPublishing() {
        publishJob?.cancel()
        publishJob = scope.launch(Dispatchers.IO) {
            devices.flatMapLatest { map ->
                val apple = map.values.filterIsInstance<AppleDevice>()
                    .firstOrNull { it.connectionState.value == ConnectionState.CONNECTED }
                    ?: map.values.filterIsInstance<AppleDevice>().firstOrNull()
                if (apple == null) {
                    flowOf(null)
                } else {
                    combine(
                        apple.connectionState,
                        apple.state,
                        apple.metadata,
                        liveRingingState,
                        liveNearbyState
                    ) { conn, st, meta, ring, nearby ->
                        buildState(apple, conn, st, meta, ring, nearby)
                    }
                }
            }.collect { state ->
                if (state != null) {
                    persistAndBroadcast(state)
                }
            }
        }
    }

    private fun publishOnce() {
        val apple = devices.value.values.filterIsInstance<AppleDevice>()
            .firstOrNull { it.connectionState.value == ConnectionState.CONNECTED }
            ?: devices.value.values.filterIsInstance<AppleDevice>().firstOrNull()
            ?: return
        val state = buildState(
            apple,
            apple.connectionState.value,
            apple.state.value,
            apple.metadata.value,
            liveRingingState.value,
            liveNearbyState.value
        )
        persistAndBroadcast(state)
    }

    private fun buildState(
        device: AppleDevice,
        conn: ConnectionState,
        st: me.kavishdevar.librepods.core.devices.AppleState,
        meta: me.kavishdevar.librepods.core.devices.AppleMetadata,
        ring: Pair<Int, Int>,
        nearby: NearbySnapshot
    ): FindHubAirPodsState {
        val mac = device.macAddress.value.uppercase()
        val leftBat = st.battery.firstOrNull { it.component == BatteryComponent.LEFT }?.level ?: -1
        val rightBat = st.battery.firstOrNull { it.component == BatteryComponent.RIGHT }?.level ?: -1
        val caseBat = st.battery.firstOrNull { it.component == BatteryComponent.CASE }?.level ?: -1
        val loc = resolveBestLocation(conn == ConnectionState.CONNECTED)
        return FindHubAirPodsState(
            enabled = FindHubIntegrationPrefs.isEnabled(appCtx),
            canonicId = "$FINDHUB_CANONIC_PREFIX$mac",
            macAddress = mac,
            deviceName = meta.name.ifBlank { "AirPods" },
            isConnected = conn == ConnectionState.CONNECTED,
            leftBattery = leftBat,
            rightBattery = rightBat,
            caseBattery = caseBat,
            latitude = loc.lat,
            longitude = loc.lng,
            accuracyMeters = loc.acc,
            locationTimestampMs = loc.tsMs,
            ringingState = ring.first,
            ringingComponent = ring.second,
            nearbyActive = nearby.active,
            nearbyRssi = nearby.rssi,
            nearbySignalStrength = nearby.signalStrength,
            nearbyDistanceMeters = nearby.distanceMeters,
            updatedAtMs = System.currentTimeMillis()
        )
    }

    private data class ResolvedLoc(
        val lat: Double = Double.NaN,
        val lng: Double = Double.NaN,
        val acc: Float = 15f,
        val tsMs: Long = 0L
    )

    @SuppressLint("MissingPermission")
    private fun resolveBestLocation(isConnected: Boolean): ResolvedLoc {
        var best = ResolvedLoc()
        runCatching {
            val keys = FindMyKeyVault(appCtx)
            val locs = FindMyKeyVault.forLocation(appCtx)
            val items = readItems(keys, locs).first
            val sightings = (appCtx as? LibrePodsApplication)?.leftBehindMonitor?.state?.value?.targetSightings.orEmpty()
            for (item in items) {
                val kind = when (item.record.lowercase()) {
                    "left" -> NearbyTargetKind.LEFT_BUD
                    "right" -> NearbyTargetKind.RIGHT_BUD
                    else -> NearbyTargetKind.CASE
                }
                val s = sightings[kind]
                if (s?.location != null && s.timestampMs > best.tsMs) {
                    best = ResolvedLoc(s.location.latitude, s.location.longitude, 15f, s.timestampMs)
                }
                val pt = item.latest
                if (pt != null && pt.publishedAtEpochMs > best.tsMs) {
                    best = ResolvedLoc(pt.latitude, pt.longitude, 20f, pt.publishedAtEpochMs)
                }
            }
        }
        // When AirPods are actively connected right now, fall back to the phone's last known location
        // if no fresher Find My sighting exists.
        if (!best.lat.isNaN() && !best.lng.isNaN()) return best
        if (isConnected) {
            runCatching {
                val lm = appCtx.getSystemService(LocationManager::class.java) ?: return@runCatching
                val providers = listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER)
                val last = providers.mapNotNull { runCatching { lm.getLastKnownLocation(it) }.getOrNull() }
                    .maxByOrNull { it.time }
                if (last != null) {
                    best = ResolvedLoc(last.latitude, last.longitude, last.accuracy.coerceAtLeast(10f), last.time)
                }
            }
        }
        return best
    }

    private fun persistAndBroadcast(state: FindHubAirPodsState) {
        val json = state.encode()
        runCatching {
            val service = me.kavishdevar.librepods.utils.XposedServiceHolder.bindings.value
                ?: return@runCatching
            service.getRemotePreferences("me.kavishdevar.librepods")
                .edit()
                .putBoolean(PREF_FINDHUB_ENABLED, state.enabled)
                .putString(PREF_FINDHUB_STATE, json)
                .commit()
        }.onFailure { Log.w(TAG, "Failed to persist Find Hub state", it) }

        runCatching {
            val intent = Intent(ACTION_FINDHUB_STATE)
                .setPackage(FINDHUB_PACKAGE)
                .putExtra(EXTRA_FINDHUB_STATE_JSON, json)
            appCtx.sendColorOsControl(intent)
        }.onFailure { Log.w(TAG, "Failed to broadcast Find Hub state", it) }
    }

    private fun ensurePlayers() {
        if (budSoundPlayer == null) {
            budSoundPlayer = BudSoundPlayer(appCtx).apply { startMonitoring() }
        }
        if (caseSoundPlayer == null) {
            caseSoundPlayer = CaseSoundPlayer.getInstance(appCtx).apply {
                setMode(CaseSoundMode.AUTO)
                refreshOwnerBridgeStatus()
            }
        }
    }

    private fun warmUpCasePlayer() {
        ensurePlayers()
        val caseP = caseSoundPlayer ?: return
        val reading = nearbyFinder?.state?.value?.targets?.get(NearbyTargetKind.CASE)
        caseP.warmUp(
            preferredDevice = nearbyFinder?.latestDeviceFor(NearbyTargetKind.CASE),
            preferredMac = reading?.matchedMac,
            fmnaState = nearbyFinder?.latestFmnaStateFor(NearbyTargetKind.CASE)
        )
    }

    private fun handleRingStart(component: Int) {
        ensurePlayers()
        val bud = budSoundPlayer ?: return
        val caseP = caseSoundPlayer ?: return
        liveRingingState.value = FindHubRingState.STARTING to component
        // Determine if both buds are currently inside the case -> ring the Case when UNSPECIFIED.
        val apple = devices.value.values.filterIsInstance<AppleDevice>()
            .firstOrNull { it.connectionState.value == ConnectionState.CONNECTED }
        val allInCase = apple == null || apple.state.value.componentState.let { comps ->
            comps.isNotEmpty() && comps.all { it.status == me.kavishdevar.librepods.core.devices.ComponentStatus.IN_CASE }
        }
        val effectiveComp = if (component == FindHubComponent.UNSPECIFIED && allInCase) {
            FindHubComponent.CASE
        } else component
        when (effectiveComp) {
            FindHubComponent.CASE -> {
                bud.stop("findhub_case_ring")
                val reading = nearbyFinder?.state?.value?.targets?.get(NearbyTargetKind.CASE)
                caseP.startSound(
                    preferredDevice = nearbyFinder?.latestDeviceFor(NearbyTargetKind.CASE),
                    preferredMac = reading?.matchedMac,
                    fmnaState = nearbyFinder?.latestFmnaStateFor(NearbyTargetKind.CASE)
                )
            }
            FindHubComponent.LEFT -> {
                caseP.stopSound()
                bud.play(BudSoundTarget.LEFT)
            }
            FindHubComponent.RIGHT -> {
                caseP.stopSound()
                bud.play(BudSoundTarget.RIGHT)
            }
            else -> {
                caseP.stopSound()
                bud.play(BudSoundTarget.BOTH)
            }
        }
        ensureStateCollector(startScan = false)
    }

    private fun handleRingStop() {
        liveRingingState.value = FindHubRingState.STOPPING to liveRingingState.value.second
        budSoundPlayer?.stop("findhub_stop")
        caseSoundPlayer?.stopSound()
        liveRingingState.value = FindHubRingState.STOPPED to FindHubComponent.UNSPECIFIED
    }

    private fun startNearbySession() {
        ensurePlayers()
        if (nearbyFinder == null) {
            nearbyFinder = NearbyFinder.getInstance(appCtx)
        }
        nearbyFinder?.acquire("findhub")
        liveNearbyState.value = liveNearbyState.value.copy(active = true)
        ensureStateCollector(startScan = true)
        Log.i(TAG, "Find Hub NearbyFinder session started")
    }

    private fun ensureStateCollector(startScan: Boolean) {
        if (nearbyCollectJob?.isActive == true) return
        ensurePlayers()
        val finder = nearbyFinder ?: NearbyFinder.getInstance(appCtx).also {
            nearbyFinder = it
            if (startScan) it.acquire("findhub")
        }
        val bud = budSoundPlayer ?: return
        val caseP = caseSoundPlayer ?: return

        nearbyCollectJob = scope.launch(Dispatchers.Default) {
            val startedAt = SystemClock.elapsedRealtime()
            combine(finder.state, bud.state, caseP.state) { fSt, bSt, cSt -> Triple(fSt, bSt, cSt) }
                .collect { (fSt, bSt, cSt) ->
                    if (SystemClock.elapsedRealtime() - startedAt > 10 * 60_000L) {
                        stopNearbySession()
                        return@collect
                    }
                    val ringState = when {
                        bSt.isPlaying || cSt.isPlaying -> FindHubRingState.RINGING
                        cSt.isBusy -> FindHubRingState.STARTING
                        else -> FindHubRingState.STOPPED
                    }
                    val ringComp = when {
                        cSt.isPlaying || cSt.isBusy -> FindHubComponent.CASE
                        bSt.isPlaying && bSt.activeTarget == BudSoundTarget.LEFT -> FindHubComponent.LEFT
                        bSt.isPlaying && bSt.activeTarget == BudSoundTarget.RIGHT -> FindHubComponent.RIGHT
                        bSt.isPlaying -> FindHubComponent.UNSPECIFIED
                        else -> FindHubComponent.UNSPECIFIED
                    }
                    liveRingingState.value = ringState to ringComp

                    // Pick strongest fresh reading across case + buds for Find Hub's ProximityData.
                    val bestTarget = fSt.targets.values
                        .filter { !it.isStale && (it.smoothedRssi != null || it.rawRssi != null) }
                        .maxByOrNull { it.smoothedRssi ?: it.rawRssi?.toFloat() ?: -127f }
                    val rssi = bestTarget?.smoothedRssi?.toInt() ?: bestTarget?.rawRssi ?: -127
                    val signal = bestTarget?.signalLevel?.toDouble()?.coerceIn(0.0, 1.0) ?: 0.0
                    val dist = if (bestTarget != null && rssi > -110) {
                        // Simple log-distance path loss estimate (txPower ~ -59 dBm, n ~ 2.2)
                        10.0.pow((-59.0 - rssi) / (10.0 * 2.2)).coerceIn(0.2, 25.0)
                    } else -1.0
                    liveNearbyState.value = NearbySnapshot(
                        active = fSt.isScanning,
                        rssi = rssi,
                        signalStrength = signal,
                        distanceMeters = dist
                    )
                }
        }
    }

    private fun stopNearbySession() {
        nearbyCollectJob?.cancel()
        nearbyCollectJob = null
        nearbyFinder?.release("findhub")
        nearbyFinder = null
        liveNearbyState.value = NearbySnapshot(active = false)
        Log.i(TAG, "Find Hub NearbyFinder session stopped")
    }
}
