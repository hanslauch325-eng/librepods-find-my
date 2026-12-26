/*
    LibrePods - AirPods liberated from Apple’s ecosystem
    Copyright (C) 2025 LibrePods contributors

    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    any later version.

    This program is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
    GNU General Public License for more details.

    You should have received a copy of the GNU General Public License
    along with this program.  If not, see <https://www.gnu.org/licenses/>.
*/

package me.kavishdevar.librepods.findmy

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.PendingIntent
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import me.kavishdevar.librepods.LibrePodsApplication
import me.kavishdevar.librepods.core.bluetooth.aacp.types.MagicKeyType
import me.kavishdevar.librepods.core.devices.AppleDevice
import me.kavishdevar.librepods.core.devices.Battery
import me.kavishdevar.librepods.core.devices.BatteryComponent
import me.kavishdevar.librepods.core.devices.BatterySource
import me.kavishdevar.librepods.core.devices.BatteryStatus
import me.kavishdevar.librepods.core.devices.ComponentStatus
import me.kavishdevar.librepods.core.devices.ConnectionState
import me.kavishdevar.librepods.core.devices.DeviceComponent
import me.kavishdevar.librepods.core.findmy.BeaconRatchet
import me.kavishdevar.librepods.services.LibrePodsService
import me.kavishdevar.librepods.utils.OwnerConfigStore
import org.lsposed.hiddenapibypass.HiddenApiBypass
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * Periodic + reactive Owner Keep-Alive & BLE Case Battery manager (Phase 1 – normal LibrePods).
 *
 * Verified against iOS `sysdiagnose` (`bluetoothd-hci-latest.pklg` & `searchpartyd`/`#durian`):
 * - **Owner Keep-Alive GATT channel:** `0xFD44` -> `4F860002-943B-49EF-BED4-2F730304427A` (CCCD `02 00`)
 *   - `01 09 02` (`HE(T) Get Multi Status`) -> `01 0C 02 <4B>`
 *   - `01 03 02 0F 00` (`HE(T) Set Near Owner Timeout`, 15 min) -> `01 0B 02 03 02 00 00`
 *   - `01 02 02 01` (`HE(T) Leashing`) -> `01 0B 02 02 02 00 00`
 *   - `01 08 02 <8B LE AppleEpochSec>` (`HE(T) Set Central Reference Time`) -> `01 0B 02 08 02 00 00`
 * - **Case Battery sources (priority order):**
 *   1. Live AAP (`BatterySource.AACP`) while Buds are in the Case / connected.
 *   2. Standard BLE Battery Service (`0x180F` -> `0x2A19` / `0x2A1A`) if exposed by Case firmware.
 *   3. Encrypted Continuity Case Advertisement (`0x004C` type `0x07`, subtype `0x06`, AES-ECB via `ENC_KEY`),
 *      which Apple's `AABatteryMonitorDaemon` (`sFL: 0x2 < CaseAdv >`) uses for exact 0–100% + charging state.
 *   4. Coarse 2-bit fallback from Find My `0x12` status byte (bits 6–7: Full / Medium / Low / Critical).
 *
 * All Case GATT sessions are serialized through [CaseGattCoordinator] so manual Case Sound or
 * Case Charging Sound operations always take priority over background keep-alives.
 */
class OwnerKeepAliveManager(context: Context) {

    companion object {
        private const val TAG = "OwnerKeepAlive"
        private const val PREFS_NAME = "owner_keep_alive_prefs"
        private const val KEY_ENABLED = "enabled"
        private const val KEY_INTERVAL_MIN = "interval_min"
        private const val KEY_LAST_PING_MS = "last_ping_ms"
        private const val KEY_LAST_PING_OK = "last_ping_ok"
        private const val KEY_LAST_PING_TRIGGER = "last_ping_trigger"
        private const val KEY_BLE_BAT_PERCENT = "ble_bat_percent"
        private const val KEY_BLE_BAT_CHARGING = "ble_bat_charging"
        private const val KEY_BLE_BAT_SOURCE = "ble_bat_source"
        private const val KEY_BLE_BAT_TS = "ble_bat_ts"
        private const val KEY_BLE_BAT_HEX = "ble_bat_hex"
        private const val KEY_AAP_BAT_PERCENT = "aap_bat_percent"
        private const val KEY_AAP_BAT_CHARGING = "aap_bat_charging"
        private const val KEY_AAP_BAT_TS = "aap_bat_ts"
        private const val KEY_COARSE_BAT_ORD = "coarse_bat_ord"
        private const val KEY_COARSE_BAT_TS = "coarse_bat_ts"
        private const val KEY_COARSE_BAT_HEX = "coarse_bat_hex"
        private const val KEY_ENC_KEY_HEX = "persisted_enc_key_hex"
        private const val KEY_LAST_TARGET_MAC = "last_target_mac"
        private const val KEY_LAST_TARGET_MAC_TS = "last_target_mac_ts"

        private const val ALARM_REQUEST_CODE = 44010
        private const val WAKELOCK_TIMEOUT_MS = 70_000L

        private const val LTK_PREFS = "case_owner_ltk_sync"
        private const val KEY_LEARNED_STEP = "learned_step"
        private const val KEY_LEARNED_AT_MS = "learned_at_ms"
        private const val STAGE2_FLAG_PATH = "/data/misc/bluetooth/librepods_stage2"

        private const val SCAN_TIMEOUT_MS = 6_000L
        private const val POST_PING_CASE_ADV_LISTEN_MS = 12_000L
        private const val GATT_CONNECT_TIMEOUT_MS = 5_000L
        private const val DIRECT_CONNECT_TIMEOUT_MS = 4_500L
        private const val GATT_POST_CONNECT_TIMEOUT_MS = 11_000L
        private const val COLOROS_ALARM_WINDOW_LEAD_MS = 150_000L // 2.5 min lead for ColorOS +7.5m alarm alignment
        private const val FAST_RETRY_DELAY_MS = 120_000L
        private const val LAST_MAC_DIRECT_TTL_MS = 24 * 60 * 60_000L
        private const val DIRECT_MAC_TTL_MS = 45_000L
        private const val TABLE_CACHE_TTL_MS = 5 * 60_000L
        private const val REACTIVE_COOLDOWN_MS = 75_000L
        private const val CONNECTION_EVENT_COOLDOWN_MS = 15_000L
        private const val ON_CONNECT_DELAY_MS = 1_500L
        private const val ON_DISCONNECT_DELAY_MS = 2_000L
        private const val MAX_BACKOFF_MULTIPLIER = 1
        private const val AAP_FRESHNESS_MS = 120_000L
        private const val APPLE_EPOCH_OFFSET_SECONDS = 978_307_200L

        val UUID_SVC_BATTERY: UUID = UUID.fromString("0000180f-0000-1000-8000-00805f9b34fb")
        val UUID_CHAR_BATTERY_LEVEL: UUID = UUID.fromString("00002a19-0000-1000-8000-00805f9b34fb")
        val UUID_CHAR_BATTERY_POWER_STATE: UUID = UUID.fromString("00002a1a-0000-1000-8000-00805f9b34fb")
        val UUID_SVC_FD44: UUID = UUID.fromString("0000fd44-0000-1000-8000-00805f9b34fb")
        val UUID_CHAR_OWNER_CONFIG: UUID = UUID.fromString("4f860002-943b-49ef-bed4-2f730304427a")
        val UUID_CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        private val CMD_GET_MULTI_STATUS = byteArrayOf(0x01, 0x09, 0x02)
        private val CMD_SET_NEAR_OWNER_TIMEOUT_15M = byteArrayOf(0x01, 0x03, 0x02, 0x0F, 0x00)
        private val CMD_SET_LEASHING_ON = byteArrayOf(0x01, 0x02, 0x02, 0x01)

        @Volatile
        private var hiddenApiUnlocked = false
    }

    private val appContext = context.applicationContext
    private val bluetoothManager =
        appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val alarmManager =
        appContext.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
    private val powerManager =
        appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
    private val handler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val wakeLockLock = Any()
    private var activeWakeLock: PowerManager.WakeLock? = null

    private val _state = MutableStateFlow(loadPersistedState())
    val state: StateFlow<OwnerKeepAliveState> = _state.asStateFlow()

    private var serviceRunning = false
    private var schedulerJob: Job? = null
    private var debugModeObserverJob: Job? = null
    private var connectionTriggerJob: Job? = null
    private var activePingJob: Job? = null
    private var activeLease: CaseGattCoordinator.Lease? = null

    @Volatile
    private var activeGatt: BluetoothGatt? = null
    @Volatile
    private var activeScanCallback: ScanCallback? = null

    @Volatile
    private var cachedTable: FindMyBeaconMatcher.BeaconTargetTable? = null
    @Volatile
    private var cachedTableAtMs: Long = 0L

    private var lastVerifiedMac: String? = null
    private var lastVerifiedDevice: BluetoothDevice? = null
    private var lastVerifiedStep: Int? = null
    private var lastVerifiedAtElapsedMs: Long = 0L
    private var lastReactiveTriggerElapsedMs: Long = 0L
    private var lastConnectTriggerElapsedMs: Long = 0L
    private var lastDisconnectTriggerElapsedMs: Long = 0L

    // Track current live AAP state from LibrePodsService
    private var lastAapConnected: Boolean = false
    private var lastBothBudsOutOfCase: Boolean = false

    private data class ScanHit(
        val device: BluetoothDevice,
        val macUpper: String,
        val matchedStep: Int,
        val mode: CaseBeaconMode,
        val statusByte: Int?,
        val rssi: Int
    )

    private data class DerivedCaseLtk(
        val step: Int,
        val label: String,
        val ltk: ByteArray
    )

    init {
        refreshPrerequisites()
    }

    private fun prefs() = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun loadPersistedState(): OwnerKeepAliveState {
        val p = prefs()
        val enabled = p.getBoolean(KEY_ENABLED, true)
        val interval = p.getInt(KEY_INTERVAL_MIN, OwnerKeepAliveState.DEFAULT_INTERVAL_MINUTES)
            .takeIf { it in OwnerKeepAliveState.INTERVAL_OPTIONS_MINUTES }
            ?: OwnerKeepAliveState.DEFAULT_INTERVAL_MINUTES
        val lastPingMs = p.getLong(KEY_LAST_PING_MS, 0L)
        val lastPingOk = if (p.contains(KEY_LAST_PING_OK)) p.getBoolean(KEY_LAST_PING_OK, false) else null
        val lastTrigger = runCatching {
            OwnerPingTrigger.valueOf(p.getString(KEY_LAST_PING_TRIGGER, OwnerPingTrigger.NONE.name)!!)
        }.getOrDefault(OwnerPingTrigger.NONE)

        val bleReading = if (p.contains(KEY_BLE_BAT_PERCENT) && p.getInt(KEY_BLE_BAT_PERCENT, -1) in 0..100) {
            CaseBatteryReading(
                percent = p.getInt(KEY_BLE_BAT_PERCENT, 0),
                chargingStatus = runCatching {
                    BatteryStatus.valueOf(p.getString(KEY_BLE_BAT_CHARGING, BatteryStatus.NOT_CHARGING.name)!!)
                }.getOrDefault(BatteryStatus.NOT_CHARGING),
                source = runCatching {
                    CaseBatterySource.valueOf(p.getString(KEY_BLE_BAT_SOURCE, CaseBatterySource.BLE_CASE_ADV.name)!!)
                }.getOrDefault(CaseBatterySource.BLE_CASE_ADV),
                timestampMs = p.getLong(KEY_BLE_BAT_TS, 0L),
                rawHex = p.getString(KEY_BLE_BAT_HEX, "–") ?: "–"
            )
        } else {
            null
        }

        val coarseReading = if (p.contains(KEY_COARSE_BAT_ORD)) {
            val ord = p.getInt(KEY_COARSE_BAT_ORD, -1)
            CoarseBatteryLevel.entries.getOrNull(ord)?.let { tier ->
                CaseBatteryReading(
                    coarseLevel = tier,
                    source = CaseBatterySource.BEACON_0X12,
                    timestampMs = p.getLong(KEY_COARSE_BAT_TS, 0L),
                    rawHex = p.getString(KEY_COARSE_BAT_HEX, "–") ?: "–"
                )
            }
        } else {
            null
        }

        val aapReading = if (p.contains(KEY_AAP_BAT_PERCENT) && p.getInt(KEY_AAP_BAT_PERCENT, -1) in 0..100) {
            CaseBatteryReading(
                percent = p.getInt(KEY_AAP_BAT_PERCENT, 0),
                chargingStatus = runCatching {
                    BatteryStatus.valueOf(p.getString(KEY_AAP_BAT_CHARGING, BatteryStatus.NOT_CHARGING.name)!!)
                }.getOrDefault(BatteryStatus.NOT_CHARGING),
                source = CaseBatterySource.AAP,
                timestampMs = p.getLong(KEY_AAP_BAT_TS, 0L),
                rawHex = "AAP (${p.getInt(KEY_AAP_BAT_PERCENT, 0)}%)"
            )
        } else {
            null
        }

        val base = OwnerKeepAliveState(
            enabled = enabled,
            intervalMinutes = interval,
            bluetoothEnabled = bluetoothManager?.adapter?.isEnabled == true,
            hasPermissions = hasRequiredBluetoothPermissions(),
            lastPingTimestampMs = lastPingMs,
            lastPingSuccess = lastPingOk,
            lastPingTrigger = lastTrigger,
            bleCaseBattery = bleReading,
            beaconCoarseBattery = coarseReading,
            aapCaseBattery = aapReading
        )
        return recomputeEffectiveBattery(base)
    }

    private fun isDebugModeEnabled(): Boolean {
        return (appContext as? LibrePodsApplication)?.appDataRepository?.settings?.value?.debugMode == true
    }

    /**
     * When Debug Mode is OFF, Owner Keep-Alive always runs automatically every 10 minutes
     * (plus reactive Separated recovery). Custom disable/interval controls only apply in Debug Mode.
     */
    private fun effectiveEnabled(): Boolean =
        if (isDebugModeEnabled()) _state.value.enabled else true

    private fun effectiveIntervalMinutes(): Int =
        if (isDebugModeEnabled()) _state.value.intervalMinutes else OwnerKeepAliveState.DEFAULT_INTERVAL_MINUTES

    fun onServiceStarted() {
        serviceRunning = true
        refreshPrerequisites()
        reschedulePeriodicLoop()
        debugModeObserverJob?.cancel()
        val settingsFlow = (appContext as? LibrePodsApplication)?.appDataRepository?.settings
        if (settingsFlow != null) {
            debugModeObserverJob = scope.launch {
                settingsFlow
                    .map { it.debugMode }
                    .distinctUntilChanged()
                    .collect {
                        if (serviceRunning) {
                            reschedulePeriodicLoop()
                        }
                    }
            }
        }
        appendLog("OwnerKeepAliveManager started (effectiveEnabled=${effectiveEnabled()}, effectiveInterval=${effectiveIntervalMinutes()}m)")
    }

    fun onServiceDestroyed() {
        serviceRunning = false
        debugModeObserverJob?.cancel()
        debugModeObserverJob = null
        connectionTriggerJob?.cancel()
        connectionTriggerJob = null
        schedulerJob?.cancel()
        schedulerJob = null
        cancelPeriodicAlarm()
        abortActivePing("Service destroyed")
    }

    fun setEnabled(enabled: Boolean) {
        prefs().edit().putBoolean(KEY_ENABLED, enabled).apply()
        _state.value = _state.value.copy(
            enabled = enabled,
            backoffMultiplier = 1,
            lastError = if (!enabled) null else _state.value.lastError
        )
        if (!effectiveEnabled()) {
            schedulerJob?.cancel()
            schedulerJob = null
            cancelPeriodicAlarm()
            _state.value = _state.value.copy(nextScheduledPingMs = 0L)
        } else {
            reschedulePeriodicLoop()
        }
        appendLog("Owner Keep-Alive ${if (enabled) "enabled" else "disabled"}")
    }

    fun setIntervalMinutes(minutes: Int) {
        val clamped = if (minutes in OwnerKeepAliveState.INTERVAL_OPTIONS_MINUTES) {
            minutes
        } else {
            OwnerKeepAliveState.DEFAULT_INTERVAL_MINUTES
        }
        prefs().edit().putInt(KEY_INTERVAL_MIN, clamped).apply()
        _state.value = _state.value.copy(intervalMinutes = clamped, backoffMultiplier = 1)
        reschedulePeriodicLoop()
        appendLog("Owner Keep-Alive interval set to ${clamped}m")
    }

    fun refreshPrerequisites() {
        scope.launch {
            val btOn = bluetoothManager?.adapter?.isEnabled == true
            val hasPerm = hasRequiredBluetoothPermissions()
            val (armed, hasKeys) = withContext(Dispatchers.IO) {
                val bridge = checkOwnerBridgeArmed()
                val table = getFreshBeaconTable(forceRefresh = false)
                bridge to table.hasKeys
            }
            _state.value = _state.value.copy(
                bluetoothEnabled = btOn,
                hasPermissions = hasPerm,
                ownerBridgeArmed = armed,
                hasBeaconKeys = hasKeys
            )
        }
    }

    /**
     * Triggered from UI ("Refresh Case Battery & Owner Ping Now") or internal periodic/reactive triggers.
     */
    fun triggerOwnerPing(trigger: OwnerPingTrigger) {
        if (trigger != OwnerPingTrigger.MANUAL && !effectiveEnabled()) return
        if (trigger == OwnerPingTrigger.REACTIVE_SEPARATED) {
            val nowEl = SystemClock.elapsedRealtime()
            if (nowEl - lastReactiveTriggerElapsedMs < REACTIVE_COOLDOWN_MS) {
                appendLog("Reactive Separated trigger skipped (cooldown active)")
                return
            }
            lastReactiveTriggerElapsedMs = nowEl
        }

        if (activePingJob?.isActive == true) {
            if (trigger == OwnerPingTrigger.MANUAL) {
                appendLog("Manual ping requested while ping already running")
            }
            return
        }

        activePingJob = scope.launch {
            runOwnerPing(trigger)
        }
    }

    /**
     * Called by `LibrePodsService` when the AirPods transition to CONNECTED.
     * Fires an Owner Keep-Alive ping after a short settle delay so classic BT / AAP startup
     * completes cleanly while refreshing the Case battery & near-owner timer.
     */
    fun onDeviceConnected(device: AppleDevice) {
        if (!serviceRunning || !effectiveEnabled()) return
        val nowEl = SystemClock.elapsedRealtime()
        if (nowEl - lastConnectTriggerElapsedMs < CONNECTION_EVENT_COOLDOWN_MS) {
            appendLog("On-Connect Owner ping skipped (cooldown active)")
            return
        }
        lastConnectTriggerElapsedMs = nowEl
        scheduleConnectionEventPing(OwnerPingTrigger.ON_CONNECT, ON_CONNECT_DELAY_MS)
    }

    /**
     * Called by `LibrePodsService` when the AirPods transition to DISCONNECTED.
     * Fires an Owner Keep-Alive ping after a short delay (e.g. lid closed) to keep the Case
     * in Nearby mode and fetch the fresh post-disconnect Case battery.
     */
    fun onDeviceDisconnected(device: AppleDevice) {
        if (!serviceRunning || !effectiveEnabled()) return
        val nowEl = SystemClock.elapsedRealtime()
        if (nowEl - lastDisconnectTriggerElapsedMs < CONNECTION_EVENT_COOLDOWN_MS) {
            appendLog("On-Disconnect Owner ping skipped (cooldown active)")
            return
        }
        lastDisconnectTriggerElapsedMs = nowEl
        scheduleConnectionEventPing(OwnerPingTrigger.ON_DISCONNECT, ON_DISCONNECT_DELAY_MS)
    }

    private fun scheduleConnectionEventPing(trigger: OwnerPingTrigger, delayMs: Long) {
        connectionTriggerJob?.cancel()
        connectionTriggerJob = scope.launch {
            appendLog("Scheduled ${trigger.label} Owner ping in ${delayMs}ms")
            delay(delayMs)
            if (!serviceRunning || !effectiveEnabled()) return@launch
            // If another ping is currently finishing (e.g. quick open+close lid), wait briefly for it
            val running = activePingJob
            if (running?.isActive == true) {
                withTimeoutOrNull(8_000L) { running.join() }
            }
            if (!serviceRunning || !effectiveEnabled()) return@launch
            if (activePingJob?.isActive == true) {
                appendLog("${trigger.label} Owner ping skipped (another ping still running)")
                return@launch
            }
            activePingJob = scope.launch {
                runOwnerPing(trigger)
                if (_state.value.lastPingSuccess == true) {
                    reschedulePeriodicLoop()
                }
            }
        }
    }

    /**
     * Called by `LibrePodsService` whenever an [AppleDevice]'s state changes (connection, battery,
     * componentState). Keeps live AAP Case battery priority accurate and automatically injects
     * persisted BLE Case battery fallback when both Buds are out of the Case or disconnected.
     */
    fun onDeviceStateUpdated(device: AppleDevice) {
        val st = device.state.value
        st.magicKeys[MagicKeyType.ENC_KEY]?.takeIf { it.size == 16 }?.let { persistEncKey(it) }
        val connected = device.connectionState.value == ConnectionState.CONNECTED
        val leftComp = st.componentState.firstOrNull { it.component == DeviceComponent.LEFT }?.status
        val rightComp = st.componentState.firstOrNull { it.component == DeviceComponent.RIGHT }?.status
        val bothOut = (leftComp == ComponentStatus.IN_EAR || leftComp == ComponentStatus.OUT_OF_EAR) &&
            (rightComp == ComponentStatus.IN_EAR || rightComp == ComponentStatus.OUT_OF_EAR)

        lastAapConnected = connected
        lastBothBudsOutOfCase = bothOut

        val aapCase = st.battery.firstOrNull {
            it.component == BatteryComponent.CASE &&
                it.source == BatterySource.AACP &&
                it.level in 1..100 &&
                it.status != BatteryStatus.DISCONNECTED
        }

        val caseAdvFromCore = st.battery.firstOrNull {
            it.component == BatteryComponent.CASE &&
                it.source == BatterySource.CASE_ADVERT &&
                it.level in 1..100 &&
                it.status != BatteryStatus.DISCONNECTED
        }

        var next = _state.value
        if (aapCase != null) {
            val aapTs = aapCase.timestamp.takeIf { it > 0L } ?: System.currentTimeMillis()
            val aapReading = CaseBatteryReading(
                percent = aapCase.level,
                chargingStatus = aapCase.status,
                source = CaseBatterySource.AAP,
                timestampMs = aapTs,
                rawHex = "AAP (${aapCase.level}%)"
            )
            val prevAap = next.aapCaseBattery
            if (prevAap == null || prevAap.percent != aapReading.percent ||
                prevAap.chargingStatus != aapReading.chargingStatus ||
                aapTs > prevAap.timestampMs
            ) {
                persistAapBattery(aapReading)
                next = next.copy(aapCaseBattery = aapReading)
            }
        }

        if (caseAdvFromCore != null) {
            val prevBleTs = next.bleCaseBattery?.timestampMs ?: 0L
            if (caseAdvFromCore.timestamp > prevBleTs) {
                val reading = CaseBatteryReading(
                    percent = caseAdvFromCore.level,
                    chargingStatus = caseAdvFromCore.status,
                    source = CaseBatterySource.BLE_CASE_ADV,
                    timestampMs = caseAdvFromCore.timestamp,
                    rawHex = "CaseAdv (${caseAdvFromCore.level}%)"
                )
                persistBleBattery(reading)
                next = next.copy(
                    bleCaseBattery = reading,
                    lastCaseSightingMs = System.currentTimeMillis(),
                    backoffMultiplier = 1
                )
            }
        }

        val updated = recomputeEffectiveBattery(next)
        if (updated != _state.value) {
            _state.value = updated
        }
    }

    /**
     * Passive hook called by `NearbyFinder`, `LeftBehindMonitor`, or our own scan whenever
     * a verified Case Find My `0x12` or `0xFCB2` beacon is observed.
     *
     * - Decodes the coarse 2-bit battery level (bits 6–7 of the `0x12` status byte).
     * - Detects `NEARBY` vs `SEPARATED` mode.
     * - Fires an immediate reactive Owner Ping (with 75s cooldown) if `SEPARATED` is detected.
     */
    fun onCaseFindMyObserved(
        macUpper: String,
        device: BluetoothDevice?,
        matchedStep: Int?,
        isSeparated: Boolean,
        findMyStatusByte: Int?,
        rssi: Int
    ) {
        val nowMs = System.currentTimeMillis()
        lastVerifiedMac = macUpper
        if (device != null) lastVerifiedDevice = device
        if (matchedStep != null) lastVerifiedStep = matchedStep
        lastVerifiedAtElapsedMs = SystemClock.elapsedRealtime()
        persistLastTargetMac(macUpper, nowMs)

        val mode = if (isSeparated) CaseBeaconMode.SEPARATED else CaseBeaconMode.NEARBY
        var next = _state.value.copy(
            beaconMode = mode,
            lastCaseSightingMs = nowMs,
            lastTargetMac = macUpper,
            backoffMultiplier = 1
        )

        if (findMyStatusByte != null) {
            val tier = CoarseBatteryLevel.fromFindMyStatusByte(findMyStatusByte)
            val hex = "0x%02X (bits6-7=%d)".format(
                Locale.US,
                findMyStatusByte and 0xFF,
                (findMyStatusByte ushr 6) and 0x03
            )
            val coarse = CaseBatteryReading(
                coarseLevel = tier,
                source = CaseBatterySource.BEACON_0X12,
                timestampMs = nowMs,
                rawHex = hex
            )
            persistCoarseBattery(coarse)
            next = next.copy(beaconCoarseBattery = coarse)
        }

        _state.value = recomputeEffectiveBattery(next)

        if (isSeparated && effectiveEnabled() && serviceRunning) {
            appendLog("Detected Case in SEPARATED mode ($macUpper, rssi=$rssi dBm) – triggering reactive Owner ping")
            triggerOwnerPing(OwnerPingTrigger.REACTIVE_SEPARATED)
        }
    }

    /**
     * Passive hook called whenever an encrypted Continuity `0x07` subtype `0x06` (`CaseAdv`)
     * packet is decrypted using `ENC_KEY`. Extracts exact Case battery (0–100%) + charging flag.
     */
    fun onCaseAdvDecrypted(plaintext16: ByteArray, macUpper: String? = null) {
        if (plaintext16.size != 16) return
        val rawCaseByte = plaintext16[3].toInt() and 0xFF
        if (rawCaseByte == 0xFF) return
        val pct = rawCaseByte and 0x7F
        if (pct !in 0..100) return
        val charging = (rawCaseByte and 0x80) != 0
        val status = if (charging) BatteryStatus.CHARGING else BatteryStatus.NOT_CHARGING
        val nowMs = System.currentTimeMillis()
        val hex = plaintext16.toSpacedHex()

        val reading = CaseBatteryReading(
            percent = pct,
            chargingStatus = status,
            source = CaseBatterySource.BLE_CASE_ADV,
            timestampMs = nowMs,
            rawHex = "CaseAdv[3]=0x%02X (%s)".format(Locale.US, rawCaseByte, hex.take(26))
        )
        persistBleBattery(reading)
        val next = _state.value.copy(
            bleCaseBattery = reading,
            lastCaseSightingMs = nowMs,
            lastTargetMac = macUpper ?: _state.value.lastTargetMac,
            backoffMultiplier = 1
        )
        _state.value = recomputeEffectiveBattery(next)
        pushBleBatteryIntoActiveDeviceIfFallback(reading)
    }

    /**
     * Returns a synthetic [Battery] entry for the Charging Case when live AAP does not have
     * a valid Case reading (e.g. both Buds are out of the Case or classic BT is disconnected).
     */
    fun fallbackCaseBatteryForUi(existingBatteries: Set<Battery>): CaseBatteryReading? {
        val liveAapCase = existingBatteries.firstOrNull {
            it.component == BatteryComponent.CASE &&
                it.source == BatterySource.AACP &&
                it.level in 1..100 &&
                it.status != BatteryStatus.DISCONNECTED
        }
        val st = _state.value
        if (liveAapCase != null && !lastBothBudsOutOfCase && lastAapConnected) {
            return null
        }
        return st.bleCaseBattery ?: st.beaconCoarseBattery
    }

    /**
     * Returns the newest exact (0..100%) Case battery reading across Buds/AAP and BLE
     * (CaseAdv / GATT), so neither normal LibrePods nor ColorOS ever blanks or greys out
     * the Case battery when Buds leave the Case or classic Bluetooth disconnects.
     */
    fun bestExactCaseBattery(): CaseBatteryReading? {
        val st = _state.value
        val aap = st.aapCaseBattery?.takeIf { it.isExact }
        val ble = st.bleCaseBattery?.takeIf { it.isExact }
        val now = System.currentTimeMillis()
        val aapLiveFresh = aap != null &&
            lastAapConnected &&
            !lastBothBudsOutOfCase &&
            (now - aap.timestampMs) <= AAP_FRESHNESS_MS

        if (aapLiveFresh && (ble == null || aap.timestampMs >= ble.timestampMs)) {
            return aap
        }
        return when {
            ble != null && aap != null -> if (ble.timestampMs >= aap.timestampMs) ble else aap
            ble != null -> ble
            aap != null -> aap
            else -> null
        }
    }

    private fun pushBleBatteryIntoActiveDeviceIfFallback(reading: CaseBatteryReading) {
        // BatteryView, DeviceListScreen, ColorOS, and OwnerKeepAliveSection observe
        // OwnerKeepAliveManager.state directly so live AAP data inside core AppleDevice is never clobbered.
        appendLog(
            "BLE Case battery updated: ${reading.percent?.let { "$it%" } ?: reading.coarseLevel?.label ?: "?"} " +
                "(${reading.source.label}, ${reading.chargingStatus.name})"
        )
    }

    private fun recomputeEffectiveBattery(st: OwnerKeepAliveState): OwnerKeepAliveState {
        val now = System.currentTimeMillis()
        val aap = st.aapCaseBattery?.takeIf { it.isExact }
        val ble = st.bleCaseBattery?.takeIf { it.isExact }
        val aapFresh = aap != null &&
            lastAapConnected &&
            !lastBothBudsOutOfCase &&
            (now - aap.timestampMs) <= AAP_FRESHNESS_MS

        val (effective, usingBle) = when {
            aapFresh && (ble == null || aap.timestampMs >= ble.timestampMs) -> aap to false
            ble != null && aap != null ->
                if (ble.timestampMs >= aap.timestampMs) ble to true else aap to false
            ble != null -> ble to true
            aap != null -> aap to false
            st.beaconCoarseBattery != null && st.beaconCoarseBattery.isAvailable ->
                st.beaconCoarseBattery to true
            else -> CaseBatteryReading() to false
        }
        return st.copy(
            effectiveCaseBattery = effective,
            isUsingBleFallback = usingBle
        )
    }

    private fun buildAlarmPendingIntent(): PendingIntent {
        val intent = Intent(appContext, OwnerKeepAliveAlarmReceiver::class.java).apply {
            action = OwnerKeepAliveAlarmReceiver.ACTION_PERIODIC_PING
        }
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        return PendingIntent.getBroadcast(appContext, ALARM_REQUEST_CODE, intent, flags)
    }

    private fun cancelPeriodicAlarm() {
        runCatching { alarmManager?.cancel(buildAlarmPendingIntent()) }
    }

    private fun acquirePingWakeLock() {
        synchronized(wakeLockLock) {
            val wl = activeWakeLock ?: powerManager?.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "LibrePods:OwnerKeepAlive"
            )?.apply { setReferenceCounted(false) }?.also { activeWakeLock = it }
            runCatching { wl?.acquire(WAKELOCK_TIMEOUT_MS) }
        }
    }

    private fun releasePingWakeLock() {
        synchronized(wakeLockLock) {
            runCatching {
                if (activeWakeLock?.isHeld == true) {
                    activeWakeLock?.release()
                }
            }
        }
    }

    /**
     * Schedules the next periodic wakeup via [AlarmManager] (`ELAPSED_REALTIME_WAKEUP`) instead of
     * coroutine `delay()`, because `delay()` freezes when the screen turns off and Android/ColorOS
     * Doze suspends the CPU.
     */
    private var fastRetryArmed = false

    private fun reschedulePeriodicLoop(customWaitMs: Long? = null) {
        schedulerJob?.cancel()
        schedulerJob = null
        if (!serviceRunning || !effectiveEnabled()) {
            cancelPeriodicAlarm()
            _state.value = _state.value.copy(nextScheduledPingMs = 0L)
            return
        }
        val baseMs = effectiveIntervalMinutes() * 60_000L
        val mult = _state.value.backoffMultiplier.coerceIn(1, MAX_BACKOFF_MULTIPLIER)
        val rawWaitMs = customWaitMs ?: (baseMs * mult)
        // ColorOS OplusAlarmManager aligns ELAPSED_REALTIME_WAKEUP alarms with up to a +7.5 min window.
        // Apply a 2.5 min lead on standard >= 9 min intervals so real wakeups land reliably at ~8–11 min
        // (staying under the Case's 15 min Separated timeout) instead of drifting to 14–17 min.
        val waitMs = if (customWaitMs == null && rawWaitMs >= 9 * 60_000L) {
            (rawWaitMs - COLOROS_ALARM_WINDOW_LEAD_MS).coerceAtLeast(5 * 60_000L)
        } else {
            rawWaitMs
        }
        val nextAtWall = System.currentTimeMillis() + waitMs
        val triggerAtElapsed = SystemClock.elapsedRealtime() + waitMs
        _state.value = _state.value.copy(nextScheduledPingMs = nextAtWall)

        val am = alarmManager
        if (am != null) {
            val pi = buildAlarmPendingIntent()
            val canExact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || am.canScheduleExactAlarms()
            runCatching {
                if (canExact) {
                    am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAtElapsed, pi)
                } else {
                    am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAtElapsed, pi)
                }
            }.onSuccess {
                val mins = waitMs / 60_000L
                val secs = (waitMs % 60_000L) / 1000L
                appendLog(
                    "Scheduled periodic OwnerKeepAlive alarm in ${mins}m${if (secs > 0) "${secs}s" else ""} " +
                        "(exact=$canExact${if (customWaitMs != null) ", fastRetry=true" else ""})"
                )
            }.onFailure { e ->
                appendLog("AlarmManager schedule failed (${e.message}), using coroutine fallback")
                schedulerJob = scope.launch {
                    delay(waitMs)
                    if (serviceRunning && effectiveEnabled()) onPeriodicAlarmFired()
                }
            }
        } else {
            schedulerJob = scope.launch {
                delay(waitMs)
                if (serviceRunning && effectiveEnabled()) onPeriodicAlarmFired()
            }
        }
    }

    /**
     * Invoked by [OwnerKeepAliveAlarmReceiver] on `ELAPSED_REALTIME_WAKEUP`.
     * Acquires a short partial WakeLock synchronously before `onReceive()` returns so the CPU
     * stays awake through the BLE scan + Owner GATT ping + CaseAdv battery capture.
     */
    fun onPeriodicAlarmFired() {
        if (!effectiveEnabled()) {
            cancelPeriodicAlarm()
            _state.value = _state.value.copy(nextScheduledPingMs = 0L)
            return
        }
        acquirePingWakeLock()
        if (!serviceRunning) {
            // Service may have been restarted/unbound; still mark running if LibrePodsService is alive
            if (LibrePodsService.instance != null) {
                serviceRunning = true
            }
        }
        // Always arm the next 10-minute alarm immediately so the periodic chain can never break
        reschedulePeriodicLoop()

        if (activePingJob?.isActive == true || CaseGattCoordinator.isUserHighActiveOrPending()) {
            appendLog("Periodic wakeup skipped – ping/user action already in progress")
            releasePingWakeLock()
            return
        }
        activePingJob = scope.launch {
            try {
                runOwnerPing(OwnerPingTrigger.PERIODIC)
            } finally {
                releasePingWakeLock()
            }
        }
    }

    private fun abortActivePing(reason: String) {
        appendLog("Aborting Owner ping: $reason")
        activePingJob?.cancel()
        activePingJob = null
        stopScanOnly()
        teardownGattOnly()
        val lease = activeLease
        activeLease = null
        CaseGattCoordinator.releaseImmediate(lease)
        _state.value = _state.value.copy(isBusy = false, phaseMessage = null)
    }

    @SuppressLint("MissingPermission")
    private suspend fun runOwnerPing(trigger: OwnerPingTrigger) {
        acquirePingWakeLock()
        try {
            runOwnerPingInternal(trigger)
        } finally {
            releasePingWakeLock()
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun runOwnerPingInternal(trigger: OwnerPingTrigger) {
        val btOn = bluetoothManager?.adapter?.isEnabled == true
        val hasPerm = hasRequiredBluetoothPermissions()
        if (!btOn || !hasPerm) {
            _state.value = _state.value.copy(
                bluetoothEnabled = btOn,
                hasPermissions = hasPerm,
                isBusy = false,
                phaseMessage = null,
                lastError = if (!btOn) "Bluetooth is off." else "Bluetooth Scan/Connect permissions missing."
            )
            return
        }

        val (armed, table) = withContext(Dispatchers.IO) {
            checkOwnerBridgeArmed() to getFreshBeaconTable(forceRefresh = false)
        }
        _state.value = _state.value.copy(
            bluetoothEnabled = true,
            hasPermissions = true,
            ownerBridgeArmed = armed,
            hasBeaconKeys = table.hasKeys
        )
        if (!table.hasKeys) {
            _state.value = _state.value.copy(
                isBusy = false,
                lastError = "Import Find My keys first to enable Owner Keep-Alive."
            )
            return
        }
        if (!armed) {
            _state.value = _state.value.copy(
                isBusy = false,
                lastError = "Owner BLE bridge (Stage 2) is not active."
            )
            return
        }

        val priority = if (trigger == OwnerPingTrigger.MANUAL) {
            CaseGattCoordinator.Priority.USER_HIGH
        } else {
            CaseGattCoordinator.Priority.BACKGROUND
        }

        val lease = CaseGattCoordinator.acquire(
            owner = "OwnerKeepAlive(${trigger.name})",
            priority = priority,
            waitTimeoutMs = if (priority == CaseGattCoordinator.Priority.USER_HIGH) 4_000L else 500L,
            onPreempt = {
                handler.post { abortActivePing("Preempted by user action") }
            }
        )
        if (lease == null) {
            appendLog("Skipping ${trigger.label} ping – Case GATT busy with ${CaseGattCoordinator.currentOwner()}")
            return
        }
        activeLease = lease

        val pingStartedMs = System.currentTimeMillis()
        var sawCaseAdvDuringPing = false
        var sawGattBatteryDuringPing = false

        _state.value = _state.value.copy(
            isBusy = true,
            phaseMessage = "Scanning for Charging Case…",
            lastError = null
        )
        appendLog("=== Owner Ping START (${trigger.label}) ===")

        val isBackgroundScan = trigger != OwnerPingTrigger.MANUAL
        try {
            // 1. Resolve Case MAC & latest passive adv (0x12 + 0x07/0x06 CaseAdv)
            val nowEl = SystemClock.elapsedRealtime()
            val hit: ScanHit? = if (
                trigger == OwnerPingTrigger.REACTIVE_SEPARATED &&
                lastVerifiedMac != null &&
                lastVerifiedDevice != null &&
                lastVerifiedStep != null &&
                (nowEl - lastVerifiedAtElapsedMs) <= DIRECT_MAC_TTL_MS
            ) {
                ScanHit(
                    device = lastVerifiedDevice!!,
                    macUpper = lastVerifiedMac!!,
                    matchedStep = lastVerifiedStep!!,
                    mode = _state.value.beaconMode,
                    statusByte = null,
                    rssi = 0
                )
            } else {
                scanForCaseHit(table, backgroundMode = isBackgroundScan) { sawCaseAdvDuringPing = true }
            }

            var succeeded = false
            var sawCaseConnected = false
            var lastErr = "Owner Keep-Alive timed out."
            var connectedMac: String? = null

            if (hit != null) {
                appendLog("Target Case ${hit.macUpper} (step=${hit.matchedStep}, mode=${hit.mode.label}, rssi=${hit.rssi} dBm)")
                _state.value = _state.value.copy(
                    lastTargetMac = hit.macUpper,
                    beaconMode = hit.mode,
                    lastCaseSightingMs = System.currentTimeMillis(),
                    backoffMultiplier = 1,
                    phaseMessage = "Connecting to Charging Case…"
                )

                // 2. Derive Owner LTK candidates (matchedStep FIRST!)
                val candidates = withContext(Dispatchers.Default) {
                    deriveRotatingCaseLtkCandidates(table, hit.macUpper, hit.matchedStep)
                }
                if (candidates.isEmpty()) {
                    failPing(trigger, "Could not derive rotating Owner LTK for Case ${hit.macUpper}.")
                    return
                }

                // 3. Connect + Dump GATT + Read 0x180F/0x2A19 (if present) + Send 4F860002 Keep-Alive!
                for (cand in candidates.take(5)) {
                    val result = executeSingleOwnerGattSession(
                        macUpper = hit.macUpper,
                        fallbackDevice = hit.device,
                        cand = cand,
                        connectTimeoutMs = GATT_CONNECT_TIMEOUT_MS,
                        postConnectTimeoutMs = GATT_POST_CONNECT_TIMEOUT_MS
                    )
                    if (result.gattBatteryRead) sawGattBatteryDuringPing = true
                    if (result.connectedOnMac) sawCaseConnected = true
                    if (result.success) {
                        saveLearnedOwnerStep(cand.step)
                        connectedMac = hit.macUpper
                        succeeded = true
                        break
                    } else {
                        lastErr = result.error ?: lastErr
                        if (result.fatal) break
                        delay(450L)
                    }
                }
            } else {
                // Direct deterministic ratchet fallback: immune to Android/ColorOS BLE scan throttling
                // when the app is in the background or screen is off (HCI LE_Create_Connection runs in controller).
                val directProbes = withContext(Dispatchers.Default) {
                    buildDirectRatchetCaseProbes(table)
                }
                val adapter = bluetoothManager?.adapter
                if (directProbes.isNotEmpty() && adapter != null) {
                    appendLog(
                        "BLE scan missed Case – trying direct ratchet connect " +
                            "(${directProbes.joinToString { "${it.macUpper}@${it.step}(${it.label})" }})"
                    )
                    _state.value = _state.value.copy(phaseMessage = "Connecting directly to Charging Case…")
                    for (probe in directProbes) {
                        val dev = remoteLeDevice(adapter, probe.macUpper, addressType = 1) ?: continue
                        val result = executeSingleOwnerGattSession(
                            macUpper = probe.macUpper,
                            fallbackDevice = dev,
                            cand = DerivedCaseLtk(probe.step, probe.label, probe.ltk),
                            connectTimeoutMs = DIRECT_CONNECT_TIMEOUT_MS,
                            postConnectTimeoutMs = GATT_POST_CONNECT_TIMEOUT_MS
                        )
                        if (result.gattBatteryRead) sawGattBatteryDuringPing = true
                        if (result.connectedOnMac) sawCaseConnected = true
                        if (result.success) {
                            saveLearnedOwnerStep(probe.step)
                            persistLastTargetMac(probe.macUpper, System.currentTimeMillis())
                            connectedMac = probe.macUpper
                            lastVerifiedMac = probe.macUpper
                            lastVerifiedDevice = dev
                            lastVerifiedStep = probe.step
                            lastVerifiedAtElapsedMs = SystemClock.elapsedRealtime()
                            succeeded = true
                            break
                        } else {
                            lastErr = result.error ?: lastErr
                            if (result.fatal) break
                            // If GATT connected on this MAC (status 0x8 / CCCD reject), the MAC is alive
                            // and only the 15-min LTK step ticked over – try adjacent steps immediately
                            // with full post-connect timeout so the Case's natural 0x08 finishes cleanly!
                            if (result.connectedOnMac) {
                                val retryCands = withContext(Dispatchers.Default) {
                                    deriveRotatingCaseLtkCandidates(table, probe.macUpper, -1)
                                        .filter { it.step != probe.step }
                                        .take(4)
                                }
                                for (cand in retryCands) {
                                    delay(450L)
                                    val r2 = executeSingleOwnerGattSession(
                                        macUpper = probe.macUpper,
                                        fallbackDevice = dev,
                                        cand = cand,
                                        connectTimeoutMs = GATT_CONNECT_TIMEOUT_MS,
                                        postConnectTimeoutMs = GATT_POST_CONNECT_TIMEOUT_MS
                                    )
                                    if (r2.gattBatteryRead) sawGattBatteryDuringPing = true
                                    if (r2.success) {
                                        saveLearnedOwnerStep(cand.step)
                                        persistLastTargetMac(probe.macUpper, System.currentTimeMillis())
                                        connectedMac = probe.macUpper
                                        lastVerifiedMac = probe.macUpper
                                        lastVerifiedDevice = dev
                                        lastVerifiedStep = cand.step
                                        lastVerifiedAtElapsedMs = SystemClock.elapsedRealtime()
                                        succeeded = true
                                        break
                                    } else {
                                        lastErr = r2.error ?: lastErr
                                        if (r2.fatal) break
                                    }
                                }
                                // We already know this MAC is the live Case; no need to probe other dead MACs.
                                break
                            }
                            delay(250L)
                        }
                    }
                }
                if (!succeeded) {
                    val nextBackoff = if (trigger == OwnerPingTrigger.PERIODIC) {
                        (_state.value.backoffMultiplier + 1).coerceAtMost(MAX_BACKOFF_MULTIPLIER)
                    } else {
                        _state.value.backoffMultiplier
                    }
                    appendLog("Charging Case not in BLE range or LTK retry exhausted (connected=$sawCaseConnected, backoff=${nextBackoff}x)")
                    if (trigger == OwnerPingTrigger.PERIODIC && sawCaseConnected && !fastRetryArmed) {
                        fastRetryArmed = true
                        reschedulePeriodicLoop(customWaitMs = FAST_RETRY_DELAY_MS)
                    }
                    _state.value = _state.value.copy(
                        isBusy = false,
                        phaseMessage = null,
                        backoffMultiplier = nextBackoff,
                        lastPingSuccess = if (trigger == OwnerPingTrigger.MANUAL) false else _state.value.lastPingSuccess,
                        lastError = if (trigger == OwnerPingTrigger.MANUAL) {
                            "Charging Case not found via BLE. Move closer or briefly open the lid."
                        } else {
                            null
                        }
                    )
                    return
                }
            }

            // Always ensure clean disconnect/close before post-listen
            teardownGattOnly()

            // 4. Brief post-disconnect passive listen for fresh encrypted CaseAdv (0x07/0x06) + Nearby 0x12
            if (succeeded && !sawGattBatteryDuringPing && !sawCaseAdvDuringPing) {
                _state.value = _state.value.copy(phaseMessage = "Reading Case battery broadcast…")
                listenBrieflyForCaseAdv(
                    table = table,
                    durationMs = POST_PING_CASE_ADV_LISTEN_MS,
                    backgroundMode = isBackgroundScan
                )
            }

            if (succeeded) {
                fastRetryArmed = false
                val doneMs = System.currentTimeMillis()
                persistPingMeta(doneMs, true, trigger)
                connectedMac?.let { persistLastTargetMac(it, doneMs) }
                appendLog("=== Owner Ping OK (${doneMs - pingStartedMs} ms) ===")
                _state.value = recomputeEffectiveBattery(
                    _state.value.copy(
                        isBusy = false,
                        phaseMessage = null,
                        lastError = null,
                        lastTargetMac = connectedMac ?: _state.value.lastTargetMac,
                        lastCaseSightingMs = doneMs,
                        lastPingTimestampMs = doneMs,
                        lastPingSuccess = true,
                        lastPingTrigger = trigger,
                        beaconMode = CaseBeaconMode.NEARBY,
                        backoffMultiplier = 1
                    )
                )
            } else {
                if (trigger == OwnerPingTrigger.PERIODIC && sawCaseConnected && !fastRetryArmed) {
                    fastRetryArmed = true
                    reschedulePeriodicLoop(customWaitMs = FAST_RETRY_DELAY_MS)
                }
                failPing(trigger, lastErr)
            }
        } finally {
            stopScanOnly()
            teardownGattOnly()
            val toRelease = activeLease
            activeLease = null
            CaseGattCoordinator.release(toRelease)
            if (_state.value.isBusy) {
                _state.value = _state.value.copy(isBusy = false, phaseMessage = null)
            }
        }
    }

    private fun failPing(trigger: OwnerPingTrigger, message: String) {
        val nowMs = System.currentTimeMillis()
        persistPingMeta(nowMs, false, trigger)
        appendLog("Owner Ping FAILED (${trigger.label}): $message")
        _state.value = _state.value.copy(
            isBusy = false,
            phaseMessage = null,
            lastPingTimestampMs = nowMs,
            lastPingSuccess = false,
            lastPingTrigger = trigger,
            lastError = message
        )
    }

    @SuppressLint("MissingPermission")
    private suspend fun scanForCaseHit(
        table: FindMyBeaconMatcher.BeaconTargetTable,
        backgroundMode: Boolean,
        onCaseAdvCaptured: () -> Unit
    ): ScanHit? {
        val scanner = bluetoothManager?.adapter?.bluetoothLeScanner ?: return null
        val hitDeferred = CompletableDeferred<ScanHit?>()
        val checkedUnknown = HashSet<String>()
        val encKey = resolveEncKey()
        var applePkts = 0
        var dultPkts = 0
        var caseAdvPkts = 0

        fun processResult(result: ScanResult) {
            val mac = result.device?.address?.uppercase(Locale.US) ?: return
            val rec = result.scanRecord ?: return
            val mfg = rec.getManufacturerSpecificData(FindMyBeaconMatcher.APPLE_COMPANY_ID)
            val dult = rec.getServiceData(FindMyBeaconMatcher.DULT_PARCEL)
            if (mfg != null) applePkts++
            if (dult != null) dultPkts++

            // Parse Apple 0x004C TLVs for both 0x07/0x06 CaseAdv (exact battery) and 0x12 FindMy
            var found0x12 = false
            var isSeparated = false
            var statusByte: Int? = null
            if (mfg != null) {
                var offset = 0
                while (offset + 2 <= mfg.size) {
                    val type = mfg[offset].toInt() and 0xFF
                    val rawLen = mfg[offset + 1].toInt() and 0xFF
                    val len = if (type == FindMyBeaconMatcher.SUBTYPE_PROXIMITY_PAIRING) rawLen and 0x1F else rawLen
                    val start = offset + 2
                    val end = start + len
                    if (end > mfg.size) break

                    if (type == FindMyBeaconMatcher.SUBTYPE_PROXIMITY_PAIRING &&
                        len >= 17 && mfg[start] == 0x06.toByte() && encKey != null
                    ) {
                        val pt = FindMyBeaconMatcher.decryptBlock(
                            mfg.copyOfRange(start + 1, start + 17),
                            encKey
                        )
                        if (pt != null && isValidCasePlaintext(pt)) {
                            caseAdvPkts++
                            handler.post { onCaseAdvDecrypted(pt, mac) }
                            onCaseAdvCaptured()
                        }
                    } else if (type == FindMyBeaconMatcher.SUBTYPE_OFFLINE_FINDING && len >= 2) {
                        found0x12 = true
                        statusByte = mfg[start].toInt() and 0xFF
                        // 2-byte 0x12 = Nearby; >= 25-byte 0x12 = Separated (contains 22-byte pubkey suffix)
                        isSeparated = len >= 25
                    }
                    offset = end
                }
            }
            if (dult != null && dult.size >= 2) {
                if ((dult[1].toInt() and 0xFF) == 0x01) {
                    isSeparated = true
                }
            }

            if (!found0x12 && dult == null) return
            if (hitDeferred.isCompleted) return

            val directHit = table.byMac[mac]?.firstOrNull { it.kind == NearbyTargetKind.CASE }
            if (directHit != null) {
                val mode = if (isSeparated) CaseBeaconMode.SEPARATED else CaseBeaconMode.NEARBY
                handler.post {
                    onCaseFindMyObserved(mac, result.device, directHit.step, isSeparated, statusByte, result.rssi)
                }
                hitDeferred.complete(ScanHit(result.device, mac, directHit.step, mode, statusByte, result.rssi))
                return
            }

            if (result.rssi >= -82 && checkedUnknown.size < 6 && checkedUnknown.add(mac)) {
                val dev = result.device
                val rssi = result.rssi
                val sepCopy = isSeparated
                val sbCopy = statusByte
                scope.launch(FindMyBeaconMatcher.wideSearchDispatcher) {
                    val wide = FindMyBeaconMatcher.wideSearchMac(
                        context = appContext,
                        records = table.records,
                        macUpper = mac,
                        shouldAbort = { hitDeferred.isCompleted }
                    )?.first?.takeIf { it.kind == NearbyTargetKind.CASE }
                        ?: return@launch
                    val mode = if (sepCopy) CaseBeaconMode.SEPARATED else CaseBeaconMode.NEARBY
                    handler.post {
                        onCaseFindMyObserved(mac, dev, wide.step, sepCopy, sbCopy, rssi)
                    }
                    hitDeferred.complete(ScanHit(dev, mac, wide.step, mode, sbCopy, rssi))
                }
            }
        }

        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                processResult(result)
            }

            override fun onBatchScanResults(results: MutableList<ScanResult>) {
                results.forEach { processResult(it) }
            }

            override fun onScanFailed(errorCode: Int) {
                appendLog("BLE scan failed (code=$errorCode)")
                hitDeferred.complete(null)
            }
        }

        activeScanCallback = cb
        val knownMacs = withContext(Dispatchers.Default) {
            FindMyBeaconMatcher.buildKnownCaseMacs(appContext, table)
        }
        val filters = FindMyBeaconMatcher.buildCaseAndFindMyScanFilters(
            knownMacs = knownMacs,
            includeProximity0x07 = true
        )
        val settings = FindMyBeaconMatcher.buildLowLatencyScanSettings()

        runCatching { scanner.startScan(filters, settings, cb) }.onFailure { e ->
            activeScanCallback = null
            appendLog("Could not start BLE scan: ${e.message}")
            return null
        }

        val hit = try {
            withTimeoutOrNull(SCAN_TIMEOUT_MS) { hitDeferred.await() }
        } finally {
            stopScanOnly()
        }
        if (hit == null) {
            appendLog(
                "BLE scan finished without Case FindMy hit " +
                    "(bg=$backgroundMode, applePkts=$applePkts, dultPkts=$dultPkts, caseAdvPkts=$caseAdvPkts, encKey=${encKey != null})"
            )
        }
        return hit
    }

    @SuppressLint("MissingPermission")
    private suspend fun listenBrieflyForCaseAdv(
        table: FindMyBeaconMatcher.BeaconTargetTable,
        durationMs: Long,
        backgroundMode: Boolean
    ) {
        val scanner = bluetoothManager?.adapter?.bluetoothLeScanner ?: return
        val encKey = resolveEncKey()
        val done = CompletableDeferred<Unit>()

        fun processResult(result: ScanResult) {
            if (done.isCompleted) return
            val mac = result.device?.address?.uppercase(Locale.US) ?: return
            val mfg = result.scanRecord?.getManufacturerSpecificData(FindMyBeaconMatcher.APPLE_COMPANY_ID) ?: return
            var offset = 0
            while (offset + 2 <= mfg.size) {
                val type = mfg[offset].toInt() and 0xFF
                val rawLen = mfg[offset + 1].toInt() and 0xFF
                val len = if (type == FindMyBeaconMatcher.SUBTYPE_PROXIMITY_PAIRING) rawLen and 0x1F else rawLen
                val start = offset + 2
                val end = start + len
                if (end > mfg.size) break
                if (type == FindMyBeaconMatcher.SUBTYPE_PROXIMITY_PAIRING &&
                    len >= 17 && mfg[start] == 0x06.toByte() && encKey != null
                ) {
                    val pt = FindMyBeaconMatcher.decryptBlock(mfg.copyOfRange(start + 1, start + 17), encKey)
                    if (pt != null && isValidCasePlaintext(pt)) {
                        handler.post { onCaseAdvDecrypted(pt, mac) }
                        done.complete(Unit)
                        return
                    }
                } else if (type == FindMyBeaconMatcher.SUBTYPE_OFFLINE_FINDING && len >= 2) {
                    val hit = table.byMac[mac]?.firstOrNull { it.kind == NearbyTargetKind.CASE }
                    if (hit != null) {
                        val sb = mfg[start].toInt() and 0xFF
                        handler.post {
                            onCaseFindMyObserved(mac, result.device, hit.step, len >= 25, sb, result.rssi)
                        }
                    }
                }
                offset = end
            }
        }

        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                processResult(result)
            }

            override fun onBatchScanResults(results: MutableList<ScanResult>) {
                results.forEach { processResult(it) }
            }

            override fun onScanFailed(errorCode: Int) {
                appendLog("Post-ping CaseAdv scan failed (code=$errorCode)")
                done.complete(Unit)
            }
        }
        activeScanCallback = cb
        val filters = FindMyBeaconMatcher.buildScanFilters()
        val settings = FindMyBeaconMatcher.buildLowLatencyScanSettings()
        runCatching { scanner.startScan(filters, settings, cb) }.onFailure { e ->
            activeScanCallback = null
            appendLog("Could not start post-ping CaseAdv scan: ${e.message}")
            return
        }
        try {
            withTimeoutOrNull(durationMs) { done.await() }
        } finally {
            stopScanOnly()
        }
    }

    private data class DirectCaseProbe(
        val macUpper: String,
        val step: Int,
        val label: String,
        val ltk: ByteArray
    )

    private fun buildDirectRatchetCaseProbes(
        table: FindMyBeaconMatcher.BeaconTargetTable
    ): List<DirectCaseProbe> {
        val caseRec = table.records.firstOrNull { it.kind == NearbyTargetKind.CASE } ?: return emptyList()
        val primarySeed = caseRec.primarySecrets.firstOrNull()?.second ?: return emptyList()
        val nowMs = System.currentTimeMillis()
        val learnedStep = loadLearnedOwnerStep(nowMs)
        val wallStep = estimateWallClockPrimaryStep(caseRec, nowMs)
        val ltkStep = learnedStep ?: wallStep ?: return emptyList()
        val ltk = BeaconRatchet.deriveOwnerLtks(primarySeed, listOf(ltkStep))[ltkStep] ?: return emptyList()

        val probes = mutableListOf<DirectCaseProbe>()
        val seenMacs = HashSet<String>()

        fun addProbe(mac: String?, label: String) {
            val clean = mac?.uppercase(Locale.US)?.takeIf { it.length == 17 } ?: return
            if (seenMacs.add(clean)) {
                probes += DirectCaseProbe(clean, ltkStep, label, ltk)
            }
        }

        // 1. Last verified / connected Case MAC (valid up to 24h for secondary 0xFCB2 MAC!)
        loadPersistedLastTargetMac(nowMs)?.let { addProbe(it, "last-mac") }

        // 2. Current Secondary 24h Case MAC (AirPods Pro 3 Case uses 0xFCB2 secondary MAC when separated/nearby DULT)
        val sharedPairing = table.records.firstNotNullOfOrNull { it.pairingDateEpochMs }
        val secCenters = FindMyBeaconMatcher.candidateSecondaryDays(appContext, caseRec, sharedPairing, nowMs)
        val secSeed = caseRec.secondarySecrets.firstOrNull()?.second
        if (secSeed != null && secCenters.isNotEmpty()) {
            val secMat = me.kavishdevar.librepods.core.findmy.BeaconKeyMaterial(
                privateKey = caseRec.privateKey,
                sharedSecret = secSeed,
                secondarySharedSecret = secSeed
            )
            val secStep = secCenters.first()
            val secDk = runCatching { BeaconRatchet.deriveRange(secMat, secStep, secStep).firstOrNull() }.getOrNull()
            if (secDk != null) {
                addProbe(BeaconRatchet.formatBleMac(BeaconRatchet.expectedBleMac(secDk.advKey)), "sec-day-$secStep")
            }
        }

        // 3. Current Primary 15m Case MAC (0x12 Nearby MAC)
        val priMat = me.kavishdevar.librepods.core.findmy.BeaconKeyMaterial(
            privateKey = caseRec.privateKey,
            sharedSecret = primarySeed
        )
        val priDk = runCatching { BeaconRatchet.deriveRange(priMat, ltkStep, ltkStep).firstOrNull() }.getOrNull()
        if (priDk != null) {
            addProbe(BeaconRatchet.formatBleMac(BeaconRatchet.expectedBleMac(priDk.advKey)), "pri-$ltkStep")
        }

        return probes.take(3)
    }

    private data class GattSessionOutcome(
        val success: Boolean,
        val gattBatteryRead: Boolean = false,
        val connectedOnMac: Boolean = false,
        val fatal: Boolean = false,
        val error: String? = null
    )

    @SuppressLint("MissingPermission")
    private suspend fun executeSingleOwnerGattSession(
        macUpper: String,
        fallbackDevice: BluetoothDevice,
        cand: DerivedCaseLtk,
        connectTimeoutMs: Long = GATT_CONNECT_TIMEOUT_MS,
        postConnectTimeoutMs: Long = GATT_POST_CONNECT_TIMEOUT_MS
    ): GattSessionOutcome {
        val staged = withContext(Dispatchers.IO) {
            OwnerConfigStore.updateRandomSlot(mac = macUpper, ltk = cand.ltk, reverse = false)
        }
        if (!staged) {
            return GattSessionOutcome(false, fatal = true, error = "Could not stage Owner LTK slot (check root access).")
        }
        appendLog("Owner LTK staged: step=${cand.step} (${cand.label}, hash=${fnv1aHex(cand.ltk)})")

        val adapter = bluetoothManager?.adapter
        val leDevice = if (adapter != null) {
            remoteLeDevice(adapter, macUpper, addressType = 1) ?: fallbackDevice
        } else {
            fallbackDevice
        }

        val connectedDeferred = CompletableDeferred<Boolean>()
        val outcome = CompletableDeferred<GattSessionOutcome>()
        val commands = listOf(
            CMD_GET_MULTI_STATUS,
            CMD_SET_NEAR_OWNER_TIMEOUT_15M,
            CMD_SET_LEASHING_ON,
            buildSetCentralReferenceTimeCommand()
        )
        var cmdIndex = 0
        var writeInFlight = false
        var waitingForIndication = false
        var readBatteryPending = false
        var readPowerStatePending = false
        var gattBatteryRead = false
        var sawGattConnected = false
        var gattBatteryPercent: Int? = null
        var gattBatteryStatus: BatteryStatus = BatteryStatus.UNKNOWN
        val batteryHexParts = mutableListOf<String>()
        val txRxTranscript = mutableListOf<String>()
        var ownerChar: BluetoothGattCharacteristic? = null
        var ownerCccd: BluetoothGattDescriptor? = null

        fun sendNextOwnerCommand(gatt: BluetoothGatt) {
            val ch = ownerChar ?: return
            if (cmdIndex >= commands.size) {
                _state.value = _state.value.copy(
                    lastKeepAliveTxRx = txRxTranscript.joinToString(" | ").ifBlank { "OK" }
                )
                outcome.complete(GattSessionOutcome(true, gattBatteryRead = gattBatteryRead))
                return
            }
            val payload = commands[cmdIndex]
            val hex = payload.toSpacedHex()
            writeInFlight = true
            waitingForIndication = true
            val rc = writeCharValue(gatt, ch, payload)
            appendLog("TX 4F860002 [${cmdIndex + 1}/${commands.size}] = $hex (rc=$rc)")
            txRxTranscript += "TX:$hex"
            if (rc != BluetoothStatusCodes.SUCCESS) {
                outcome.complete(GattSessionOutcome(false, gattBatteryRead = gattBatteryRead, error = "4F860002 write failed (rc=$rc)"))
            }
        }

        fun proceedToOwnerCccd(gatt: BluetoothGatt) {
            val ch = ownerChar
            val cccd = ownerCccd
            if (ch == null || cccd == null) {
                outcome.complete(
                    GattSessionOutcome(
                        success = gattBatteryRead,
                        gattBatteryRead = gattBatteryRead,
                        fatal = !gattBatteryRead,
                        error = "FMNA 4F860002 characteristic missing."
                    )
                )
                return
            }
            _state.value = _state.value.copy(phaseMessage = "Sending Owner Keep-Alive…")
            gatt.setCharacteristicNotification(ch, true)
            val rc = writeDescriptorValue(gatt, cccd, BluetoothGattDescriptor.ENABLE_INDICATION_VALUE)
            appendLog("TX CCCD 4F860002 = 02 00 (rc=$rc)")
            if (rc != BluetoothStatusCodes.SUCCESS) {
                outcome.complete(GattSessionOutcome(false, gattBatteryRead = gattBatteryRead, error = "CCCD write failed (rc=$rc)"))
            }
        }

        val gattCb = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                handler.post {
                    if (gatt !== activeGatt || outcome.isCompleted) return@post
                    appendLog("GATT state=$newState status=0x${status.toString(16)}")
                    if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                        sawGattConnected = true
                        connectedDeferred.complete(true)
                        runCatching { gatt.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH) }
                        _state.value = _state.value.copy(phaseMessage = "Discovering Case services…")
                        gatt.discoverServices()
                    } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                        connectedDeferred.complete(false)
                        outcome.complete(
                            GattSessionOutcome(
                                success = false,
                                gattBatteryRead = gattBatteryRead,
                                connectedOnMac = sawGattConnected,
                                error = "GATT disconnected (0x${status.toString(16)})"
                            )
                        )
                    }
                }
            }

            override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
                handler.post {
                    if (gatt !== activeGatt || outcome.isCompleted) return@post
                    if (status != BluetoothGatt.GATT_SUCCESS) {
                        outcome.complete(GattSessionOutcome(false, error = "discoverServices failed (0x${status.toString(16)})"))
                        return@post
                    }

                    // 1) Build complete GATT Service/Characteristic dump for Debug UI!
                    val dump = buildGattDump(gatt)
                    _state.value = _state.value.copy(gattServiceDump = dump)
                    appendLog("Discovered ${gatt.services.size} services")

                    ownerChar = gatt.getService(UUID_SVC_FD44)?.getCharacteristic(UUID_CHAR_OWNER_CONFIG)
                    ownerCccd = ownerChar?.getDescriptor(UUID_CCCD)

                    // 2) Check Standard Battery Service 0x180F -> 0x2A19 (and optional 0x2A1A)
                    val batSvc = gatt.getService(UUID_SVC_BATTERY)
                    val batLevelChar = batSvc?.getCharacteristic(UUID_CHAR_BATTERY_LEVEL)
                    if (batLevelChar != null) {
                        readBatteryPending = true
                        _state.value = _state.value.copy(phaseMessage = "Reading 0x180F Battery Service…")
                        val ok = gatt.readCharacteristic(batLevelChar)
                        appendLog("RD 0x2A19 Battery Level (ok=$ok)")
                        if (!ok) {
                            readBatteryPending = false
                            handler.postDelayed({
                                if (gatt === activeGatt && !outcome.isCompleted) proceedToOwnerCccd(gatt)
                            }, 100L)
                        }
                    } else {
                        handler.postDelayed({
                            if (gatt === activeGatt && !outcome.isCompleted) proceedToOwnerCccd(gatt)
                        }, 100L)
                    }
                }
            }

            @Suppress("DEPRECATION")
            @Deprecated("Deprecated in Java")
            override fun onCharacteristicRead(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                status: Int
            ) {
                handleCharRead(gatt, characteristic, characteristic.value ?: ByteArray(0), status)
            }

            override fun onCharacteristicRead(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                value: ByteArray,
                status: Int
            ) {
                handleCharRead(gatt, characteristic, value, status)
            }

            private fun handleCharRead(
                gatt: BluetoothGatt,
                ch: BluetoothGattCharacteristic,
                value: ByteArray,
                status: Int
            ) {
                handler.post {
                    if (gatt !== activeGatt || outcome.isCompleted) return@post
                    val hex = value.toSpacedHex()
                    appendLog("RD RSP ${shortUuid(ch.uuid)} status=0x${status.toString(16)} data=$hex")
                    if (readBatteryPending && ch.uuid == UUID_CHAR_BATTERY_LEVEL) {
                        readBatteryPending = false
                        if (status == BluetoothGatt.GATT_SUCCESS && value.isNotEmpty()) {
                            val pct = value[0].toInt() and 0xFF
                            if (pct in 0..100) {
                                gattBatteryPercent = pct
                                gattBatteryRead = true
                                batteryHexParts += "2A19=$hex"
                            }
                        }
                        val pwrChar = gatt.getService(UUID_SVC_BATTERY)?.getCharacteristic(UUID_CHAR_BATTERY_POWER_STATE)
                        if (pwrChar != null && gatt.readCharacteristic(pwrChar)) {
                            readPowerStatePending = true
                            return@post
                        }
                        commitGattBatteryIfPresent()
                        proceedToOwnerCccd(gatt)
                    } else if (readPowerStatePending && ch.uuid == UUID_CHAR_BATTERY_POWER_STATE) {
                        readPowerStatePending = false
                        if (status == BluetoothGatt.GATT_SUCCESS && value.isNotEmpty()) {
                            val b = value[0].toInt() and 0xFF
                            val chargingBits = (b ushr 4) and 0x03
                            gattBatteryStatus = when (chargingBits) {
                                3 -> BatteryStatus.CHARGING
                                2 -> BatteryStatus.NOT_CHARGING
                                else -> BatteryStatus.UNKNOWN
                            }
                            batteryHexParts += "2A1A=$hex"
                        }
                        commitGattBatteryIfPresent()
                        proceedToOwnerCccd(gatt)
                    }
                }
            }

            private fun commitGattBatteryIfPresent() {
                val pct = gattBatteryPercent ?: return
                val reading = CaseBatteryReading(
                    percent = pct,
                    chargingStatus = gattBatteryStatus,
                    source = CaseBatterySource.BLE_GATT,
                    timestampMs = System.currentTimeMillis(),
                    rawHex = batteryHexParts.joinToString(", ")
                )
                persistBleBattery(reading)
                _state.value = recomputeEffectiveBattery(_state.value.copy(bleCaseBattery = reading))
                pushBleBatteryIntoActiveDeviceIfFallback(reading)
            }

            override fun onDescriptorWrite(
                gatt: BluetoothGatt,
                descriptor: BluetoothGattDescriptor,
                status: Int
            ) {
                handler.post {
                    if (gatt !== activeGatt || outcome.isCompleted) return@post
                    appendLog("CCCD 4F860002 status=0x${status.toString(16)}")
                    if (status != BluetoothGatt.GATT_SUCCESS) {
                        outcome.complete(
                            GattSessionOutcome(
                                false,
                                gattBatteryRead = gattBatteryRead,
                                connectedOnMac = sawGattConnected,
                                error = "Owner encryption rejected (CCCD 0x${status.toString(16)})"
                            )
                        )
                        return@post
                    }
                    // Park random_mac right after CCCD encryption succeeded
                    scope.launch {
                        withContext(Dispatchers.IO) {
                            OwnerConfigStore.updateRandomMac("00:00:00:00:00:00")
                        }
                        if (gatt !== activeGatt || outcome.isCompleted) return@launch
                        cmdIndex = 0
                        sendNextOwnerCommand(gatt)
                    }
                }
            }

            override fun onCharacteristicWrite(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                status: Int
            ) {
                handler.post {
                    if (gatt !== activeGatt || outcome.isCompleted) return@post
                    writeInFlight = false
                    appendLog("Write RSP 4F860002 status=0x${status.toString(16)}")
                    if (status != BluetoothGatt.GATT_SUCCESS) {
                        outcome.complete(
                            GattSessionOutcome(
                                false,
                                gattBatteryRead = gattBatteryRead,
                                error = "4F860002 write rejected (0x${status.toString(16)})"
                            )
                        )
                        return@post
                    }
                    if (!waitingForIndication) {
                        cmdIndex++
                        sendNextOwnerCommand(gatt)
                    }
                }
            }

            @Suppress("DEPRECATION")
            @Deprecated("Deprecated in Java")
            override fun onCharacteristicChanged(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic
            ) {
                handleOwnerIndication(gatt, characteristic.value?.copyOf() ?: return)
            }

            override fun onCharacteristicChanged(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                value: ByteArray
            ) {
                handleOwnerIndication(gatt, value.copyOf())
            }

            private fun handleOwnerIndication(gatt: BluetoothGatt, value: ByteArray) {
                handler.post {
                    if (gatt !== activeGatt || outcome.isCompleted) return@post
                    val hex = value.toSpacedHex()
                    appendLog("RX 4F860002 = $hex")
                    txRxTranscript += "RX:$hex"
                    if (!waitingForIndication) return@post
                    waitingForIndication = false
                    if (!writeInFlight) {
                        cmdIndex++
                        sendNextOwnerCommand(gatt)
                    }
                }
            }
        }

        teardownGattOnly()
        activeGatt = leDevice.connectGatt(
            appContext,
            false,
            gattCb,
            BluetoothDevice.TRANSPORT_LE
        )
        if (activeGatt == null) {
            return GattSessionOutcome(false, error = "connectGatt returned null.")
        }

        val gotConnected = withTimeoutOrNull(connectTimeoutMs) { connectedDeferred.await() }
        val res = if (gotConnected != true) {
            if (outcome.isCompleted) {
                outcome.getCompleted()
            } else {
                GattSessionOutcome(
                    false,
                    gattBatteryRead = gattBatteryRead,
                    connectedOnMac = sawGattConnected,
                    error = "GATT connect timed out (${connectTimeoutMs / 1000}s)."
                )
            }
        } else {
            withTimeoutOrNull(postConnectTimeoutMs) { outcome.await() }
                ?: GattSessionOutcome(
                    false,
                    gattBatteryRead = gattBatteryRead,
                    connectedOnMac = true,
                    error = "GATT session timed out (${postConnectTimeoutMs / 1000}s)."
                )
        }
        teardownGattOnly()
        return res
    }

    private fun buildSetCentralReferenceTimeCommand(): ByteArray {
        val appleEpochSec = (System.currentTimeMillis() / 1000L) - APPLE_EPOCH_OFFSET_SECONDS
        val buf = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(appleEpochSec).array()
        return byteArrayOf(0x01, 0x08, 0x02) + buf
    }

    private fun buildGattDump(gatt: BluetoothGatt): List<String> {
        val lines = mutableListOf<String>()
        for (svc in gatt.services) {
            lines += "SVC ${shortUuid(svc.uuid)} (${svc.uuid})"
            for (ch in svc.characteristics) {
                val props = buildList {
                    val p = ch.properties
                    if (p and BluetoothGattCharacteristic.PROPERTY_READ != 0) add("R")
                    if (p and BluetoothGattCharacteristic.PROPERTY_WRITE != 0) add("W")
                    if (p and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0) add("WnR")
                    if (p and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0) add("N")
                    if (p and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0) add("I")
                }.joinToString("/")
                lines += "  └ CH ${shortUuid(ch.uuid)} [$props]"
            }
        }
        return lines
    }

    private fun deriveRotatingCaseLtkCandidates(
        table: FindMyBeaconMatcher.BeaconTargetTable,
        macUpper: String,
        matchedStep: Int
    ): List<DerivedCaseLtk> {
        val caseRec = table.records.firstOrNull { it.kind == NearbyTargetKind.CASE } ?: return emptyList()
        val primarySeed = caseRec.primarySecrets.firstOrNull()?.second ?: return emptyList()
        val nowMs = System.currentTimeMillis()
        val learnedStep = loadLearnedOwnerStep(nowMs)
        val wallStep = estimateWallClockPrimaryStep(caseRec, nowMs)

        // Prioritize learnedStep FIRST even on primary MACs (the Case's advertised primary MAC
        // can lag 1 step behind its internal LTK counter, e.g. MAC=1137 while live LTK=1138).
        val matchedIsPrimary = matchedStep >= 0 && (wallStep == null || kotlin.math.abs(matchedStep - wallStep) <= 48)
        val steps = linkedSetOf<Int>()
        if (learnedStep != null) {
            steps += learnedStep
        }
        if (matchedIsPrimary) {
            steps += matchedStep
        }
        if (learnedStep != null) {
            steps += learnedStep + 1
            steps += (learnedStep - 1).coerceAtLeast(0)
            steps += learnedStep + 2
            steps += (learnedStep - 2).coerceAtLeast(0)
        }
        if (matchedIsPrimary) {
            steps += matchedStep + 1
            steps += (matchedStep - 1).coerceAtLeast(0)
        }
        if (wallStep != null) {
            steps += wallStep
            steps += wallStep + 1
            steps += (wallStep - 1).coerceAtLeast(0)
        }

        val ordered = steps.take(6)
        appendLog("Owner LTK plan: learned=$learnedStep matched=$matchedStep(primary=$matchedIsPrimary) wall=$wallStep queue=$ordered")
        val ltkMap = BeaconRatchet.deriveOwnerLtks(primarySeed, ordered)
        return ordered.mapNotNull { step ->
            val ltk = ltkMap[step] ?: return@mapNotNull null
            val tag = when {
                step == learnedStep -> "learned-step"
                matchedIsPrimary && step == matchedStep -> "mac-step"
                else -> "probe-step"
            }
            DerivedCaseLtk(step, tag, ltk)
        }
    }

    private suspend fun getFreshBeaconTable(forceRefresh: Boolean): FindMyBeaconMatcher.BeaconTargetTable {
        val now = SystemClock.elapsedRealtime()
        val existing = cachedTable
        if (!forceRefresh && existing != null && (now - cachedTableAtMs) <= TABLE_CACHE_TTL_MS) {
            return existing
        }
        return withContext(Dispatchers.Default) {
            FindMyBeaconMatcher.loadAndDeriveTable(appContext).also {
                cachedTable = it
                cachedTableAtMs = SystemClock.elapsedRealtime()
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun stopScanOnly() {
        activeScanCallback?.let { cb ->
            runCatching { bluetoothManager?.adapter?.bluetoothLeScanner?.stopScan(cb) }
            activeScanCallback = null
        }
    }

    @SuppressLint("MissingPermission")
    private fun teardownGattOnly() {
        val g = activeGatt
        activeGatt = null
        if (g != null) {
            runCatching { g.disconnect() }
            runCatching { g.close() }
        }
    }

    private fun persistPingMeta(ts: Long, ok: Boolean, trigger: OwnerPingTrigger) {
        prefs().edit()
            .putLong(KEY_LAST_PING_MS, ts)
            .putBoolean(KEY_LAST_PING_OK, ok)
            .putString(KEY_LAST_PING_TRIGGER, trigger.name)
            .apply()
    }

    private fun persistBleBattery(reading: CaseBatteryReading) {
        val pct = reading.percent ?: return
        prefs().edit()
            .putInt(KEY_BLE_BAT_PERCENT, pct)
            .putString(KEY_BLE_BAT_CHARGING, reading.chargingStatus.name)
            .putString(KEY_BLE_BAT_SOURCE, reading.source.name)
            .putLong(KEY_BLE_BAT_TS, reading.timestampMs)
            .putString(KEY_BLE_BAT_HEX, reading.rawHex)
            .apply()
    }

    private fun persistAapBattery(reading: CaseBatteryReading) {
        val pct = reading.percent ?: return
        prefs().edit()
            .putInt(KEY_AAP_BAT_PERCENT, pct)
            .putString(KEY_AAP_BAT_CHARGING, reading.chargingStatus.name)
            .putLong(KEY_AAP_BAT_TS, reading.timestampMs)
            .apply()
    }

    private fun persistCoarseBattery(reading: CaseBatteryReading) {
        val tier = reading.coarseLevel ?: return
        prefs().edit()
            .putInt(KEY_COARSE_BAT_ORD, tier.ordinal)
            .putLong(KEY_COARSE_BAT_TS, reading.timestampMs)
            .putString(KEY_COARSE_BAT_HEX, reading.rawHex)
            .apply()
    }

    private fun persistEncKey(encKey: ByteArray) {
        if (encKey.size != 16) return
        val hex = encKey.joinToString("") { "%02x".format(Locale.US, it) }
        val p = prefs()
        if (p.getString(KEY_ENC_KEY_HEX, null) != hex) {
            p.edit().putString(KEY_ENC_KEY_HEX, hex).apply()
        }
    }

    private fun persistLastTargetMac(macUpper: String, nowMs: Long) {
        val clean = macUpper.uppercase(Locale.US).takeIf { it.length == 17 } ?: return
        prefs().edit()
            .putString(KEY_LAST_TARGET_MAC, clean)
            .putLong(KEY_LAST_TARGET_MAC_TS, nowMs)
            .apply()
    }

    private fun loadPersistedLastTargetMac(nowMs: Long): String? {
        val p = prefs()
        val mac = p.getString(KEY_LAST_TARGET_MAC, null) ?: return null
        val ts = p.getLong(KEY_LAST_TARGET_MAC_TS, 0L)
        if (ts <= 0L || (nowMs - ts) > LAST_MAC_DIRECT_TTL_MS) return null
        return mac
    }

    private fun resolveEncKey(): ByteArray? {
        activeAppleDevice()?.state?.value?.magicKeys?.get(MagicKeyType.ENC_KEY)
            ?.takeIf { it.size == 16 }
            ?.let {
                persistEncKey(it)
                return it
            }
        val hex = prefs().getString(KEY_ENC_KEY_HEX, null)?.takeIf { it.length == 32 } ?: return null
        return runCatching {
            ByteArray(16) { i -> hex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
        }.getOrNull()
    }

    private fun activeAppleDevice(): AppleDevice? {
        val list = LibrePodsService.instance?.devices?.value?.values
            ?.filterIsInstance<AppleDevice>()
            ?: return null
        return list.firstOrNull { it.connectionState.value == ConnectionState.CONNECTED }
            ?: list.firstOrNull()
    }

    private fun isValidCasePlaintext(pt: ByteArray): Boolean {
        if (pt.size != 16) return false
        if (pt[1] != 0x20.toByte() || pt[15] != 0x00.toByte()) return false
        return (3..5).all { idx ->
            val b = pt[idx].toInt() and 0xFF
            b == 0xFF || (b and 0x7F) <= 100
        }
    }

    private fun checkOwnerBridgeArmed(): Boolean {
        val directStage2 = File(STAGE2_FLAG_PATH).exists()
        val directConf = OwnerConfigStore.read()
        if (directStage2 && directConf != null && directConf.enabled) {
            return directConf.values.containsKey("random_ltk") || directConf.values.containsKey("public_ltk")
        }
        return runCatching {
            val cmd = "[ -f '$STAGE2_FLAG_PATH' ] && [ -f '${OwnerConfigStore.PATH}' ] && " +
                "grep -q '^enabled=1$' '${OwnerConfigStore.PATH}' && " +
                "grep -Eq '^(random_ltk|public_ltk)=[0-9a-fA-F]{32}$' '${OwnerConfigStore.PATH}' && echo ARMED || echo NO"
            val proc = ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()
            val out = proc.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText().trim() }
            proc.waitFor() == 0 && out == "ARMED"
        }.getOrDefault(false)
    }

    private fun saveLearnedOwnerStep(step: Int) {
        appContext.getSharedPreferences(LTK_PREFS, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_LEARNED_STEP, step)
            .putLong(KEY_LEARNED_AT_MS, System.currentTimeMillis())
            .apply()
    }

    private fun loadLearnedOwnerStep(nowMs: Long): Int? {
        val prefs = appContext.getSharedPreferences(LTK_PREFS, Context.MODE_PRIVATE)
        val savedStep = prefs.getInt(KEY_LEARNED_STEP, -1)
        val savedAt = prefs.getLong(KEY_LEARNED_AT_MS, 0L)
        if (savedStep < 0 || savedAt <= 0L) return null
        val elapsedSteps = ((nowMs - savedAt) / BeaconRatchet.PRIMARY_STEP_MS).toInt()
        return (savedStep + elapsedSteps).coerceAtLeast(0)
    }

    private fun estimateWallClockPrimaryStep(
        rec: FindMyBeaconMatcher.ParsedBeaconRecord,
        nowMs: Long
    ): Int? {
        val align = rec.alignmentDateEpochMs
        val lastIdx = rec.lastIndexObserved
        if (align != null && lastIdx != null) {
            return (lastIdx + ((nowMs - align) / BeaconRatchet.PRIMARY_STEP_MS).toInt()).coerceAtLeast(0)
        }
        val pairing = rec.pairingDateEpochMs
        if (pairing != null) {
            return ((nowMs - pairing) / BeaconRatchet.PRIMARY_STEP_MS).toInt().coerceAtLeast(0)
        }
        return null
    }

    private fun remoteLeDevice(
        adapter: BluetoothAdapter,
        address: String,
        addressType: Int
    ): BluetoothDevice? {
        if (!hiddenApiUnlocked) {
            hiddenApiUnlocked = true
            runCatching { HiddenApiBypass.addHiddenApiExemptions("") }
        }
        return runCatching {
            val method = BluetoothAdapter::class.java.getMethod(
                "getRemoteLeDevice",
                String::class.java,
                Int::class.javaPrimitiveType
            )
            method.isAccessible = true
            method.invoke(adapter, address, addressType) as? BluetoothDevice
        }.getOrNull() ?: runCatching { adapter.getRemoteDevice(address) }.getOrNull()
    }

    @SuppressLint("MissingPermission")
    private fun writeDescriptorValue(
        gatt: BluetoothGatt,
        descriptor: BluetoothGattDescriptor,
        value: ByteArray
    ): Int {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            gatt.writeDescriptor(descriptor, value)
        } else {
            @Suppress("DEPRECATION")
            descriptor.value = value
            @Suppress("DEPRECATION")
            if (gatt.writeDescriptor(descriptor)) BluetoothStatusCodes.SUCCESS else -1
        }
    }

    @SuppressLint("MissingPermission")
    private fun writeCharValue(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        value: ByteArray
    ): Int {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            gatt.writeCharacteristic(characteristic, value, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)
        } else {
            @Suppress("DEPRECATION")
            characteristic.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            @Suppress("DEPRECATION")
            characteristic.value = value
            @Suppress("DEPRECATION")
            if (gatt.writeCharacteristic(characteristic)) BluetoothStatusCodes.SUCCESS else -1
        }
    }

    private fun hasRequiredBluetoothPermissions(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.BLUETOOTH_SCAN) ==
                PackageManager.PERMISSION_GRANTED &&
                ContextCompat.checkSelfPermission(appContext, Manifest.permission.BLUETOOTH_CONNECT) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED
        }
    }

    private fun appendLog(line: String) {
        val ts = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())
        Log.i(TAG, line)
        _state.value = _state.value.copy(
            debugLogs = (_state.value.debugLogs + "$ts  $line").takeLast(40)
        )
    }

    private fun shortUuid(uuid: UUID): String {
        val s = uuid.toString().uppercase(Locale.US)
        return if (s.endsWith("-0000-1000-8000-00805F9B34FB")) {
            "0x${s.substring(4, 8)}"
        } else {
            s.substring(0, 8)
        }
    }

    private fun fnv1aHex(bytes: ByteArray): String {
        var h = 2166136261u
        for (b in bytes) {
            h = h xor (b.toUInt() and 0xFFu)
            h *= 16777619u
        }
        return "%08x".format(Locale.US, h.toInt())
    }

    private fun ByteArray.toSpacedHex(): String =
        joinToString(" ") { "%02X".format(Locale.US, it.toInt() and 0xFF) }
}
