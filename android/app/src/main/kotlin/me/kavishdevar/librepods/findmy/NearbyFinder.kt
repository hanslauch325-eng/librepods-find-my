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
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelUuid
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.kavishdevar.librepods.core.bluetooth.aacp.types.MagicKeyType
import me.kavishdevar.librepods.core.bluetooth.verifyRPA
import me.kavishdevar.librepods.core.devices.AppleDevice
import me.kavishdevar.librepods.core.devices.ComponentStatus
import me.kavishdevar.librepods.core.devices.ConnectionState
import me.kavishdevar.librepods.core.devices.DeviceComponent
import me.kavishdevar.librepods.core.findmy.BeaconKeyMaterial
import me.kavishdevar.librepods.core.findmy.BeaconRatchet
import me.kavishdevar.librepods.core.findmy.FindMyKeyImport
import me.kavishdevar.librepods.debug.FindMyKeyVault
import me.kavishdevar.librepods.services.LibrePodsService
import org.json.JSONObject
import java.time.Instant
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec
import kotlin.math.abs

enum class NearbyTargetKind(val label: String) {
    CASE("Charging Case"),
    LEFT_BUD("Left AirPod"),
    RIGHT_BUD("Right AirPod")
}

enum class NearbyProximityLevel(val label: String) {
    NO_SIGNAL("No signal"),
    SIGNAL_LOST("Signal lost – move slowly"),
    FAR("Far away"),
    NEAR("Nearby"),
    VERY_NEAR("Very close"),
    IMMEDIATE("Right here")
}

enum class NearbySignalSource(val label: String) {
    NONE("None"),
    FINDMY_0X12_SHORT("FindMy 0x12 (Short)"),
    FINDMY_0X12_LONG("FindMy 0x12 (Long)"),
    FINDMY_DULT("FindMy DULT 0xFCB2"),
    CONTINUITY_0X07_CASE("Continuity 0x07 (Case)"),
    CONTINUITY_0X07_BUDS("Continuity 0x07 (Buds)"),
    CONTINUITY_0X07_MODEL("Continuity 0x07 (Model fallback)"),
    CONTINUITY_RPA("Continuity (IRK RPA)"),
    CONNECTED_RSSI("Connected RSSI")
}

data class NearbyTargetReading(
    val kind: NearbyTargetKind,
    val hasBeaconKey: Boolean = false,
    val isOutOfCase: Boolean = false,
    val componentStatus: ComponentStatus? = null,
    val proximity: NearbyProximityLevel = NearbyProximityLevel.NO_SIGNAL,
    /** Normalized bar strength 0f..1f for the visual indicator (not a percentage). */
    val signalLevel: Float = 0f,
    val isStale: Boolean = false,
    val source: NearbySignalSource = NearbySignalSource.NONE,
    val matchedMac: String? = null,
    val rawRssi: Int? = null,
    val smoothedRssi: Float? = null,
    val ratchetInfo: String? = null,
    val msSinceLastPacket: Long? = null,
    val packetCount: Int = 0
)

data class NearbyFinderState(
    val isScanning: Boolean = false,
    val bluetoothEnabled: Boolean = true,
    val hasScanPermission: Boolean = true,
    val hasConnectPermission: Boolean = true,
    val hasBeaconKeys: Boolean = false,
    val hasLocalMagicKeys: Boolean = false,
    val derivedMacCount: Int = 0,
    val loadedRecordSummary: String = "",
    val unmatchedDultSummary: String = "",
    val lastKeyRefreshAtMs: Long = 0L,
    val activeDeviceName: String? = null,
    val activeDeviceConnected: Boolean = false,
    val errorMessage: String? = null,
    val targets: Map<NearbyTargetKind, NearbyTargetReading> = NearbyTargetKind.entries.associateWith {
        NearbyTargetReading(kind = it)
    }
)

/**
 * BLE-based RSSI proximity finder for AirPods (Case, Left Bud, Right Bud).
 *
 * Combines three signal paths with clean priority:
 * 1. **Find My (`0x004C` type `0x12` short/long + DULT `0xFCB2`)** via precomputed rotating
 *    P-224 MACs for Case, Left Bud, and Right Bud — including `pairingDate`, `alignmentDate`,
 *    `lastIndexObserved`, `sharedSecret`, `secondarySharedSecret` & `secureLocationsSharedSecret`,
 *    plus automatic background fallback search (wide window) on unexpected step drift.
 * 2. **Continuity (`0x004C` type `0x07` + IRK-verified RPAs)** via `ENC_KEY` and `verifyRPA`.
 * 3. **Connected RSSI fallback (`BluetoothGatt.readRemoteRssi()`)** for actively connected buds.
 */
class NearbyFinder(context: Context) {

    companion object {
        private const val TAG = "NearbyFinder"

        private const val APPLE_COMPANY_ID = 0x004C
        private const val SUBTYPE_PROXIMITY_PAIRING = 0x07
        private const val SUBTYPE_OFFLINE_FINDING = 0x12
        private const val OFFLINE_FINDING_LONG_LEN = 0x19 // 25 bytes (Separated)
        private const val OFFLINE_FINDING_SHORT_MIN_LEN = 2 // 0x12 0x02 (Nearby)

        private val DULT_PARCEL: ParcelUuid =
            ParcelUuid.fromString("0000fcb2-0000-1000-8000-00805f9b34fb")

        /** Primary window half-width in 15-min steps (±10 = ±2.5 h around each anchor; very fast). */
        private const val PRIMARY_HALF_WINDOW = 10
        /** Secondary window half-width in 24 h steps (±10 days; plus 0..45 for fresh pairings). */
        private const val SECONDARY_HALF_WINDOW = 10
        /** Staged fallback search windows for unexpected step offsets on live 0xFCB2/0x12 MACs. */
        private const val WIDE_PRIMARY_FAST_HALF_WINDOW = 60
        private const val WIDE_PRIMARY_HALF_WINDOW = 240
        private const val WIDE_SECONDARY_HALF_WINDOW = 30
        /** Re-derive key table every 3 minutes. */
        private const val KEY_REFRESH_INTERVAL_MS = 3 * 60 * 1000L

        /** Slightly gray out after 12 s without a packet; signal is only considered lost after 30 s. */
        private const val STALE_AFTER_MS = 12_000L
        private const val LOST_AFTER_MS = 30_000L
        /** Fallback sources step in once Find My 0x12/0xFCB2 pauses for more than 2.5 s. */
        private const val FALLBACK_GRACE_MS = 2_500L
        private const val SCAN_RESTART_COOLDOWN_MS = 10_000L
        private const val DUPLICATE_SAMPLE_WINDOW_MS = 180L
        private const val GATT_CONNECT_TIMEOUT_MS = 4_000L
        private const val GATT_RECONNECT_COOLDOWN_MS = 30_000L
        private const val GATT_FALLBACK_AFTER_MS = 8_000L
        private const val GATT_FALLBACK_NO_KEYS_MS = 1_500L
        private const val OWNER_KEEP_ALIVE_PREFS = "owner_keep_alive_prefs"
        private const val KEY_ENC_KEY_HEX = "persisted_enc_key_hex"

        /**
         * Fast, direct EMA smoothing without median dead time:
         * reacts immediately to the very first new packet (~1 s).
         */
        private const val EMA_ALPHA_STEADY = 0.72f
        private const val EMA_ALPHA_FAST = 0.88f
        private const val FAST_JUMP_THRESHOLD_DBM = 5f

        /** Realistic near-field range for AirPods (measured up to -6 dBm in nRF Connect). */
        private const val RSSI_MIN_DBM = -95f
        private const val RSSI_MAX_DBM = -15f
        private const val CONNECTED_RSSI_POLL_MS = 1_500L

        private const val OFFSET_PREFS = "nearby_ratchet_offsets"

        /** Process-wide cache so reopening Find Nearby is ready in 0 ms. */
        private data class DerivedCache(
            val vaultHash: Int,
            val bucket15m: Long,
            val records: List<ParsedBeaconRecord>,
            val byMac: Map<String, List<DerivedTarget>>,
            val byAdvKey: Map<String, DerivedTarget>,
            val summary: String
        )

        @Volatile
        private var cachedDerived: DerivedCache? = null

        @Volatile
        private var sharedInstance: NearbyFinder? = null

        /**
         * Returns the process-wide shared [NearbyFinder] so Find My Map, Find Nearby,
         * ColorOS Native Settings, and Find Hub share live RSSI readings with 0ms wait.
         */
        fun getInstance(context: Context): NearbyFinder =
            sharedInstance ?: synchronized(this) {
                sharedInstance ?: NearbyFinder(context.applicationContext).also {
                    sharedInstance = it
                }
            }
    }

    private data class ParsedBeaconRecord(
        val kind: NearbyTargetKind,
        val rawName: String,
        val privateKey: ByteArray,
        val primarySecrets: List<Pair<String, ByteArray>>,
        val secondarySecrets: List<Pair<String, ByteArray>>,
        val pairingDateEpochMs: Long?,
        val alignmentDateEpochMs: Long?,
        val lastIndexObserved: Int?
    )

    private data class DerivedTarget(
        val kind: NearbyTargetKind,
        val macAddress: String,
        val advKey: ByteArray,
        val ratchetLabel: String,
        val step: Int,
        val delta: Int
    )

    private data class TargetTracker(
        var smoothedRssi: Float? = null,
        var lastRawRssi: Int? = null,
        var lastPacketElapsedMs: Long = 0L,
        var lastFindMyElapsedMs: Long = 0L,
        var lastSource: NearbySignalSource = NearbySignalSource.NONE,
        var lastMac: String? = null,
        var lastRatchetInfo: String? = null,
        var packetCount: Int = 0,
        var everSeen: Boolean = false
    )

    private val appContext = context.applicationContext
    private val keyVault = FindMyKeyVault(appContext)
    private val bluetoothManager =
        appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager

    private val _state = MutableStateFlow(NearbyFinderState())
    val state: StateFlow<NearbyFinderState> = _state.asStateFlow()

    private var scope: CoroutineScope? = null
    @Volatile
    private var started = false
    @Volatile
    private var scanning = false
    private var nextScanRetryMs = 0L
    @Volatile
    private var lastScanStartElapsedMs = 0L
    @Volatile
    private var lastGattConnectAttemptMs = 0L
    @Volatile
    private var lastGattCloseMs = 0L

    /** O(1) lookup: MAC ("AA:BB:CC:DD:EE:FF") -> candidates. */
    private val macLookup = ConcurrentHashMap<String, MutableList<DerivedTarget>>()

    /** Full 28-byte advKey lookup (hex) for Separated `0x12 0x19` packets. */
    private val advKeyLookup = ConcurrentHashMap<String, DerivedTarget>()

    @Volatile
    private var targetsWithKeys: Set<NearbyTargetKind> = emptySet()

    @Volatile
    private var parsedRecords: List<ParsedBeaconRecord> = emptyList()

    private val offsetPrefs = appContext.getSharedPreferences(OFFSET_PREFS, Context.MODE_PRIVATE)
    private val savedLearnedSteps = ConcurrentHashMap<String, Int>()
    @Volatile
    private var keysReady = false

    @Volatile
    private var firstPacketLogged = false
    private val pendingEarlyPackets = ConcurrentHashMap<String, Triple<Int, Boolean, Long>>()

    /** Tracking for unmatched strong 0xFCB2/0x12 MACs (for one-time wide search & debug). */
    private val wideCheckedMacs = ConcurrentHashMap<String, Boolean>()
    private val unmatchedDultMacs = ConcurrentHashMap<String, Pair<Int, Long>>()

    /** Cache for last seen BluetoothDevices (including LE address type) & FMNA state per MAC. */
    private val seenDevicesByMac = ConcurrentHashMap<String, BluetoothDevice>()
    private val seenFmnaStateByMac = ConcurrentHashMap<String, String>()

    /** Cache for IRK RPA verification. */
    private val rpaVerificationCache = ConcurrentHashMap<String, Boolean>()
    @Volatile
    private var lastVerifiedBudRpa: String? = null
    @Volatile
    private var continuityLeftOut: Boolean? = null
    @Volatile
    private var continuityRightOut: Boolean? = null
    @Volatile
    private var continuityStatusAtElapsedMs: Long = 0L

    private val trackers = ConcurrentHashMap<NearbyTargetKind, TargetTracker>().apply {
        NearbyTargetKind.entries.forEach { put(it, TargetTracker()) }
    }

    private var rssiGatt: BluetoothGatt? = null
    @Volatile
    private var rssiGattConnected = false
    @Volatile
    private var rssiGattMac: String? = null
    private var rssiPollJob: Job? = null

    fun hasScanPermission(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.BLUETOOTH_SCAN
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.ACCESS_FINE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED
        }

    fun hasConnectPermission(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.BLUETOOTH_CONNECT
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }

    /** Returns the BluetoothDevice last matched via BLE scan for a target (preserves RANDOM address type). */
    private fun connectionMac(kind: NearbyTargetKind): String? {
        val tracker = trackers[kind] ?: return null
        return synchronized(tracker) {
            if (SystemClock.elapsedRealtime() - tracker.lastPacketElapsedMs !in 0L..LOST_AFTER_MS ||
                tracker.lastSource == NearbySignalSource.CONTINUITY_0X07_MODEL ||
                (kind == NearbyTargetKind.CASE && tracker.lastRatchetInfo == "IRK 0x07 (Open Case)")
            ) null else tracker.lastMac
        }
    }

    fun latestDeviceFor(kind: NearbyTargetKind): BluetoothDevice? {
        return connectionMac(kind)?.let { seenDevicesByMac[it] }
    }

    fun latestFmnaStateFor(kind: NearbyTargetKind): String? {
        return connectionMac(kind)?.let { seenFmnaStateByMac[it] }
    }

    private val activeClients = mutableSetOf<String>()

    /**
     * Ref-counted start for shared callers (e.g. Find My Map + Find Nearby).
     * Starts BLE scanning on the first active client and keeps live RSSI readings warm
     * across screen transitions.
     */
    @Synchronized
    fun acquire(clientId: String) {
        activeClients += clientId
        if (!started) {
            start()
        }
    }

    /**
     * Ref-counted stop for shared callers. Only stops the BLE scan when no active
     * client remains.
     */
    @Synchronized
    fun release(clientId: String) {
        activeClients -= clientId
        if (activeClients.isEmpty()) {
            stop()
        }
    }

    @Synchronized
    @SuppressLint("MissingPermission")
    fun start() {
        if (started) return
        started = true

        val adapter = bluetoothManager?.adapter
        val btOn = adapter?.isEnabled == true
        val scanPerm = hasScanPermission()
        val connectPerm = hasConnectPermission()

        _state.value = _state.value.copy(
            bluetoothEnabled = btOn,
            hasScanPermission = scanPerm,
            hasConnectPermission = connectPerm,
            errorMessage = null
        )

        scope?.cancel()
        val newScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        scope = newScope
        nextScanRetryMs = 0L
        firstPacketLogged = false
        pendingEarlyPackets.clear()
        wideCheckedMacs.clear()

        if (!btOn) {
            _state.value = _state.value.copy(
                isScanning = false,
                errorMessage = "Bluetooth is turned off. Please enable Bluetooth to search nearby."
            )
            return
        }
        if (!scanPerm) {
            _state.value = _state.value.copy(
                isScanning = false,
                errorMessage = "Nearby Bluetooth scan permission is missing."
            )
            return
        }

        // Start BLE scan IMMEDIATELY (0 ms delay) while keys are loaded in parallel from cache/ratchet
        me.kavishdevar.librepods.core.bluetooth.ble.BLEManager.addCaseAdvListener(bleManagerCaseListener)
        CaseSoundPlayer.getInstance(appContext).onConnectedCaseRssi = { mac, rssi ->
            if (started) {
                val nowElapsed = SystemClock.elapsedRealtime()
                val caseTracker = trackers[NearbyTargetKind.CASE]
                val findMyFresh = caseTracker != null &&
                    caseTracker.lastFindMyElapsedMs > 0L &&
                    (nowElapsed - caseTracker.lastFindMyElapsedMs) < FALLBACK_GRACE_MS
                if (!findMyFresh) {
                    recordSample(
                        kind = NearbyTargetKind.CASE,
                        rssi = rssi,
                        source = NearbySignalSource.CONNECTED_RSSI,
                        mac = mac,
                        ratchetInfo = "Filter Accept List GATT",
                        isFindMy = false
                    )
                }
            }
        }
        startBleScan(adapter)
        startTicker(newScope)
        startKeyRefreshLoop(newScope)
        startConnectedRssiFallback(newScope)

        newScope.launch {
            loadKeysAndDeriveMacs()
            if (!started) return@launch
            replayPendingEarlyPackets()
            publishSnapshot()
        }
    }

    @Synchronized
    @SuppressLint("MissingPermission")
    fun stop() {
        started = false
        CaseSoundPlayer.getInstance(appContext).onConnectedCaseRssi = null
        me.kavishdevar.librepods.core.bluetooth.ble.BLEManager.removeCaseAdvListener(bleManagerCaseListener)
        stopBleScans()
        lastScanStartElapsedMs = 0L
        rssiPollJob?.cancel()
        rssiPollJob = null
        scope?.cancel()
        scope = null
        rpaVerificationCache.clear()
        wideCheckedMacs.clear()
        unmatchedDultMacs.clear()
        _state.value = _state.value.copy(isScanning = false)
    }

    fun refreshKeys() {
        scope?.launch {
            wideCheckedMacs.clear()
            loadKeysAndDeriveMacs()
            publishSnapshot()
        }
    }

    private suspend fun loadKeysAndDeriveMacs() = withContext(Dispatchers.Default) {
        val raw = keyVault.load()
        if (raw.isNullOrBlank()) {
            parsedRecords = emptyList()
            targetsWithKeys = emptySet()
            macLookup.clear()
            advKeyLookup.clear()
            keysReady = true
            _state.value = _state.value.copy(
                hasBeaconKeys = false,
                derivedMacCount = 0,
                loadedRecordSummary = "none"
            )
            return@withContext
        }

        val now = System.currentTimeMillis()
        val bucket = now / BeaconRatchet.PRIMARY_STEP_MS
        val vaultHash = raw.hashCode()
        val cached = cachedDerived
        if (cached != null && cached.vaultHash == vaultHash && cached.bucket15m == bucket) {
            parsedRecords = cached.records
            targetsWithKeys = cached.records.map { it.kind }.toSet()
            macLookup.clear()
            cached.byMac.forEach { (k, v) -> macLookup[k] = v.toMutableList() }
            advKeyLookup.clear()
            advKeyLookup.putAll(cached.byAdvKey)
            keysReady = true
            _state.value = _state.value.copy(
                hasBeaconKeys = cached.records.isNotEmpty(),
                derivedMacCount = macLookup.size,
                loadedRecordSummary = cached.summary,
                lastKeyRefreshAtMs = now
            )
            Log.i(TAG, "NearbyFinder: Cache-Hit (${cached.records.size} Records -> ${macLookup.size} Ziel-MACs in 0 ms)")
            return@withContext
        }

        val records = parseBeaconRecords(raw)
        parsedRecords = records
        targetsWithKeys = records.map { it.kind }.toSet()

        rebuildMacLookup(records, now, vaultHash)
        keysReady = true
    }

    private fun replayPendingEarlyPackets() {
        val snap = pendingEarlyPackets.entries.toList()
        pendingEarlyPackets.clear()
        for ((macUpper, triple) in snap) {
            val (rssi, isDult, _) = triple
            val hits = macLookup[macUpper]
            if (!hits.isNullOrEmpty()) {
                val best = hits.minBy { abs(it.delta) }
                unmatchedDultMacs.remove(macUpper)
                saveLearnedStep(best.kind, best.step, isSecondary = !best.ratchetLabel.startsWith("primary"))
                recordSample(
                    kind = best.kind,
                    rssi = rssi,
                    source = if (isDult) NearbySignalSource.FINDMY_DULT else NearbySignalSource.FINDMY_0X12_SHORT,
                    mac = macUpper,
                    ratchetInfo = "${best.ratchetLabel} step=${best.step} (Δ${best.delta})",
                    isFindMy = true
                )
            } else if (isDult) {
                scheduleWideMatchSearch(macUpper, rssi, isDult = true)
            }
        }
    }

    private fun saveLearnedStep(kind: NearbyTargetKind, step: Int, isSecondary: Boolean = false) {
        if (step < 0) return
        val key = if (isSecondary) "sec_${kind.name}" else "pri_${kind.name}"
        if (savedLearnedSteps.put(key, step) == step) return
        val prefix = if (isSecondary) "sec_" else ""
        offsetPrefs.edit()
            .putInt("${prefix}step_${kind.name}", step)
            .putLong("${prefix}time_${kind.name}", System.currentTimeMillis())
            .apply()
    }

    private fun loadLearnedStepCenter(kind: NearbyTargetKind, nowEpochMs: Long): Int? {
        val savedStep = offsetPrefs.getInt("step_${kind.name}", -1)
        val savedTime = offsetPrefs.getLong("time_${kind.name}", 0L)
        if (savedStep <= 0 || savedTime <= 0L) return null
        val ageMs = nowEpochMs - savedTime
        if (ageMs < -60_000L || ageMs > 14L * 86_400_000L) return null
        val elapsedSteps = (ageMs / BeaconRatchet.PRIMARY_STEP_MS).toInt()
        return (savedStep + elapsedSteps).coerceAtLeast(0)
    }

    private fun loadLearnedSecondaryCenter(kind: NearbyTargetKind, nowEpochMs: Long): Int? {
        val savedStep = offsetPrefs.getInt("sec_step_${kind.name}", -1)
        val savedTime = offsetPrefs.getLong("sec_time_${kind.name}", 0L)
        if (savedStep < 0 || savedTime <= 0L) return null
        val ageMs = nowEpochMs - savedTime
        if (ageMs < -60_000L || ageMs > 60L * 86_400_000L) return null
        // Secondary ratchet advances slower than calendar days -> saved step stays close!
        return savedStep
    }

    /**
     * Parses `beacons.enc` preferably directly as structured JSON (`beacons[]`), so that:
     * - `"iPhone"` is cleanly skipped,
     * - `pairingDate`, `alignmentDate`, `lastIndexObserved`, `sharedSecret`, `secondarySharedSecret`
     *   AND `secureLocationsSharedSecret` are preserved per record without regex mixing,
     * - Case, Left Bud, and Right Bud are accurately classified.
     */
    private fun parseBeaconRecords(payload: String): List<ParsedBeaconRecord> {
        val jsonOut = parseBeaconRecordsFromJson(payload)
        if (jsonOut.isNotEmpty()) return jsonOut

        // Fallback for pasted plist/text formats via FindMyKeyImport
        val fallback = FindMyKeyImport.parse(payload)
        val used = mutableSetOf<NearbyTargetKind>()
        return fallback.mapIndexedNotNull { idx, mat ->
            val name = mat.name ?: mat.label ?: mat.model ?: "#$idx"
            if (name.equals("iPhone", ignoreCase = true)) return@mapIndexedNotNull null
            val kind = classifyKind(name, mat.productId, null, used)
            used += kind
            val sec = buildList {
                mat.secondarySharedSecret?.let { add("secondary" to it) }
            }
            ParsedBeaconRecord(
                kind = kind,
                rawName = name,
                privateKey = mat.privateKey,
                primarySecrets = listOf("primary" to mat.sharedSecret),
                secondarySecrets = sec,
                pairingDateEpochMs = mat.pairingDateEpochMs,
                alignmentDateEpochMs = mat.alignmentDateEpochMs,
                lastIndexObserved = null
            )
        }
    }

    private fun parseBeaconRecordsFromJson(payload: String): List<ParsedBeaconRecord> {
        return runCatching {
            val root = JSONObject(payload)
            val arr = root.optJSONArray("beacons") ?: return emptyList()
            val out = mutableListOf<ParsedBeaconRecord>()
            val used = mutableSetOf<NearbyTargetKind>()

            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val name = obj.optString("name").orEmpty().trim()
                val model = obj.optString("model").orEmpty().trim()
                val label = obj.optString("label").orEmpty().trim()
                val roleId = if (obj.has("roleId") && !obj.isNull("roleId")) obj.optInt("roleId", -1) else null
                val productId = if (obj.has("productId") && !obj.isNull("productId")) obj.optInt("productId", -1).takeIf { it > 0 } else null

                // Skip iPhone record (like CaseLocationFetcher)
                if (name.equals("iPhone", ignoreCase = true)) continue

                val rawPriv = decodeBytes(obj.optString("privateKey")) ?: continue
                val privateKey = when {
                    rawPriv.size == 28 -> rawPriv
                    rawPriv.size > 28 -> rawPriv.copyOfRange(rawPriv.size - 28, rawPriv.size)
                    else -> continue
                }
                if (privateKey.all { it == 0.toByte() }) continue

                val sharedSecret = decodeBytes(obj.optString("sharedSecret"))?.takeIf { it.size == 32 }
                    ?: continue
                val sec1 = decodeBytes(obj.optString("secondarySharedSecret"))?.takeIf { it.size == 32 }
                val sec2 = decodeBytes(obj.optString("secureLocationsSharedSecret"))?.takeIf { it.size == 32 }

                val secondaryList = buildList {
                    if (sec1 != null) add("secondary" to sec1)
                    if (sec2 != null && (sec1 == null || !sec2.contentEquals(sec1))) {
                        add("secureLoc" to sec2)
                    }
                }

                val pairingDate = decodeDate(obj.optString("pairingDate"))
                val alignmentDate = if (obj.isNull("alignmentDate")) null else decodeDate(obj.optString("alignmentDate"))
                val lastIdx = if (obj.has("lastIndexObserved") && !obj.isNull("lastIndexObserved")) {
                    obj.optInt("lastIndexObserved", -1).takeIf { it >= 0 }
                } else null

                val metaText = listOf(name, label, model).filter { it.isNotBlank() }.joinToString(" ")
                val kind = classifyKind(metaText, productId, roleId, used)
                used += kind

                out += ParsedBeaconRecord(
                    kind = kind,
                    rawName = name.ifBlank { kind.label },
                    privateKey = privateKey,
                    primarySecrets = listOf("primary" to sharedSecret),
                    secondarySecrets = secondaryList,
                    pairingDateEpochMs = pairingDate,
                    alignmentDateEpochMs = alignmentDate,
                    lastIndexObserved = lastIdx
                )
            }
            out
        }.getOrDefault(emptyList())
    }

    private fun classifyKind(
        metaText: String,
        productId: Int?,
        roleId: Int?,
        used: Set<NearbyTargetKind>
    ): NearbyTargetKind {
        val low = metaText.lowercase()
        return when {
            productId == 8233 || listOf("case", "ladecase", "etui", "8233").any { low.contains(it) } ->
                NearbyTargetKind.CASE

            listOf("left", "links", "linker").any { low.contains(it) } ->
                NearbyTargetKind.LEFT_BUD

            listOf("right", "rechts", "rechter").any { low.contains(it) } ->
                NearbyTargetKind.RIGHT_BUD

            roleId == 0 && NearbyTargetKind.LEFT_BUD !in used -> NearbyTargetKind.LEFT_BUD
            roleId == 1 && NearbyTargetKind.RIGHT_BUD !in used -> NearbyTargetKind.RIGHT_BUD
            roleId == 2 && NearbyTargetKind.CASE !in used -> NearbyTargetKind.CASE

            else -> listOf(
                NearbyTargetKind.CASE,
                NearbyTargetKind.LEFT_BUD,
                NearbyTargetKind.RIGHT_BUD
            ).firstOrNull { it !in used } ?: NearbyTargetKind.CASE
        }
    }

    private suspend fun rebuildMacLookup(
        records: List<ParsedBeaconRecord>,
        nowEpochMs: Long,
        vaultHash: Int = cachedDerived?.vaultHash ?: 0
    ) {
        val t0 = SystemClock.elapsedRealtime()
        val sharedPairing = records.firstNotNullOfOrNull { it.pairingDateEpochMs }

        // Derive all records (Case, Left, Right) in parallel across multiple CPU cores -> ~3x faster!
        val perRecordResults = coroutineScope {
            records.map { rec ->
                async(Dispatchers.Default) {
                    val localMac = HashMap<String, MutableList<DerivedTarget>>()
                    val localAdvKey = HashMap<String, DerivedTarget>()

                    val centersPrimary = candidatePrimarySteps(rec, sharedPairing, nowEpochMs)
                    val centersSecondary = candidateSecondaryDays(rec, sharedPairing, nowEpochMs)
                    val summaryPart =
                        "${rec.kind.label}(${rec.rawName}:p=${centersPrimary.joinToString("/")},s=${centersSecondary.joinToString("/")})"

                    // 1) Primary window (±PRIMARY_HALF_WINDOW per anchor)
                    for ((label, secret) in rec.primarySecrets) {
                        val mat = BeaconKeyMaterial(rec.privateKey, secret)
                        val ranges = mergeRanges(
                            centersPrimary.map { c ->
                                (c - PRIMARY_HALF_WINDOW).coerceAtLeast(0)..(c + PRIMARY_HALF_WINDOW)
                            }
                        )
                        val refCenter = centersPrimary.firstOrNull() ?: 0
                        for (range in ranges) {
                            val keys = runCatching {
                                BeaconRatchet.deriveRange(mat, range.first, range.last)
                            }.getOrDefault(emptyList())
                            for (dk in keys) {
                                val mac = BeaconRatchet.formatBleMac(BeaconRatchet.expectedBleMac(dk.advKey))
                                val dt = DerivedTarget(
                                    kind = rec.kind,
                                    macAddress = mac,
                                    advKey = dk.advKey,
                                    ratchetLabel = label,
                                    step = dk.index,
                                    delta = dk.index - refCenter
                                )
                                localMac.getOrPut(mac) { mutableListOf() }.add(dt)
                                localAdvKey[dk.advKey.toHexLower()] = dt
                            }
                        }
                    }

                    // 2) Secondary window (AirPods Left/Right transmit 27-byte 0xFCB2 via secondarySharedSecret;
                    //    the step advances slower than calendar days -> always cover from 0 as well!)
                    for ((label, secSecret) in rec.secondarySecrets) {
                        val mat = BeaconKeyMaterial(rec.privateKey, secSecret, secSecret)
                        val rawRanges = mutableListOf<IntRange>()
                        val maxDay = centersSecondary.maxOrNull() ?: 0
                        if (maxDay <= 90) {
                            rawRanges += 0..minOf(maxDay + 7, 45)
                        } else {
                            rawRanges += 0..20
                        }
                        for (d in centersSecondary) {
                            rawRanges += (d - SECONDARY_HALF_WINDOW).coerceAtLeast(0)..(d + SECONDARY_HALF_WINDOW)
                        }
                        val ranges = mergeRanges(rawRanges)
                        val refDay = centersSecondary.firstOrNull() ?: 0
                        for (range in ranges) {
                            val keys = runCatching {
                                BeaconRatchet.deriveRange(mat, range.first, range.last)
                            }.getOrDefault(emptyList())
                            for (dk in keys) {
                                val mac = BeaconRatchet.formatBleMac(BeaconRatchet.expectedBleMac(dk.advKey))
                                val dt = DerivedTarget(
                                    kind = rec.kind,
                                    macAddress = mac,
                                    advKey = dk.advKey,
                                    ratchetLabel = label,
                                    step = dk.index,
                                    delta = dk.index - refDay
                                )
                                localMac.getOrPut(mac) { mutableListOf() }.add(dt)
                                localAdvKey[dk.advKey.toHexLower()] = dt
                            }
                        }
                    }

                    Triple(summaryPart, localMac, localAdvKey)
                }
            }.awaitAll()
        }

        val nextByMac = HashMap<String, MutableList<DerivedTarget>>()
        val nextByAdvKey = HashMap<String, DerivedTarget>()
        val summaryParts = mutableListOf<String>()

        for ((summaryPart, localMac, localAdvKey) in perRecordResults) {
            summaryParts += summaryPart
            for ((mac, list) in localMac) {
                nextByMac.getOrPut(mac) { mutableListOf() }.addAll(list)
            }
            nextByAdvKey.putAll(localAdvKey)
        }

        macLookup.clear()
        macLookup.putAll(nextByMac)
        advKeyLookup.clear()
        advKeyLookup.putAll(nextByAdvKey)

        val summary = summaryParts.joinToString(", ")
        if (vaultHash != 0) {
            cachedDerived = DerivedCache(
                vaultHash = vaultHash,
                bucket15m = nowEpochMs / BeaconRatchet.PRIMARY_STEP_MS,
                records = records,
                byMac = nextByMac.mapValues { it.value.toList() },
                byAdvKey = HashMap(nextByAdvKey),
                summary = summary
            )
        }
        _state.value = _state.value.copy(
            hasBeaconKeys = records.isNotEmpty(),
            derivedMacCount = macLookup.size,
            loadedRecordSummary = summary,
            lastKeyRefreshAtMs = nowEpochMs
        )
        val dtMs = SystemClock.elapsedRealtime() - t0
        Log.i(TAG, "NearbyFinder: ${records.size} Records -> ${macLookup.size} Ziel-MACs in ${dtMs} ms [$summary]")
    }

    private fun candidatePrimarySteps(
        rec: ParsedBeaconRecord,
        sharedPairing: Long?,
        nowEpochMs: Long
    ): List<Int> {
        val centers = linkedSetOf<Int>()
        // Check this bud's/case's learned real ratchet step first!
        loadLearnedStepCenter(rec.kind, nowEpochMs)?.let { centers += it }
        val pairing = rec.pairingDateEpochMs ?: sharedPairing
        if (pairing != null) {
            centers += ((nowEpochMs - pairing) / BeaconRatchet.PRIMARY_STEP_MS).toInt().coerceAtLeast(0)
        }
        val align = rec.alignmentDateEpochMs
        if (align != null) {
            val deltaSteps = ((nowEpochMs - align) / BeaconRatchet.PRIMARY_STEP_MS).toInt().coerceAtLeast(0)
            // If lastIndexObserved is present, that is the true ratchet position at alignmentDate!
            if (rec.lastIndexObserved != null) {
                centers += (rec.lastIndexObserved + deltaSteps).coerceAtLeast(0)
            }
            centers += deltaSteps
        }
        if (centers.isEmpty()) centers += 0
        return centers.toList()
    }

    private fun candidateSecondaryDays(
        rec: ParsedBeaconRecord,
        sharedPairing: Long?,
        nowEpochMs: Long
    ): List<Int> {
        val centers = linkedSetOf<Int>()
        // Check this bud's learned real secondary step first!
        loadLearnedSecondaryCenter(rec.kind, nowEpochMs)?.let { centers += it }
        val pairing = rec.pairingDateEpochMs ?: sharedPairing
        if (pairing != null) {
            centers += ((nowEpochMs - pairing) / BeaconRatchet.SECONDARY_STEP_MS).toInt().coerceAtLeast(0)
        }
        val align = rec.alignmentDateEpochMs
        if (align != null) {
            centers += ((nowEpochMs - align) / BeaconRatchet.SECONDARY_STEP_MS).toInt().coerceAtLeast(0)
        }
        if (centers.isEmpty()) centers += 0
        return centers.toList()
    }

    private fun mergeRanges(ranges: List<IntRange>): List<IntRange> {
        if (ranges.isEmpty()) return emptyList()
        val sorted = ranges.sortedBy { it.first }
        val merged = mutableListOf<IntRange>()
        var cur = sorted[0]
        for (i in 1 until sorted.size) {
            val next = sorted[i]
            if (next.first <= cur.last + 1) {
                cur = cur.first..maxOf(cur.last, next.last)
            } else {
                merged += cur
                cur = next
            }
        }
        merged += cur
        return merged
    }

    /**
     * Fast, staged background fallback search for unexpected 0xFCB2 / 0x12 MACs:
     * 1. First all secondary secrets (0..60 + ±30 days) — takes only ~30 ms!
     * 2. Then primary secrets with ±60 steps (~150 ms).
     * 3. Only as a final fallback, primary secrets with ±240 steps.
     */
    private fun scheduleWideMatchSearch(macUpper: String, rssi: Int, isDult: Boolean) {
        val records = parsedRecords
        if (records.isEmpty()) return

        // In crowded rooms with dozens of nearby iPhones/AirTags, don't waste CPU wide-searching
        // strangers once all expected targets already have a fresh Find My match.
        val nowElapsed = SystemClock.elapsedRealtime()
        val anyUnmatchedTarget = records.any { rec ->
            val t = trackers[rec.kind]
            t == null || t.lastFindMyElapsedMs == 0L || (nowElapsed - t.lastFindMyElapsedMs) >= LOST_AFTER_MS
        }
        if (!anyUnmatchedTarget) return

        // Ignore weak distant strangers when crowded; prioritize strong/nearby beacons & 0xFCB2.
        if (!isDult && rssi < -84) return
        if (wideCheckedMacs.size >= 24 && !(isDult && rssi >= -72)) return
        if (wideCheckedMacs.putIfAbsent(macUpper, true) != null) return

        scope?.launch(FindMyBeaconMatcher.wideSearchDispatcher) {
            try {
                val now = System.currentTimeMillis()
                val sharedPairing = records.firstNotNullOfOrNull { it.pairingDateEpochMs }
                var found: DerivedTarget? = null

                // Search not-yet-matched targets (e.g., left/right bud) first!
                val nowEl = SystemClock.elapsedRealtime()
                val prioritized = records.sortedBy { rec ->
                    val t = trackers[rec.kind]
                    val hasFreshFindMy = t != null && t.lastFindMyElapsedMs > 0L && (nowEl - t.lastFindMyElapsedMs) < LOST_AFTER_MS
                    if (hasFreshFindMy) 1 else 0
                }

                // Stage 1: Secondary secrets of all records first (extremely fast, ~30 ms!)
                secLoop@ for (rec in prioritized) {
                    if (!isActive) return@launch
                    val sCenters = candidateSecondaryDays(rec, sharedPairing, now)
                    val maxDay = sCenters.maxOrNull() ?: 0
                    for ((label, secSecret) in rec.secondarySecrets) {
                        if (!isActive) return@launch
                        val mat = BeaconKeyMaterial(rec.privateKey, secSecret, secSecret)
                        val rawRanges = mutableListOf<IntRange>(0..maxOf(maxDay + 14, 60))
                        for (d in sCenters) {
                            rawRanges += (d - WIDE_SECONDARY_HALF_WINDOW).coerceAtLeast(0)..(d + WIDE_SECONDARY_HALF_WINDOW)
                        }
                        val ranges = mergeRanges(rawRanges)
                        val ref = sCenters.firstOrNull() ?: 0
                        for (range in ranges) {
                            if (!isActive) return@launch
                            val keys = runCatching {
                                BeaconRatchet.deriveRange(mat, range.first, range.last)
                            }.getOrDefault(emptyList())
                            for (dk in keys) {
                                val mac = BeaconRatchet.formatBleMac(BeaconRatchet.expectedBleMac(dk.advKey))
                                if (mac == macUpper) {
                                    found = DerivedTarget(rec.kind, mac, dk.advKey, "$label(wide)", dk.index, dk.index - ref)
                                    saveLearnedStep(rec.kind, dk.index, isSecondary = true)
                                    for (k2 in keys) {
                                        if (abs(k2.index - dk.index) <= 5) {
                                            val m2 = BeaconRatchet.formatBleMac(BeaconRatchet.expectedBleMac(k2.advKey))
                                            val d2 = DerivedTarget(rec.kind, m2, k2.advKey, "$label(wide)", k2.index, k2.index - ref)
                                            macLookup.computeIfAbsent(m2) { mutableListOf() }.add(d2)
                                            advKeyLookup[k2.advKey.toHexLower()] = d2
                                        }
                                    }
                                    break@secLoop
                                }
                            }
                        }
                    }
                }

                // Stages 2 & 3: Primary secrets staged (±60 fast, then ±240 deep)
                if (found == null) {
                    tierLoop@ for (halfWin in intArrayOf(WIDE_PRIMARY_FAST_HALF_WINDOW, WIDE_PRIMARY_HALF_WINDOW)) {
                        for (rec in prioritized) {
                            if (!isActive) return@launch
                            val pCenters = candidatePrimarySteps(rec, sharedPairing, now)
                            for ((label, secret) in rec.primarySecrets) {
                                if (!isActive) return@launch
                                val mat = BeaconKeyMaterial(rec.privateKey, secret)
                                val ranges = mergeRanges(
                                    pCenters.map { c ->
                                        (c - halfWin).coerceAtLeast(0)..(c + halfWin)
                                    }
                                )
                                val ref = pCenters.firstOrNull() ?: 0
                                for (range in ranges) {
                                    if (!isActive) return@launch
                                    val keys = runCatching {
                                        BeaconRatchet.deriveRange(mat, range.first, range.last)
                                    }.getOrDefault(emptyList())
                                    for (dk in keys) {
                                        val mac = BeaconRatchet.formatBleMac(BeaconRatchet.expectedBleMac(dk.advKey))
                                        if (mac == macUpper) {
                                            found = DerivedTarget(rec.kind, mac, dk.advKey, "$label(wide)", dk.index, dk.index - ref)
                                            saveLearnedStep(rec.kind, dk.index, isSecondary = false)
                                            for (k2 in keys) {
                                                if (abs(k2.index - dk.index) <= 8) {
                                                    val m2 = BeaconRatchet.formatBleMac(BeaconRatchet.expectedBleMac(k2.advKey))
                                                    val d2 = DerivedTarget(rec.kind, m2, k2.advKey, "$label(wide)", k2.index, k2.index - ref)
                                                    macLookup.computeIfAbsent(m2) { mutableListOf() }.add(d2)
                                                    advKeyLookup[k2.advKey.toHexLower()] = d2
                                                }
                                            }
                                            break@tierLoop
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                if (found != null) {
                    unmatchedDultMacs.remove(macUpper)
                    // Invalidate cache so on next open the match is available immediately in 0 ms
                    cachedDerived = null
                    Log.i(TAG, "Wide match found: ${found.kind} mac=$macUpper (${found.ratchetLabel} step=${found.step} Δ${found.delta})")
                    recordSample(
                        kind = found.kind,
                        rssi = rssi,
                        source = if (isDult) NearbySignalSource.FINDMY_DULT else NearbySignalSource.FINDMY_0X12_SHORT,
                        mac = macUpper,
                        ratchetInfo = "${found.ratchetLabel} step=${found.step} (Δ${found.delta})",
                        isFindMy = true
                    )
                } else if (isDult) {
                    Log.w(TAG, "Wide match NOT found for 0xFCB2 mac=$macUpper rssi=$rssi")
                }
            } catch (e: CancellationException) {
                wideCheckedMacs.remove(macUpper)
                throw e
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun startBleScan(adapter: BluetoothAdapter?) {
        if (!started || scanning || !hasScanPermission()) return
        lastScanStartElapsedMs = SystemClock.elapsedRealtime()
        nextScanRetryMs = lastScanStartElapsedMs + SCAN_RESTART_COOLDOWN_MS
        val callback = newScanCallback()
        scanCallback = callback
        try {
            val scanner = adapter?.bluetoothLeScanner ?: error("Bluetooth LE scanner unavailable")
            FindMyScan.attach(scanner, callback)
            scanning = true
            _state.value = _state.value.copy(isScanning = true, errorMessage = null)
        } catch (e: Exception) {
            scanCallback = null
            scanning = false
            Log.w(TAG, "Nearby scan unavailable: ${e.message}")
            _state.value = _state.value.copy(isScanning = false, errorMessage = e.message)
        }
    }

    private fun stopBleScans() {
        scanning = false
        scanCallback?.let { FindMyScan.detach(it) }
        scanCallback = null
    }

    private fun startTicker(parentScope: CoroutineScope) {
        parentScope.launch {
            while (isActive) {
                delay(350L)
                publishSnapshot()
                if (started && !scanning && SystemClock.elapsedRealtime() >= nextScanRetryMs) {
                    startBleScan(bluetoothManager?.adapter)
                }
            }
        }
    }

    private fun startKeyRefreshLoop(parentScope: CoroutineScope) {
        parentScope.launch {
            while (isActive) {
                delay(KEY_REFRESH_INTERVAL_MS)
                val recs = parsedRecords
                if (recs.isNotEmpty()) {
                    withContext(Dispatchers.Default) {
                        rebuildMacLookup(recs, System.currentTimeMillis())
                    }
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun startConnectedRssiFallback(parentScope: CoroutineScope) {
        rssiPollJob?.cancel()
        rssiPollJob = parentScope.launch {
            var lastCaseAcceptListWarmAttemptMs = 0L
            while (isActive) {
                delay(CONNECTED_RSSI_POLL_MS)
                if (!hasConnectPermission()) continue
                val nowElapsed = SystemClock.elapsedRealtime()

                // 1) Charging Case hardware Filter Accept List / warm GATT RSSI path:
                //    In crowded BLE environments (or once CaseSoundPlayer holds the warm Owner GATT
                //    link and the Case reduces its advertisements), poll live baseband HCI_Read_RSSI
                //    directly on the connected Case GATT link — 100% immune to BLE scan congestion!
                val caseTracker = trackers[NearbyTargetKind.CASE]
                val caseFindMyElapsed = if (caseTracker == null || caseTracker.lastFindMyElapsedMs == 0L) {
                    nowElapsed - lastScanStartElapsedMs
                } else {
                    nowElapsed - caseTracker.lastFindMyElapsedMs
                }
                if (caseFindMyElapsed >= 1_500L) {
                    val casePlayer = CaseSoundPlayer.getInstance(appContext)
                    if (casePlayer.isCaseGattConnected()) {
                        casePlayer.pollConnectedCaseRssi()
                    } else if (caseFindMyElapsed >= 2_500L &&
                        nowElapsed - lastCaseAcceptListWarmAttemptMs >= 8_000L &&
                        _state.value.hasBeaconKeys
                    ) {
                        lastCaseAcceptListWarmAttemptMs = nowElapsed
                        casePlayer.warmUp()
                    }
                }

                // 2) Connected Buds RSSI fallback (Left/Right AirPods)
                val device = activeAppleDevice()
                if (device == null || device.connectionState.value != ConnectionState.CONNECTED) {
                    closeRssiGatt()
                    continue
                }

                // Only connect on a verified BLE RPA — never on the BR/EDR MAC,
                // because a stalled LE_Create_Connection attempt otherwise blocks the BLE scanner radio!
                val targetAddress = lastVerifiedBudRpa
                if (targetAddress == null) {
                    closeRssiGatt()
                    continue
                }

                val fallbackWaitMs = if (_state.value.hasBeaconKeys) {
                    GATT_FALLBACK_AFTER_MS
                } else {
                    GATT_FALLBACK_NO_KEYS_MS
                }
                val budsNeedFallback = listOf(NearbyTargetKind.LEFT_BUD, NearbyTargetKind.RIGHT_BUD)
                    .any { kind ->
                        val tracker = trackers[kind]!!
                        val elapsed = if (tracker.lastPacketElapsedMs == 0L) {
                            nowElapsed - lastScanStartElapsedMs
                        } else {
                            nowElapsed - tracker.lastPacketElapsedMs
                        }
                        elapsed > fallbackWaitMs ||
                            tracker.lastSource == NearbySignalSource.CONNECTED_RSSI
                    }

                if (!budsNeedFallback) continue

                val adapter = bluetoothManager?.adapter ?: continue
                val btDev = runCatching { adapter.getRemoteDevice(targetAddress) }.getOrNull() ?: continue

                if (rssiGatt != null && !rssiGattConnected &&
                    (nowElapsed - lastGattConnectAttemptMs) > GATT_CONNECT_TIMEOUT_MS
                ) {
                    closeRssiGatt()
                }

                if (rssiGatt == null || rssiGattMac != targetAddress) {
                    if ((nowElapsed - lastGattCloseMs) < GATT_RECONNECT_COOLDOWN_MS) continue
                    closeRssiGatt()
                    rssiGattMac = targetAddress
                    lastGattConnectAttemptMs = nowElapsed
                    runCatching {
                        @Suppress("DEPRECATION")
                        rssiGatt = btDev.connectGatt(appContext, false, rssiGattCallback, BluetoothDevice.TRANSPORT_LE)
                    }
                } else if (rssiGattConnected) {
                    runCatching { rssiGatt?.readRemoteRssi() }
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun closeRssiGatt() {
        rssiGattConnected = false
        rssiGattMac = null
        lastGattCloseMs = SystemClock.elapsedRealtime()
        runCatching { rssiGatt?.disconnect() }
        runCatching { rssiGatt?.close() }
        rssiGatt = null
    }

    private val rssiGattCallback = object : BluetoothGattCallback() {
        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS && newState == BluetoothProfile.STATE_CONNECTED) {
                rssiGattConnected = true
                runCatching { gatt.readRemoteRssi() }
            } else {
                // Always tear down failed/disconnected GATT so startConnectedRssiFallback reconnects cleanly.
                if (gatt === rssiGatt) {
                    closeRssiGatt()
                } else {
                    rssiGattConnected = false
                    runCatching { gatt.close() }
                }
            }
        }

        override fun onReadRemoteRssi(gatt: BluetoothGatt, rssi: Int, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS || rssi == 127) return
            val device = activeAppleDevice() ?: return
            val nowElapsed = SystemClock.elapsedRealtime()
            val mac = gatt.device?.address ?: device.macAddress.value

            val outBuds = activeOutOfCaseBuds(device)
            val targets = if (outBuds.isNotEmpty()) {
                outBuds
            } else {
                val primary = if (device.state.value.primaryComponent == DeviceComponent.RIGHT) {
                    NearbyTargetKind.RIGHT_BUD
                } else {
                    NearbyTargetKind.LEFT_BUD
                }
                listOf(primary)
            }

            for (kind in targets) {
                val tracker = trackers[kind] ?: continue
                val findMyFresh = tracker.lastFindMyElapsedMs > 0L &&
                    (nowElapsed - tracker.lastFindMyElapsedMs) < FALLBACK_GRACE_MS
                if (!findMyFresh) {
                    recordSample(
                        kind = kind,
                        rssi = rssi,
                        source = NearbySignalSource.CONNECTED_RSSI,
                        mac = mac,
                        ratchetInfo = "GATT Connected",
                        isFindMy = false
                    )
                }
            }
        }
    }

    private var scanCallback: ScanCallback? = null

    private fun newScanCallback() = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            if (started && scanCallback === this) handleScanResult(result)
        }

        override fun onScanFailed(errorCode: Int) {
            if (!started || scanCallback !== this) return
            scanCallback = null
            scanning = false
            nextScanRetryMs = SystemClock.elapsedRealtime() + SCAN_RESTART_COOLDOWN_MS
            Log.w(TAG, "Nearby scan failed: $errorCode")
            _state.value = _state.value.copy(isScanning = false, errorMessage = "BLE scan failed ($errorCode)")
        }
    }

    private val bleManagerCaseListener =
        me.kavishdevar.librepods.core.bluetooth.ble.BLEManager.CaseAdvListener { macUpper, rssi, _ ->
            if (!started) return@CaseAdvListener
            if (rssi == 127 || rssi < -115 || rssi > 20) return@CaseAdvListener
            recordSample(
                kind = NearbyTargetKind.CASE,
                rssi = rssi,
                source = NearbySignalSource.CONTINUITY_0X07_CASE,
                mac = macUpper,
                ratchetInfo = "BLEManager CaseAdv",
                isFindMy = false
            )
        }

    private fun handleScanResult(result: ScanResult) {
        val rssi = result.rssi
        if (rssi == 127 || rssi < -115 || rssi > 20) return

        val record = result.scanRecord ?: return
        val mfg = record.getManufacturerSpecificData(APPLE_COMPANY_ID)
        val dult = record.getServiceData(DULT_PARCEL)
        val hasDultUuid = record.serviceUuids?.contains(DULT_PARCEL) == true

        val macUpper = result.device?.address?.uppercase() ?: return
        val macBytes = parseMacBytes(macUpper) ?: return
        result.device?.let { dev ->
            if (seenDevicesByMac.size >= 256 && !seenDevicesByMac.containsKey(macUpper)) {
                val protected = trackers.values.mapNotNull { synchronized(it) { it.lastMac } }.toSet()
                seenDevicesByMac.keys.firstOrNull { it !in protected }?.let {
                    seenDevicesByMac.remove(it)
                    seenFmnaStateByMac.remove(it)
                }
            }
            seenDevicesByMac[macUpper] = dev
        }
        FindMyBeaconMatcher.isDultNearOwner(dult)?.let { nearOwner ->
            seenFmnaStateByMac[macUpper] = if (nearOwner) "NEAR_OWNER" else "SEPARATED"
        }
        if (!firstPacketLogged && (mfg != null || dult != null || hasDultUuid)) {
            firstPacketLogged = true
            Log.i(
                TAG,
                "First BLE packet after ${SystemClock.elapsedRealtime() - lastScanStartElapsedMs} ms " +
                    "(mac=$macUpper rssi=$rssi mfg=${mfg?.size ?: 0}B dult=${dult?.size ?: 0}B keysReady=$keysReady)"
            )
        }
        val knownMacHits = macLookup[macUpper]
        if (mfg == null && dult == null && !hasDultUuid && knownMacHits.isNullOrEmpty()) return

        var matchedFindMy = false

        // 1. Apple Manufacturer Data (0x004C): Find My 0x12 (short & long) + Continuity 0x07
        if (mfg != null && mfg.isNotEmpty()) {
            matchedFindMy = parseAppleManufacturerData(macUpper, macBytes, mfg, rssi)
        }

        // 2. Near-Owner DULT (0xFCB2) or any Apple packet on a known Find My ratchet MAC
        if (!matchedFindMy) {
            if (!knownMacHits.isNullOrEmpty()) {
                val best = knownMacHits.minBy { abs(it.delta) }
                matchedFindMy = true
                unmatchedDultMacs.remove(macUpper)
                saveLearnedStep(best.kind, best.step, isSecondary = !best.ratchetLabel.startsWith("primary"))
                recordSample(
                    kind = best.kind,
                    rssi = rssi,
                    source = if (dult != null || hasDultUuid) NearbySignalSource.FINDMY_DULT else NearbySignalSource.FINDMY_0X12_SHORT,
                    mac = macUpper,
                    ratchetInfo = "${best.ratchetLabel} step=${best.step} (Δ${best.delta})",
                    isFindMy = true
                )
            } else if (dult != null || hasDultUuid) {
                unmatchedDultMacs[macUpper] = rssi to SystemClock.elapsedRealtime()
                if (!keysReady) {
                    // Keys are still being derived -> buffer packet and match immediately after derivation!
                    pendingEarlyPackets[macUpper] = Triple(rssi, true, SystemClock.elapsedRealtime())
                } else {
                    // Live 0xFCB2 device nearby, but not yet in macLookup -> start wide fallback search!
                    scheduleWideMatchSearch(macUpper, rssi, isDult = true)
                }
            }
        }

        // 3. IRK RPA fallback for other Apple Continuity packets from the buds
        if (!matchedFindMy && mfg != null) {
            handleGenericIrkFallback(macUpper, rssi)
        }
    }

    private fun parseAppleManufacturerData(
        macUpper: String,
        macBytes: ByteArray,
        mfg: ByteArray,
        rssi: Int
    ): Boolean {
        var matchedFindMy = false
        var offset = 0

        while (offset + 2 <= mfg.size) {
            val type = mfg[offset].toInt() and 0xFF
            val rawLen = mfg[offset + 1].toInt() and 0xFF
            val len = if (type == SUBTYPE_PROXIMITY_PAIRING) rawLen and 0x1F else rawLen
            val payloadStart = offset + 2
            val payloadEnd = payloadStart + len
            if (len <= 0 || payloadEnd > mfg.size) break

            when (type) {
                SUBTYPE_OFFLINE_FINDING -> {
                    val payload = mfg.copyOfRange(payloadStart, payloadEnd)
                    if (len == OFFLINE_FINDING_LONG_LEN) {
                        val advKey = reconstructAdvKey(macBytes, payload)
                        val exact = advKeyLookup[advKey.toHexLower()]
                        val fallbackMac = if (exact == null) {
                            macLookup[macUpper]?.minByOrNull { abs(it.delta) }
                        } else null
                        val hit = exact ?: fallbackMac
                        if (hit != null) {
                            matchedFindMy = true
                            if (hit.ratchetLabel.startsWith("primary")) {
                                saveLearnedStep(hit.kind, hit.step)
                            }
                            if (hit.kind == NearbyTargetKind.CASE) {
                                me.kavishdevar.librepods.utils.OwnerConfigStore.markRandomMacVerified(macUpper)
                                (appContext as? me.kavishdevar.librepods.LibrePodsApplication)
                                    ?.ownerKeepAliveManager
                                    ?.onCaseFindMyObserved(
                                        macUpper = macUpper,
                                        device = null,
                                        matchedStep = hit.step,
                                        isSeparated = true,
                                        findMyStatusByte = payload.firstOrNull()?.toInt()?.and(0xFF),
                                        rssi = rssi
                                    )
                            }
                            recordSample(
                                kind = hit.kind,
                                rssi = rssi,
                                source = NearbySignalSource.FINDMY_0X12_LONG,
                                mac = macUpper,
                                ratchetInfo = "${hit.ratchetLabel} step=${hit.step} (Δ${hit.delta})",
                                isFindMy = true
                            )
                        } else if (!keysReady) {
                            pendingEarlyPackets[macUpper] = Triple(rssi, false, SystemClock.elapsedRealtime())
                        } else {
                            scheduleWideMatchSearch(macUpper, rssi, isDult = false)
                        }
                    } else if (len >= OFFLINE_FINDING_SHORT_MIN_LEN) {
                        val hit = macLookup[macUpper]?.minByOrNull { abs(it.delta) }
                        if (hit != null) {
                            matchedFindMy = true
                            if (hit.ratchetLabel.startsWith("primary")) {
                                saveLearnedStep(hit.kind, hit.step)
                            }
                            if (hit.kind == NearbyTargetKind.CASE) {
                                me.kavishdevar.librepods.utils.OwnerConfigStore.markRandomMacVerified(macUpper)
                                (appContext as? me.kavishdevar.librepods.LibrePodsApplication)
                                    ?.ownerKeepAliveManager
                                    ?.onCaseFindMyObserved(
                                        macUpper = macUpper,
                                        device = null,
                                        matchedStep = hit.step,
                                        isSeparated = false,
                                        findMyStatusByte = mfg[payloadStart].toInt() and 0xFF,
                                        rssi = rssi
                                    )
                            }
                            recordSample(
                                kind = hit.kind,
                                rssi = rssi,
                                source = NearbySignalSource.FINDMY_0X12_SHORT,
                                mac = macUpper,
                                ratchetInfo = "${hit.ratchetLabel} step=${hit.step} (Δ${hit.delta})",
                                isFindMy = true
                            )
                        } else if (!keysReady) {
                            pendingEarlyPackets[macUpper] = Triple(rssi, false, SystemClock.elapsedRealtime())
                        } else {
                            scheduleWideMatchSearch(macUpper, rssi, isDult = false)
                        }
                    }
                }

                SUBTYPE_PROXIMITY_PAIRING -> {
                    handleContinuity0x07(macUpper, mfg, offset, payloadStart, len, rssi)
                }
            }

            offset = payloadEnd
        }
        return matchedFindMy
    }

    private fun handleContinuity0x07(
        macUpper: String,
        mfg: ByteArray,
        tlvStart: Int,
        payloadStart: Int,
        len: Int,
        rssi: Int
    ) {
        val device = activeAppleDevice() ?: return
        val nowElapsed = SystemClock.elapsedRealtime()
        val magicKeys = device.state.value.magicKeys

        // 1) Encrypted Case advertisement (0x07, subtype 0x06, >= 17 bytes)
        if (len >= 17 && mfg[payloadStart] == 0x06.toByte()) {
            val encKey = resolveEncKey(device) ?: return
            val encrypted = mfg.copyOfRange(payloadStart + 1, payloadStart + 17)
            val pt = FindMyBeaconMatcher.decryptBlock(encrypted, encKey)
            if (pt != null && decryptsAsValidCasePacket(encrypted, encKey)) {
                (appContext as? me.kavishdevar.librepods.LibrePodsApplication)
                    ?.ownerKeepAliveManager
                    ?.onCaseAdvDecrypted(pt, macUpper)
                // Every ENC_KEY-verified 0x07 0x06 packet originates physically from the charging case:
                // always accept immediately as Case RSSI (never discard behind FALLBACK_GRACE_MS).
                recordSample(
                    kind = NearbyTargetKind.CASE,
                    rssi = rssi,
                    source = NearbySignalSource.CONTINUITY_0X07_CASE,
                    mac = macUpper,
                    ratchetInfo = "ENC_KEY verified",
                    isFindMy = false
                )
            }
            return
        }

        val tlvEnd = payloadStart + len

        // 2) Proximity pairing advertisement from the buds via IRK RPA check
        if (!isVerifiedDeviceRpa(macUpper, device)) {
            // Non-iCloud / No-IRK fallback: when neither Find My keys nor a local IRK are available,
            // match unencrypted Continuity 0x07 proximity packets using the 2-byte model ID
            // of the paired AppleDevice (allows RSSI finding completely without iCloud & Magic Keys).
            val hasIrk = magicKeys[MagicKeyType.IRK] != null
            if (!_state.value.hasBeaconKeys &&
                !hasIrk &&
                len >= 25 &&
                tlvEnd <= mfg.size &&
                (mfg[payloadStart].toInt() and 0xFF) == 0x01
            ) {
                val advModelId = ((mfg[tlvStart + 3].toInt() and 0xFF) shl 8) or
                    (mfg[tlvStart + 4].toInt() and 0xFF)
                val pairedModel = device.metadata.value.model
                if (proximityModelMatches(advModelId, pairedModel)) {
                    val statusByte = mfg[tlvStart + 5].toInt() and 0xFF
                    val lidByte = mfg[tlvStart + 8].toInt() and 0xFF
                    val primaryLeft = ((statusByte shr 5) and 0x01) == 1
                    val thisInCase = ((statusByte shr 6) and 0x01) == 1
                    val lidBitOpen = ((lidByte shr 3) and 0x01) == 0
                    val detectedPrimary = if (primaryLeft) NearbyTargetKind.LEFT_BUD else NearbyTargetKind.RIGHT_BUD
                    val modelTag = "Model 0x%04X (no iCloud)".format(advModelId)

                    assignBudFallbackRssi(
                        device = device,
                        rssi = rssi,
                        macUpper = macUpper,
                        source = NearbySignalSource.CONTINUITY_0X07_MODEL,
                        preferredPrimary = detectedPrimary,
                        customRoleNote = modelTag
                    )
                    if (lidBitOpen && thisInCase) {
                        val caseTracker = trackers[NearbyTargetKind.CASE]
                        val caseFresh = caseTracker != null &&
                            caseTracker.lastPacketElapsedMs > 0L &&
                            caseTracker.lastSource != NearbySignalSource.CONTINUITY_0X07_MODEL &&
                            (nowElapsed - caseTracker.lastPacketElapsedMs) < FALLBACK_GRACE_MS
                        if (!caseFresh) {
                            recordSample(
                                kind = NearbyTargetKind.CASE,
                                rssi = rssi,
                                source = NearbySignalSource.CONTINUITY_0X07_MODEL,
                                mac = macUpper,
                                ratchetInfo = "$modelTag (Open Case)",
                                isFindMy = false
                            )
                        }
                    }
                }
            }
            return
        }
        lastVerifiedBudRpa = macUpper

        var detectedPrimary: NearbyTargetKind? = null
        var openCaseFromProximity = false
        if (len >= 25 && tlvEnd <= mfg.size) {
            val statusByte = mfg[tlvStart + 5].toInt() and 0xFF
            val lidByte = mfg[tlvStart + 8].toInt() and 0xFF
            val primaryLeft = ((statusByte shr 5) and 0x01) == 1
            val thisInCase = ((statusByte shr 6) and 0x01) == 1
            val lidBitOpen = ((lidByte shr 3) and 0x01) == 0
            val xorFactor = primaryLeft xor thisInCase
            val isLeftInEar = if (xorFactor) (statusByte and 0x08) != 0 else (statusByte and 0x02) != 0
            val isRightInEar = if (xorFactor) (statusByte and 0x02) != 0 else (statusByte and 0x08) != 0
            detectedPrimary = if (primaryLeft) NearbyTargetKind.LEFT_BUD else NearbyTargetKind.RIGHT_BUD
            openCaseFromProximity = lidBitOpen && (thisInCase || !isLeftInEar || !isRightInEar)

            val encKey = resolveEncKey(device)
            if (encKey != null) {
                val pt = decryptBlock(mfg.copyOfRange(tlvEnd - 16, tlvEnd), encKey)
                if (pt != null && pt.size == 16) {
                    val leftIdx = if (!primaryLeft) 2 else 1
                    val rightIdx = if (!primaryLeft) 1 else 2
                    val leftRaw = pt[leftIdx].toInt() and 0xFF
                    val rightRaw = pt[rightIdx].toInt() and 0xFF
                    val leftCharging = leftRaw != 0xFF && (leftRaw and 0x80) != 0
                    val rightCharging = rightRaw != 0xFF && (rightRaw and 0x80) != 0
                    continuityLeftOut = leftRaw != 0xFF && (isLeftInEar || !leftCharging)
                    continuityRightOut = rightRaw != 0xFF && (isRightInEar || !rightCharging)
                    continuityStatusAtElapsedMs = nowElapsed
                }
            }
        }

        assignBudFallbackRssi(
            device = device,
            rssi = rssi,
            macUpper = macUpper,
            source = NearbySignalSource.CONTINUITY_0X07_BUDS,
            preferredPrimary = detectedPrimary
        )

        // In non-iCloud mode: when the case lid is open and no fresh 0x07 0x06 Case beacon
        // is present, the IRK-verified 0x07 packet from buds in the case directly provides Case RSSI.
        if (!_state.value.hasBeaconKeys && openCaseFromProximity) {
            val caseTracker = trackers[NearbyTargetKind.CASE]
            val hasFresherCase = caseTracker != null &&
                caseTracker.lastPacketElapsedMs > 0L &&
                (caseTracker.lastSource == NearbySignalSource.CONTINUITY_0X07_CASE &&
                    caseTracker.lastRatchetInfo != "IRK 0x07 (Open Case)") &&
                (nowElapsed - caseTracker.lastPacketElapsedMs) < FALLBACK_GRACE_MS
            if (!hasFresherCase) {
                recordSample(
                    kind = NearbyTargetKind.CASE,
                    rssi = rssi,
                    source = NearbySignalSource.CONTINUITY_0X07_CASE,
                    mac = macUpper,
                    ratchetInfo = "IRK 0x07 (Open Case)",
                    isFindMy = false
                )
            }
        }
    }

    private fun handleGenericIrkFallback(macUpper: String, rssi: Int) {
        val device = activeAppleDevice() ?: return
        if (!isVerifiedDeviceRpa(macUpper, device)) return
        lastVerifiedBudRpa = macUpper
        assignBudFallbackRssi(
            device = device,
            rssi = rssi,
            macUpper = macUpper,
            source = NearbySignalSource.CONTINUITY_RPA,
            preferredPrimary = null
        )
    }

    private fun assignBudFallbackRssi(
        device: AppleDevice,
        rssi: Int,
        macUpper: String,
        source: NearbySignalSource,
        preferredPrimary: NearbyTargetKind?,
        customRoleNote: String? = null
    ) {
        val nowElapsed = SystemClock.elapsedRealtime()
        val primary = preferredPrimary ?: if (device.state.value.primaryComponent == DeviceComponent.RIGHT) {
            NearbyTargetKind.RIGHT_BUD
        } else {
            NearbyTargetKind.LEFT_BUD
        }
        val outBuds = activeOutOfCaseBuds(device)
        val targets = if (outBuds.isNotEmpty()) outBuds else listOf(primary)

        for (kind in targets) {
            val tracker = trackers[kind] ?: continue
            val findMyFresh = tracker.lastFindMyElapsedMs > 0L &&
                (nowElapsed - tracker.lastFindMyElapsedMs) < FALLBACK_GRACE_MS
            if (!findMyFresh) {
                val roleNote = customRoleNote ?: if (kind == primary) "IRK RPA (Primary)" else "IRK RPA (Active)"
                recordSample(
                    kind = kind,
                    rssi = rssi,
                    source = source,
                    mac = macUpper,
                    ratchetInfo = roleNote,
                    isFindMy = false
                )
            }
        }
    }

    private fun resolveEncKey(device: AppleDevice): ByteArray? {
        device.state.value.magicKeys[MagicKeyType.ENC_KEY]
            ?.takeIf { it.size == 16 }
            ?.let { return it }
        val hex = appContext.getSharedPreferences(OWNER_KEEP_ALIVE_PREFS, Context.MODE_PRIVATE)
            .getString(KEY_ENC_KEY_HEX, null)
            ?.takeIf { it.length == 32 }
            ?: return null
        return runCatching {
            ByteArray(16) { i -> hex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
        }.getOrNull()
    }

    private fun proximityModelMatches(
        advModelId: Int,
        pairedModel: me.kavishdevar.librepods.core.devices.AirPodsModel
    ): Boolean {
        if (advModelId == 0) return false
        val mapped = when (advModelId) {
            0x0220 -> me.kavishdevar.librepods.core.devices.AirPodsModel.AIRPODS_1
            0x0F20 -> me.kavishdevar.librepods.core.devices.AirPodsModel.AIRPODS_2
            0x1320 -> me.kavishdevar.librepods.core.devices.AirPodsModel.AIRPODS_3
            0x1920 -> me.kavishdevar.librepods.core.devices.AirPodsModel.AIRPODS_4
            0x1B20 -> me.kavishdevar.librepods.core.devices.AirPodsModel.AIRPODS_4_ANC
            0x0E20 -> me.kavishdevar.librepods.core.devices.AirPodsModel.AIRPODS_PRO_1
            0x1420 -> me.kavishdevar.librepods.core.devices.AirPodsModel.AIRPODS_PRO_2_LIGHTNING
            0x2420 -> me.kavishdevar.librepods.core.devices.AirPodsModel.AIRPODS_PRO_2_USBC
            0x2720 -> me.kavishdevar.librepods.core.devices.AirPodsModel.AIRPODS_PRO_3
            0x0A20 -> me.kavishdevar.librepods.core.devices.AirPodsModel.AIRPODS_MAX_LIGHTNING
            0x1F20 -> me.kavishdevar.librepods.core.devices.AirPodsModel.AIRPODS_MAX_USBC
            else -> me.kavishdevar.librepods.core.devices.AirPodsModel.fromProximityModelId(advModelId)
        }
        return if (pairedModel != me.kavishdevar.librepods.core.devices.AirPodsModel.UNKNOWN) {
            mapped == pairedModel
        } else {
            mapped != me.kavishdevar.librepods.core.devices.AirPodsModel.UNKNOWN
        }
    }

    private fun isVerifiedDeviceRpa(macUpper: String, device: AppleDevice): Boolean {
        if (macUpper.equals(device.macAddress.value, ignoreCase = true)) return true
        rpaVerificationCache[macUpper]?.let { return it }
        val irk = device.state.value.magicKeys[MagicKeyType.IRK] ?: return false
        val verified = runCatching { verifyRPA(macUpper, irk) }.getOrDefault(false)
        if (rpaVerificationCache.size > 256) rpaVerificationCache.clear()
        rpaVerificationCache[macUpper] = verified
        return verified
    }

    @SuppressLint("GetInstance")
    private fun decryptBlock(encrypted: ByteArray, encKey: ByteArray): ByteArray? =
        runCatching {
            val cipher = Cipher.getInstance("AES/ECB/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(encKey, "AES"))
            cipher.doFinal(encrypted)
        }.getOrNull()

    private fun decryptsAsValidCasePacket(encrypted: ByteArray, encKey: ByteArray): Boolean {
        val pt = decryptBlock(encrypted, encKey) ?: return false
        return pt.size == 16 &&
            pt[1] == 0x20.toByte() &&
            pt[15] == 0x00.toByte() &&
            (3..5).all { idx ->
                val b = pt[idx].toInt() and 0xFF
                b == 0xFF || (b and 0x7F) <= 100
            }
    }

    private fun recordSample(
        kind: NearbyTargetKind,
        rssi: Int,
        source: NearbySignalSource,
        mac: String,
        ratchetInfo: String?,
        isFindMy: Boolean
    ) {
        val nowElapsed = SystemClock.elapsedRealtime()
        val tracker = trackers[kind] ?: return
        val firstHitForSource: Boolean
        var shouldPublish = true
        synchronized(tracker) {
            // A model-only match or bud RSSI is never a case connection target.
            if (source == NearbySignalSource.CONTINUITY_0X07_MODEL &&
                tracker.lastSource != source && nowElapsed - tracker.lastPacketElapsedMs in 0L..LOST_AFTER_MS &&
                tracker.everSeen) return
            firstHitForSource = tracker.lastSource != source || tracker.lastMac != mac
            val sinceLastMs = if (tracker.lastPacketElapsedMs > 0L) nowElapsed - tracker.lastPacketElapsedMs else Long.MAX_VALUE
            val isDuplicateDualPath = sinceLastMs in 0L until DUPLICATE_SAMPLE_WINDOW_MS &&
                tracker.lastMac == mac &&
                tracker.lastRawRssi == rssi
            if (isDuplicateDualPath) {
                tracker.lastPacketElapsedMs = nowElapsed
                if (isFindMy) tracker.lastFindMyElapsedMs = nowElapsed
                shouldPublish = false
            } else {
                if (tracker.lastPacketElapsedMs > 0L && sinceLastMs > LOST_AFTER_MS) {
                    tracker.smoothedRssi = null
                }

                // Direct, responsive EMA without median dead time -> reacts immediately to every packet.
                val prev = tracker.smoothedRssi
                tracker.smoothedRssi = if (prev == null) {
                    rssi.toFloat()
                } else {
                    val delta = abs(rssi - prev)
                    val alpha = if (delta >= FAST_JUMP_THRESHOLD_DBM) EMA_ALPHA_FAST else EMA_ALPHA_STEADY
                    alpha * rssi + (1f - alpha) * prev
                }

                tracker.lastRawRssi = rssi
                tracker.lastPacketElapsedMs = nowElapsed
                if (isFindMy) tracker.lastFindMyElapsedMs = nowElapsed
                tracker.lastSource = source
                tracker.lastMac = mac
                tracker.lastRatchetInfo = ratchetInfo
                tracker.packetCount++
                tracker.everSeen = true
            }
        }

        if (!shouldPublish) return

        if (firstHitForSource) {
            Log.i(TAG, "Match $kind via ${source.label} mac=$mac rssi=$rssi ($ratchetInfo)")
        }
        if (isFindMy || source == NearbySignalSource.CONTINUITY_0X07_CASE || source == NearbySignalSource.CONTINUITY_0X07_BUDS) {
            (appContext as? me.kavishdevar.librepods.LibrePodsApplication)
                ?.leftBehindMonitor
                ?.onBleTargetSeen(kind, source.label)
        }
        publishSnapshot()
    }

    private fun publishSnapshot() {
        val nowElapsed = SystemClock.elapsedRealtime()
        val device = activeAppleDevice()
        val deviceConnected = device?.connectionState?.value == ConnectionState.CONNECTED
        val deviceName = device?.metadata?.value?.name?.takeIf { it.isNotBlank() }
            ?: device?.bluetoothDevice?.alias
        val continuityFresh = continuityStatusAtElapsedMs > 0L &&
            (nowElapsed - continuityStatusAtElapsedMs) < LOST_AFTER_MS

        // Prune expired unmatched DULT MACs
        val unmatchedStr = unmatchedDultMacs.entries
            .filter { nowElapsed - it.value.second < LOST_AFTER_MS }
            .sortedByDescending { it.value.first }
            .take(4)
            .joinToString(" | ") { (mac, pair) -> "$mac (${pair.first} dBm)" }

        val nextTargets = NearbyTargetKind.entries.associateWith { kind ->
            val tracker = trackers[kind]!!
            val compStatus = device?.let { componentStatusOf(it, kind) }
            val outFromAap = kind != NearbyTargetKind.CASE &&
                (compStatus == ComponentStatus.OUT_OF_EAR || compStatus == ComponentStatus.IN_EAR)
            val outFromContinuity = when (kind) {
                NearbyTargetKind.LEFT_BUD -> continuityFresh && continuityLeftOut == true
                NearbyTargetKind.RIGHT_BUD -> continuityFresh && continuityRightOut == true
                NearbyTargetKind.CASE -> false
            }
            val outOfCase = outFromAap || outFromContinuity

            synchronized(tracker) {
                val ageMs = if (tracker.lastPacketElapsedMs > 0L) {
                    (nowElapsed - tracker.lastPacketElapsedMs).coerceAtLeast(0L)
                } else null

                val lost = ageMs == null || ageMs > LOST_AFTER_MS
                val stale = ageMs != null && ageMs in STALE_AFTER_MS..LOST_AFTER_MS
                val smoothed = tracker.smoothedRssi

                val proximity = when {
                    ageMs == null -> NearbyProximityLevel.NO_SIGNAL
                    lost -> if (tracker.everSeen) NearbyProximityLevel.SIGNAL_LOST else NearbyProximityLevel.NO_SIGNAL
                    smoothed == null -> NearbyProximityLevel.NO_SIGNAL
                    smoothed >= -45f -> NearbyProximityLevel.IMMEDIATE
                    smoothed >= -62f -> NearbyProximityLevel.VERY_NEAR
                    smoothed >= -78f -> NearbyProximityLevel.NEAR
                    else -> NearbyProximityLevel.FAR
                }

                val baseLevel = if (smoothed == null || lost) {
                    0f
                } else {
                    ((smoothed - RSSI_MIN_DBM) / (RSSI_MAX_DBM - RSSI_MIN_DBM)).coerceIn(0.05f, 1f)
                }

                val displayLevel = if (stale) {
                    val decay = 1f - ((ageMs - STALE_AFTER_MS).toFloat() / (LOST_AFTER_MS - STALE_AFTER_MS).toFloat())
                    (baseLevel * decay.coerceIn(0.25f, 1f))
                } else {
                    baseLevel
                }

                NearbyTargetReading(
                    kind = kind,
                    hasBeaconKey = kind in targetsWithKeys,
                    isOutOfCase = outOfCase,
                    componentStatus = compStatus,
                    proximity = proximity,
                    signalLevel = displayLevel,
                    isStale = stale || (lost && tracker.everSeen),
                    source = tracker.lastSource,
                    matchedMac = connectionMac(kind),
                    rawRssi = tracker.lastRawRssi,
                    smoothedRssi = smoothed,
                    ratchetInfo = tracker.lastRatchetInfo,
                    msSinceLastPacket = ageMs,
                    packetCount = tracker.packetCount
                )
            }
        }

        val hasLocalKeys = device != null &&
            (device.state.value.magicKeys[MagicKeyType.IRK] != null || resolveEncKey(device) != null)
        _state.value = _state.value.copy(
            bluetoothEnabled = bluetoothManager?.adapter?.isEnabled == true,
            hasScanPermission = hasScanPermission(),
            hasConnectPermission = hasConnectPermission(),
            hasLocalMagicKeys = hasLocalKeys,
            activeDeviceName = deviceName,
            activeDeviceConnected = deviceConnected,
            unmatchedDultSummary = unmatchedStr,
            targets = nextTargets
        )
    }

    private fun activeAppleDevice(): AppleDevice? {
        val list = LibrePodsService.instance?.devices?.value?.values
            ?.filterIsInstance<AppleDevice>()
            ?: return null
        return list.firstOrNull { it.connectionState.value == ConnectionState.CONNECTED }
            ?: list.firstOrNull()
    }

    private fun componentStatusOf(device: AppleDevice, kind: NearbyTargetKind): ComponentStatus? {
        val comp = when (kind) {
            NearbyTargetKind.LEFT_BUD -> DeviceComponent.LEFT
            NearbyTargetKind.RIGHT_BUD -> DeviceComponent.RIGHT
            NearbyTargetKind.CASE -> DeviceComponent.CASE
        }
        return device.state.value.componentState.firstOrNull { it.component == comp }?.status
    }

    private fun activeOutOfCaseBuds(device: AppleDevice): List<NearbyTargetKind> {
        val nowElapsed = SystemClock.elapsedRealtime()
        val continuityFresh = continuityStatusAtElapsedMs > 0L &&
            (nowElapsed - continuityStatusAtElapsedMs) < LOST_AFTER_MS
        return listOf(NearbyTargetKind.LEFT_BUD, NearbyTargetKind.RIGHT_BUD).filter { kind ->
            val st = componentStatusOf(device, kind)
            val fromAap = st == ComponentStatus.OUT_OF_EAR || st == ComponentStatus.IN_EAR
            val fromCont = when (kind) {
                NearbyTargetKind.LEFT_BUD -> continuityFresh && continuityLeftOut == true
                NearbyTargetKind.RIGHT_BUD -> continuityFresh && continuityRightOut == true
                else -> false
            }
            fromAap || fromCont
        }
    }

    private fun decodeBytes(token: String?): ByteArray? {
        val value = token?.trim().orEmpty()
        if (value.isEmpty() || value.equals("null", ignoreCase = true)) return null
        val looksHex = value.length % 2 == 0 &&
            value.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }
        if (looksHex) {
            return runCatching {
                ByteArray(value.length / 2) { idx ->
                    value.substring(idx * 2, idx * 2 + 2).toInt(16).toByte()
                }
            }.getOrNull()
        }
        return runCatching { Base64.getDecoder().decode(value) }.getOrNull()
    }

    private fun decodeDate(token: String?): Long? {
        val value = token?.trim().orEmpty()
        if (value.isEmpty() || value.equals("null", ignoreCase = true)) return null
        value.toLongOrNull()?.let { num ->
            return if (num > 10_000_000_000L) num else num * 1000L
        }
        return runCatching { Instant.parse(value).toEpochMilli() }.getOrNull()
    }

    private fun reconstructAdvKey(mac: ByteArray, payload: ByteArray): ByteArray {
        val advKey = ByteArray(BeaconRatchet.ADV_KEY_BYTES)
        advKey[0] = ((mac[0].toInt() and 0x3F) or ((payload[23].toInt() and 0x03) shl 6)).toByte()
        System.arraycopy(mac, 1, advKey, 1, 5)
        System.arraycopy(payload, 1, advKey, 6, 22)
        return advKey
    }

    private fun parseMacBytes(mac: String): ByteArray? {
        val parts = mac.split(':')
        if (parts.size != 6) return null
        return try {
            ByteArray(6) { parts[it].toInt(16).toByte() }
        } catch (_: NumberFormatException) {
            null
        }
    }

    private fun ByteArray.toHexLower(): String = joinToString("") { "%02x".format(it) }
}
