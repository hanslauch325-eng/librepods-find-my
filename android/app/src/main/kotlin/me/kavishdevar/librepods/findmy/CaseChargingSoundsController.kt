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
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.kavishdevar.librepods.core.findmy.BeaconRatchet
import me.kavishdevar.librepods.utils.OwnerConfigStore
import me.kavishdevar.librepods.utils.SettingsSavedToast
import org.lsposed.hiddenapibypass.HiddenApiBypass
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

enum class CaseChargingSoundsPhase {
    IDLE,
    SCANNING,
    CONNECTING,
    DISCOVERING,
    ENABLING_CCCD,
    READING,
    WRITING,
    SYNCED,
    ERROR
}

data class CaseChargingSoundsState(
    val enabled: Boolean? = null,
    val pendingEnabled: Boolean? = null,
    val isSyncedWithCase: Boolean = false,
    val isLinkWarm: Boolean = false,
    val isBusy: Boolean = false,
    val phase: CaseChargingSoundsPhase = CaseChargingSoundsPhase.IDLE,
    val bluetoothEnabled: Boolean = true,
    val hasPermissions: Boolean = true,
    val hasBeaconKeys: Boolean = false,
    val ownerBridgeArmed: Boolean = false,
    val targetMac: String? = null,
    val lastSentHex: String = "–",
    val lastReceivedHex: String = "–",
    val statusMessage: String? = null,
    val errorMessage: String? = null,
    val debugLogs: List<String> = emptyList()
)

/**
 * BLE GATT controller for **Case Charging Sounds** (`Enable Charging Case Sounds` / `SetSilentMode`).
 *
 * Protocol behavior verified against iOS captures and the corresponding case implementation:
 *
 * - **Channel:** Encrypted BLE GATT to the Charging Case's rotating Find-My Random MAC using the
 *   rotating Owner LTK (`IK_i = X9.63-KDF(SKN_i, "intermediate", 32)` → `LTK_i = X9.63-KDF(IK_i, "connect", 16)`).
 * - **Service UUID:** `2ee26cd4-c04e-41ce-905a-b4054f5d1770`
 * - **Characteristic UUID:** `71060001-413a-41ea-af86-8cecfa21d057` (CCCD `0x2902` = `02 00` Indications)
 * - **GET status:** `01 02 08` → Indication `01 03 08 <silent>`
 *   - `<silent> = 00` → Charging Case Sounds **ON** (`enabled = true`)
 *   - `<silent> = 01` → Charging Case Sounds **OFF / Silent** (`enabled = false`)
 * - **SET status:**
 *   - Sounds **ON** (`SetSilentMode enable=no`): `01 00 08 00`
 *   - Sounds **OFF** (`SetSilentMode enable=yes`): `01 00 08 01`
 *   - ACK Indication: `01 01 08 00 00` (`status == 0x0000`), followed by GET `01 02 08` verification.
 *
 * Keeps the encrypted GATT session warm for 20 seconds of inactivity (matching iOS `0x0052`
 * behavior so rapid ON/OFF toggles complete in ~120 ms) and serializes `writeCharacteristic`
 * calls strictly on `onCharacteristicWrite` so Android's `BluetoothGatt` busy lock is never hit.
 */
class CaseChargingSoundsController(context: Context) {

    companion object {
        private const val TAG = "CaseChargingSounds"
        private const val SCAN_TIMEOUT_MS = 8_000L
        private const val CONNECT_TIMEOUT_MS = 8_000L
        private const val DIRECT_REUSE_CONNECT_TIMEOUT_MS = 2_800L
        private const val CCCD_TIMEOUT_MS = 3_000L
        private const val OP_TIMEOUT_MS = 10_000L
        // Close warm link just before AirPods Case throttles BLE interval to 1584 (2.0s/pkt at ~5s idle)
        private const val IDLE_KEEPALIVE_MS = 4_500L
        private const val DIRECT_MAC_REUSE_TTL_MS = 120_000L
        private const val OWNER_LL_SETTLE_MS = 80L

        private const val STAGE2_FLAG_PATH = "/data/misc/bluetooth/librepods_stage2"
        private const val LTK_PREFS = "case_owner_ltk_sync"
        private const val KEY_LEARNED_STEP = "learned_step"
        private const val KEY_LEARNED_AT_MS = "learned_at_ms"

        private const val STATE_PREFS = "case_charging_sounds_prefs"
        private const val KEY_LAST_ENABLED = "last_enabled"

        val UUID_SVC_CASE_SOUND: UUID = UUID.fromString("2ee26cd4-c04e-41ce-905a-b4054f5d1770")
        val UUID_CHAR_CASE_SOUND: UUID = UUID.fromString("71060001-413a-41ea-af86-8cecfa21d057")
        val UUID_CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        // Command framing verified against iOS protocol captures.
        val CMD_GET_SILENT_MODE = byteArrayOf(0x01, 0x02, 0x08)
        val CMD_SET_SOUNDS_ON = byteArrayOf(0x01, 0x00, 0x08, 0x00)   // SilentMode = false
        val CMD_SET_SOUNDS_OFF = byteArrayOf(0x01, 0x00, 0x08, 0x01)  // SilentMode = true

        @Volatile
        private var hiddenApiUnlocked = false
    }

    private sealed class Operation {
        data object ReadState : Operation()
        data class SetEnabled(val enabled: Boolean) : Operation()
    }

    private data class DerivedCaseLtk(
        val step: Int,
        val label: String,
        val ltk: ByteArray
    )

    private val appContext = context.applicationContext
    private val bluetoothManager =
        appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val handler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _state = MutableStateFlow(loadInitialState())
    val state: StateFlow<CaseChargingSoundsState> = _state.asStateFlow()

    private var activeGatt: BluetoothGatt? = null
    private var activeChar: BluetoothGattCharacteristic? = null
    private var linkEncryptedAndReady: Boolean = false
    private var activeOperation: Operation? = null
    private var writeInFlight: Boolean = false
    private var queuedNextWrite: ByteArray? = null
    private var pendingAckHex: String? = null
    private var didRetryOnWarmDrop: Boolean = false

    private var pendingCandidates: ArrayDeque<DerivedCaseLtk> = ArrayDeque()
    private var currentCandidate: DerivedCaseLtk? = null
    private var targetDevice: BluetoothDevice? = null
    private var targetMac: String? = null

    // Fast-path caches so follow-up toggles skip 3-4s BLE scan and 1s key table rebuild
    @Volatile
    private var cachedTable: FindMyBeaconMatcher.BeaconTargetTable? = null
    private var lastVerifiedDevice: BluetoothDevice? = null
    private var lastVerifiedMac: String? = null
    private var lastVerifiedStep: Int? = null
    private var lastVerifiedAtMs: Long = 0L
    private var tryingDirectReuseMac: Boolean = false

    private var sessionToken: Int = 0
    private var timeoutJob: Job? = null
    private var idleCloseJob: Job? = null
    private var scanJob: Job? = null
    private var activeScanCallback: ScanCallback? = null
    @Volatile
    private var prereqsChecked: Boolean = false

    init {
        refreshPrerequisites()
    }

    private fun loadInitialState(): CaseChargingSoundsState {
        val prefs = appContext.getSharedPreferences(STATE_PREFS, Context.MODE_PRIVATE)
        val cached = if (prefs.contains(KEY_LAST_ENABLED)) {
            prefs.getBoolean(KEY_LAST_ENABLED, true)
        } else {
            null
        }
        return CaseChargingSoundsState(
            enabled = cached,
            bluetoothEnabled = bluetoothManager?.adapter?.isEnabled == true,
            hasPermissions = hasRequiredBluetoothPermissions()
        )
    }

    fun refreshPrerequisites() {
        scope.launch {
            val btOn = bluetoothManager?.adapter?.isEnabled == true
            val hasPerm = hasRequiredBluetoothPermissions()
            val (armed, hasKeys) = withContext(Dispatchers.IO) {
                val bridge = checkOwnerBridgeArmed()
                val table = FindMyBeaconMatcher.loadAndDeriveTable(appContext)
                cachedTable = table
                val caseRec = table.records.firstOrNull { it.kind == NearbyTargetKind.CASE }
                val seed = caseRec?.primarySecrets?.firstOrNull()?.second
                if (caseRec != null && seed != null) {
                    val step = loadLearnedOwnerStep(System.currentTimeMillis())
                        ?: estimateWallClockPrimaryStep(caseRec, System.currentTimeMillis())
                    if (step != null && step > 0) {
                        runCatching { BeaconRatchet.deriveSymmetricKey(seed, (step - 2).coerceAtLeast(0)) }
                    }
                }
                bridge to table.hasKeys
            }
            prereqsChecked = true
            _state.value = _state.value.copy(
                bluetoothEnabled = btOn,
                hasPermissions = hasPerm,
                ownerBridgeArmed = armed,
                hasBeaconKeys = hasKeys
            )
        }
    }

    /** Connects (or reuses warm encrypted link), queries `01 02 08`, and updates state. */
    fun refreshState() {
        runOperation(Operation.ReadState, allowRetryOnDrop = true)
    }

    /** Writes `01 00 08 00` (ON) or `01 00 08 01` (OFF), waits for ACK, verifies via `01 02 08`. */
    fun setCaseChargingSoundsEnabled(enabled: Boolean) {
        runOperation(Operation.SetEnabled(enabled), allowRetryOnDrop = true)
    }

    /** Disconnects any warm idle link immediately (call on `ON_PAUSE`). */
    fun disconnectIdle() {
        sessionToken++
        teardownAll()
        _state.value = _state.value.copy(
            isLinkWarm = false,
            isBusy = false,
            pendingEnabled = null
        )
    }

    fun close() {
        sessionToken++
        teardownAll()
        scope.cancel()
    }

    @SuppressLint("MissingPermission")
    private fun runOperation(op: Operation, allowRetryOnDrop: Boolean) {
        val btOn = bluetoothManager?.adapter?.isEnabled == true
        val hasPerm = hasRequiredBluetoothPermissions()
        if (!btOn) {
            _state.value = _state.value.copy(
                bluetoothEnabled = false,
                phase = CaseChargingSoundsPhase.ERROR,
                isBusy = false,
                pendingEnabled = null,
                errorMessage = "Bluetooth is turned off."
            )
            return
        }
        if (!hasPerm) {
            _state.value = _state.value.copy(
                hasPermissions = false,
                phase = CaseChargingSoundsPhase.ERROR,
                isBusy = false,
                pendingEnabled = null,
                errorMessage = "Bluetooth Scan/Connect permissions are missing."
            )
            return
        }

        idleCloseJob?.cancel()
        idleCloseJob = null
        didRetryOnWarmDrop = !allowRetryOnDrop

        val pendingTarget = (op as? Operation.SetEnabled)?.enabled
        val actionLabel = when (op) {
            Operation.ReadState -> "Syncing with Charging Case…"
            is Operation.SetEnabled -> if (op.enabled) {
                "Enabling Charging Case sounds…"
            } else {
                "Muting Charging Case sounds…"
            }
        }

        // Fast path: reuse already-connected, already-encrypted GATT session! (~120 ms total!)
        val warmGatt = activeGatt
        val warmChar = activeChar
        if (warmGatt != null && warmChar != null && linkEncryptedAndReady && !writeInFlight) {
            val token = sessionToken
            activeOperation = op
            pendingAckHex = null
            queuedNextWrite = null
            _state.value = _state.value.copy(
                bluetoothEnabled = true,
                hasPermissions = true,
                pendingEnabled = pendingTarget,
                isBusy = true,
                phase = if (op is Operation.ReadState) {
                    CaseChargingSoundsPhase.READING
                } else {
                    CaseChargingSoundsPhase.WRITING
                },
                statusMessage = actionLabel,
                errorMessage = null
            )
            appendLog("Reusing warm encrypted link to ${targetMac ?: "Case"}")
            runCatching { warmGatt.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH) }
            armOperationTimeout(token, OP_TIMEOUT_MS)
            executeOperationOnReadyLink(warmGatt, warmChar, op, token)
            return
        }

        // Cold path: scan fresh for Case's current rotating MAC (avoids stale rotated MACs!)
        teardownAll()
        val token = ++sessionToken
        activeOperation = op
        pendingAckHex = null
        queuedNextWrite = null
        writeInFlight = false

        _state.value = _state.value.copy(
            bluetoothEnabled = true,
            hasPermissions = true,
            pendingEnabled = pendingTarget,
            phase = CaseChargingSoundsPhase.SCANNING,
            isBusy = true,
            isLinkWarm = false,
            statusMessage = actionLabel,
            errorMessage = null
        )

        scope.launch {
            val (armed, hasKeys) = if (prereqsChecked) {
                _state.value.ownerBridgeArmed to _state.value.hasBeaconKeys
            } else {
                withContext(Dispatchers.IO) {
                    checkOwnerBridgeArmed() to FindMyBeaconMatcher.loadAndDeriveTable(appContext).hasKeys
                }.also { (a, k) ->
                    prereqsChecked = true
                    _state.value = _state.value.copy(ownerBridgeArmed = a, hasBeaconKeys = k)
                }
            }
            if (token != sessionToken) return@launch

            if (!hasKeys) {
                fail(token, "Import Find My keys first to connect to the Charging Case.")
                return@launch
            }
            if (!armed) {
                fail(token, "Owner BLE bridge (Stage 2) is not active.")
                return@launch
            }

            // Fast-path: if we verified this Case MAC recently (within 2 min), connect directly
            // without a 3-4s BLE scan! If the Case rotated its MAC, a 2.8s timeout falls back to scan.
            val now = SystemClock.elapsedRealtime()
            val reuseDev = lastVerifiedDevice
            val reuseMac = lastVerifiedMac
            val reuseStep = lastVerifiedStep
            if (reuseDev != null && reuseMac != null &&
                (now - lastVerifiedAtMs) <= DIRECT_MAC_REUSE_TTL_MS
            ) {
                tryingDirectReuseMac = true
                appendLog("Direct reconnect to verified MAC $reuseMac (${(now - lastVerifiedAtMs) / 1000}s old)")
                beginEncryptedConnect(reuseDev, reuseMac, reuseStep, token)
            } else {
                tryingDirectReuseMac = false
                scanForCaseDevice(token)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun scanForCaseDevice(token: Int) {
        val scanner = bluetoothManager?.adapter?.bluetoothLeScanner
        if (scanner == null) {
            fail(token, "BLE scanner unavailable.")
            return
        }

        scope.launch {
            val table = cachedTable ?: withContext(Dispatchers.Default) {
                FindMyBeaconMatcher.loadAndDeriveTable(appContext).also { cachedTable = it }
            }
            if (token != sessionToken) return@launch
            if (!table.hasKeys) {
                fail(token, "No BeaconStore keys found.")
                return@launch
            }

            appendLog("Scanning for Charging Case (${table.byMac.size} derived MACs)…")
            var matched = false
            val checkedUnknownMacs = HashSet<String>()
            val cb = object : ScanCallback() {
                override fun onScanResult(callbackType: Int, result: ScanResult) {
                    if (matched || token != sessionToken) return
                    val mac = result.device?.address?.uppercase(Locale.US) ?: return
                    val rec = result.scanRecord
                    val mfg = rec?.getManufacturerSpecificData(FindMyBeaconMatcher.APPLE_COMPANY_ID)
                    val dult = rec?.getServiceData(FindMyBeaconMatcher.DULT_PARCEL)
                    val isFindMy = mfg != null && mfg.size >= 2 &&
                        (mfg[0].toInt() and 0xFF) == FindMyBeaconMatcher.SUBTYPE_OFFLINE_FINDING
                    if (!isFindMy && dult == null) return

                    val directHit = table.byMac[mac]?.firstOrNull { it.kind == NearbyTargetKind.CASE }
                    if (directHit != null) {
                        matched = true
                        stopScanOnly()
                        appendLog("Matched Case MAC $mac (step=${directHit.step}, rssi=${result.rssi} dBm)")
                        beginEncryptedConnect(result.device, mac, directHit.step, token)
                        return
                    }

                    if (checkedUnknownMacs.add(mac)) {
                        val dev = result.device
                        val rssi = result.rssi
                        scope.launch(Dispatchers.Default) {
                            val wide = FindMyBeaconMatcher.wideSearchMac(appContext, table.records, mac)
                                ?.first
                                ?.takeIf { it.kind == NearbyTargetKind.CASE }
                                ?: return@launch
                            withContext(Dispatchers.Main.immediate) {
                                if (matched || token != sessionToken) return@withContext
                                matched = true
                                stopScanOnly()
                                appendLog("Matched Case MAC $mac via wide search (step=${wide.step}, rssi=$rssi dBm)")
                                beginEncryptedConnect(dev, mac, wide.step, token)
                            }
                        }
                    }
                }

                override fun onScanFailed(errorCode: Int) {
                    if (token != sessionToken) return
                    stopScanOnly()
                    fail(token, "BLE scan failed (code $errorCode).")
                }
            }
            activeScanCallback = cb

            val filters = listOf(
                ScanFilter.Builder()
                    .setManufacturerData(
                        FindMyBeaconMatcher.APPLE_COMPANY_ID,
                        byteArrayOf(FindMyBeaconMatcher.SUBTYPE_OFFLINE_FINDING.toByte()),
                        byteArrayOf(0xFF.toByte())
                    ).build(),
                ScanFilter.Builder()
                    .setServiceData(FindMyBeaconMatcher.DULT_PARCEL, byteArrayOf(), byteArrayOf())
                    .build()
            )
            val settings = ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
                .setMatchMode(ScanSettings.MATCH_MODE_AGGRESSIVE)
                .build()

            runCatching { scanner.startScan(filters, settings, cb) }.onFailure { e ->
                activeScanCallback = null
                fail(token, "Could not start BLE scan: ${e.message}")
                return@launch
            }

            scanJob = scope.launch {
                delay(SCAN_TIMEOUT_MS)
                if (!matched && token == sessionToken) {
                    stopScanOnly()
                    fail(
                        token,
                        "Charging Case not found via BLE. Briefly open the lid and try again."
                    )
                }
            }
        }
    }

    private fun beginEncryptedConnect(
        device: BluetoothDevice,
        macUpper: String,
        knownMatchedStep: Int?,
        token: Int
    ) {
        targetDevice = device
        targetMac = macUpper
        _state.value = _state.value.copy(
            targetMac = macUpper,
            phase = CaseChargingSoundsPhase.CONNECTING,
            statusMessage = "Connecting to Charging Case…"
        )

        scope.launch {
            val candidates = withContext(Dispatchers.Default) {
                deriveRotatingCaseLtkCandidates(macUpper, knownMatchedStep)
            }
            if (token != sessionToken) return@launch
            if (candidates.isEmpty()) {
                fail(token, "Could not derive rotating Owner LTK for Case $macUpper.")
                return@launch
            }
            pendingCandidates = ArrayDeque(candidates)
            tryNextCandidate(token)
        }
    }

    @SuppressLint("MissingPermission")
    private fun tryNextCandidate(token: Int) {
        if (token != sessionToken) return
        val cand = pendingCandidates.removeFirstOrNull()
        if (cand == null) {
            fail(
                token,
                "Could not reach Charging Case. Briefly open the lid and try again."
            )
            return
        }
        currentCandidate = cand
        val mac = targetMac ?: return

        scope.launch {
            val updated = withContext(Dispatchers.IO) {
                OwnerConfigStore.updateRandomSlot(mac = mac, ltk = cand.ltk, reverse = false)
            }
            if (token != sessionToken) return@launch
            if (!updated) {
                fail(token, "Could not stage Owner LTK slot (check root access).")
                return@launch
            }
            appendLog("Owner LTK staged: step=${cand.step} (${cand.label}, hash=${fnv1aHex(cand.ltk)})")

            val adapter = bluetoothManager?.adapter
            val leDevice = if (adapter != null) {
                remoteLeDevice(adapter, mac, addressType = 1) ?: targetDevice
            } else {
                targetDevice
            }
            if (leDevice == null) {
                fail(token, "BluetoothDevice unavailable for $mac.")
                return@launch
            }

            teardownGattOnly()
            armOperationTimeout(
                token,
                if (tryingDirectReuseMac) DIRECT_REUSE_CONNECT_TIMEOUT_MS else CONNECT_TIMEOUT_MS
            )
            _state.value = _state.value.copy(
                phase = CaseChargingSoundsPhase.CONNECTING,
                statusMessage = "Connecting to Charging Case…"
            )

            val gattCb = object : BluetoothGattCallback() {
                override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                    handler.post {
                        if (token != sessionToken || gatt !== activeGatt) return@post
                        appendLog("GATT state=$newState status=0x${status.toString(16)}")
                        if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                            tryingDirectReuseMac = false
                            armOperationTimeout(token, CONNECT_TIMEOUT_MS)
                            _state.value = _state.value.copy(
                                phase = CaseChargingSoundsPhase.DISCOVERING,
                                statusMessage = "Syncing with Charging Case…"
                            )
                            gatt.discoverServices()
                        } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                            val opInProgress = activeOperation
                            val wasWarm = linkEncryptedAndReady
                            val wasDirectReuse = tryingDirectReuseMac
                            tryingDirectReuseMac = false
                            teardownGattOnly()
                            _state.value = _state.value.copy(isLinkWarm = false)

                            if (opInProgress == null) {
                                // Normal idle disconnect after finishing – nothing to complain about
                                appendLog("Warm Case link closed cleanly")
                                return@post
                            }
                            if (wasDirectReuse) {
                                // Case likely rotated its MAC; fall back to a fresh BLE scan immediately!
                                lastVerifiedAtMs = 0L
                                appendLog("Direct MAC reconnect failed (0x${status.toString(16)}); scanning fresh…")
                                scanForCaseDevice(token)
                                return@post
                            }
                            if (wasWarm && !didRetryOnWarmDrop) {
                                appendLog("Warm link dropped mid-op; reconnecting cleanly…")
                                runOperation(opInProgress, allowRetryOnDrop = false)
                                return@post
                            }
                            if (pendingCandidates.isNotEmpty()) {
                                appendLog("Retry next Owner LTK candidate after status=0x${status.toString(16)}")
                                handler.postDelayed({ tryNextCandidate(token) }, 220L)
                            } else {
                                lastVerifiedAtMs = 0L
                                fail(
                                    token,
                                    "Connection dropped (GATT 0x${status.toString(16)}). Briefly open the lid and try again."
                                )
                            }
                        }
                    }
                }

                override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
                    handler.post {
                        if (token != sessionToken || gatt !== activeGatt) return@post
                        if (status != BluetoothGatt.GATT_SUCCESS) {
                            teardownGattOnly()
                            tryNextCandidate(token)
                            return@post
                        }
                        val svc = gatt.getService(UUID_SVC_CASE_SOUND)
                        val ch = svc?.getCharacteristic(UUID_CHAR_CASE_SOUND)
                        val cccd = ch?.getDescriptor(UUID_CCCD)
                        if (ch == null || cccd == null) {
                            val svcs = gatt.services.joinToString { shortUuid(it.uuid) }
                            appendLog("Service 2EE26CD4/71060001 missing (found: $svcs)")
                            fail(
                                token,
                                "Charging Case does not expose the Case Sound service."
                            )
                            return@post
                        }
                        activeChar = ch
                        _state.value = _state.value.copy(
                            phase = CaseChargingSoundsPhase.ENABLING_CCCD,
                            statusMessage = "Syncing with Charging Case…"
                        )
                        handler.postDelayed({
                            if (token != sessionToken || gatt !== activeGatt) return@postDelayed
                            // Valid Owner LTK always completes CCCD in ~250ms; fail over fast if step rotated!
                            armOperationTimeout(token, CCCD_TIMEOUT_MS)
                            gatt.setCharacteristicNotification(ch, true)
                            val rc = writeDescriptorValue(
                                gatt,
                                cccd,
                                BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
                            )
                            appendLog("TX CCCD 0x2902 = 02 00 (rc=$rc)")
                            if (rc != BluetoothStatusCodes.SUCCESS) {
                                teardownGattOnly()
                                tryNextCandidate(token)
                            }
                        }, OWNER_LL_SETTLE_MS)
                    }
                }

                override fun onDescriptorWrite(
                    gatt: BluetoothGatt,
                    descriptor: BluetoothGattDescriptor,
                    status: Int
                ) {
                    handler.post {
                        if (token != sessionToken || gatt !== activeGatt) return@post
                        appendLog("CCCD write status=0x${status.toString(16)}")
                        if (status != BluetoothGatt.GATT_SUCCESS) {
                            teardownGattOnly()
                            if (pendingCandidates.isNotEmpty()) {
                                handler.postDelayed({ tryNextCandidate(token) }, 220L)
                            } else {
                                fail(
                                    token,
                                    "Encryption rejected by Charging Case (CCCD 0x${status.toString(16)})."
                                )
                            }
                            return@post
                        }

                        // Encrypted Owner link confirmed! Persist step & verified MAC for instant follow-up hits.
                        currentCandidate?.let { saveLearnedOwnerStep(it.step) }
                        lastVerifiedDevice = targetDevice
                        lastVerifiedMac = targetMac
                        lastVerifiedStep = currentCandidate?.step
                        lastVerifiedAtMs = SystemClock.elapsedRealtime()
                        val ch = activeChar ?: return@post
                        val op = activeOperation ?: return@post
                        // Park random_mac right after CCCD encryption succeeded so pre-reboot
                        // Bluetooth GATT hooks never rewrite writeType (2 -> 1) on 71060001.
                        scope.launch {
                            withContext(Dispatchers.IO) {
                                OwnerConfigStore.updateRandomMac("00:00:00:00:00:00")
                            }
                            if (token != sessionToken || gatt !== activeGatt) return@launch
                            linkEncryptedAndReady = true
                            _state.value = _state.value.copy(isLinkWarm = true)
                            armOperationTimeout(token, OP_TIMEOUT_MS)
                            executeOperationOnReadyLink(gatt, ch, op, token)
                        }
                    }
                }

                override fun onCharacteristicWrite(
                    gatt: BluetoothGatt,
                    characteristic: BluetoothGattCharacteristic,
                    status: Int
                ) {
                    handler.post {
                        if (token != sessionToken || gatt !== activeGatt) return@post
                        writeInFlight = false
                        appendLog("Write RSP 71060001 status=0x${status.toString(16)}")
                        if (status != BluetoothGatt.GATT_SUCCESS) {
                            queuedNextWrite = null
                            fail(token, "GATT write rejected (status 0x${status.toString(16)}).")
                            return@post
                        }
                        // Flush any queued follow-up write (e.g., GET 01 02 08 queued when
                        // 01 01 08 00 00 Indication arrived before this Write Response!).
                        val next = queuedNextWrite
                        if (next != null) {
                            queuedNextWrite = null
                            val ch = activeChar
                            if (ch != null) {
                                sendCommandSerialized(gatt, ch, next, token)
                            }
                        }
                    }
                }

                @Suppress("DEPRECATION")
                @Deprecated("Deprecated in Java")
                override fun onCharacteristicChanged(
                    gatt: BluetoothGatt,
                    characteristic: BluetoothGattCharacteristic
                ) {
                    val value = characteristic.value?.copyOf() ?: return
                    handleIndication(gatt, value, token)
                }

                override fun onCharacteristicChanged(
                    gatt: BluetoothGatt,
                    characteristic: BluetoothGattCharacteristic,
                    value: ByteArray
                ) {
                    handleIndication(gatt, value.copyOf(), token)
                }
            }

            activeGatt = leDevice.connectGatt(
                appContext,
                false,
                gattCb,
                BluetoothDevice.TRANSPORT_LE
            )
            if (activeGatt == null) {
                fail(token, "Could not start BLE GATT connection.")
            }
        }
    }

    private fun executeOperationOnReadyLink(
        gatt: BluetoothGatt,
        ch: BluetoothGattCharacteristic,
        op: Operation,
        token: Int
    ) {
        when (op) {
            Operation.ReadState -> {
                _state.value = _state.value.copy(
                    phase = CaseChargingSoundsPhase.READING,
                    statusMessage = "Syncing with Charging Case…"
                )
                sendCommandSerialized(gatt, ch, CMD_GET_SILENT_MODE, token)
            }
            is Operation.SetEnabled -> {
                _state.value = _state.value.copy(
                    phase = CaseChargingSoundsPhase.WRITING,
                    statusMessage = if (op.enabled) {
                        "Enabling Charging Case sounds…"
                    } else {
                        "Muting Charging Case sounds…"
                    }
                )
                val cmd = if (op.enabled) CMD_SET_SOUNDS_ON else CMD_SET_SOUNDS_OFF
                sendCommandSerialized(gatt, ch, cmd, token)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun sendCommandSerialized(
        gatt: BluetoothGatt,
        ch: BluetoothGattCharacteristic,
        payload: ByteArray,
        token: Int
    ) {
        if (writeInFlight) {
            // Queue cleanly until Android finishes the prior write (prevents mDeviceBusy race!)
            queuedNextWrite = payload
            appendLog("Queued TX 71060001 = ${payload.toSpacedHex()} (waiting for prior Write RSP)")
            return
        }
        writeInFlight = true
        val hex = payload.toSpacedHex()
        val rc = writeCharValue(gatt, ch, payload)
        appendLog("TX 71060001 = $hex (rc=$rc)")
        _state.value = _state.value.copy(lastSentHex = hex)
        if (rc != BluetoothStatusCodes.SUCCESS) {
            writeInFlight = false
            val op = activeOperation
            if (linkEncryptedAndReady && !didRetryOnWarmDrop && op != null) {
                appendLog("Warm write rc=$rc; reconnecting cleanly…")
                teardownGattOnly()
                runOperation(op, allowRetryOnDrop = false)
            } else {
                fail(token, "GATT write failed (rc=$rc).")
            }
        }
    }

    private fun handleIndication(gatt: BluetoothGatt, value: ByteArray, token: Int) {
        handler.post {
            if (token != sessionToken || gatt !== activeGatt) return@post
            val hex = value.toSpacedHex()
            appendLog("RX 71060001 = $hex")

            // 1) SET ACK: 01 01 08 <status_lo> <status_hi>
            if (value.size >= 5 &&
                value[0] == 0x01.toByte() &&
                value[1] == 0x01.toByte() &&
                value[2] == 0x08.toByte()
            ) {
                val errCode = (value[3].toInt() and 0xFF) or ((value[4].toInt() and 0xFF) shl 8)
                pendingAckHex = hex
                _state.value = _state.value.copy(lastReceivedHex = hex)
                if (errCode != 0) {
                    fail(token, "Charging Case rejected change (status 0x${errCode.toString(16)}).")
                    return@post
                }
                // Match iOS HeadphoneDevice.swift: immediately verify with GET 01 02 08
                // (serialized cleanly after onCharacteristicWrite so mDeviceBusy is never hit!)
                val ch = activeChar
                if (ch != null) {
                    _state.value = _state.value.copy(
                        phase = CaseChargingSoundsPhase.READING,
                        statusMessage = "Confirming with Charging Case…"
                    )
                    sendCommandSerialized(gatt, ch, CMD_GET_SILENT_MODE, token)
                }
                return@post
            }

            // 2) GET Status Response: 01 03 08 <silentByte> (00 = Sounds ON, 01 = Silent/OFF)
            if (value.size >= 4 &&
                value[0] == 0x01.toByte() &&
                value[1] == 0x03.toByte() &&
                value[2] == 0x08.toByte()
            ) {
                val silentByte = value[3].toInt() and 0xFF
                val soundsEnabled = (silentByte == 0x00)
                val combinedRx = if (pendingAckHex != null) {
                    "$pendingAckHex · $hex"
                } else {
                    hex
                }
                persistEnabledState(soundsEnabled)
                timeoutJob?.cancel()
                timeoutJob = null

                val wasSet = activeOperation is Operation.SetEnabled
                activeOperation = null
                pendingAckHex = null
                appendLog(
                    "Confirmed Case Charging Sounds = ${if (soundsEnabled) "ON" else "OFF"} " +
                        "(silentByte=0x${"%02X".format(Locale.US, silentByte)})"
                )
                _state.value = _state.value.copy(
                    enabled = soundsEnabled,
                    pendingEnabled = null,
                    isSyncedWithCase = true,
                    isLinkWarm = linkEncryptedAndReady,
                    isBusy = false,
                    phase = CaseChargingSoundsPhase.SYNCED,
                    lastReceivedHex = combinedRx,
                    statusMessage = if (soundsEnabled) {
                        "Charging Case sounds enabled"
                    } else {
                        "Charging Case sounds muted"
                    },
                    errorMessage = null
                )
                if (wasSet) {
                    SettingsSavedToast.show(appContext)
                }
                // Keep encrypted link warm for 20s so follow-up toggles are instant (~120 ms)
                scheduleIdleClose(token)
                return@post
            }

            _state.value = _state.value.copy(lastReceivedHex = hex)
        }
    }

    private fun scheduleIdleClose(token: Int) {
        idleCloseJob?.cancel()
        idleCloseJob = scope.launch {
            delay(IDLE_KEEPALIVE_MS)
            if (token == sessionToken && activeOperation == null) {
                appendLog("Idle timeout (${IDLE_KEEPALIVE_MS / 1000}s) – closing warm link")
                teardownGattOnly()
                _state.value = _state.value.copy(isLinkWarm = false)
            }
        }
    }

    private fun armOperationTimeout(token: Int, durationMs: Long) {
        timeoutJob?.cancel()
        timeoutJob = scope.launch {
            delay(durationMs)
            if (token == sessionToken && _state.value.isBusy) {
                appendLog("Timeout after ${durationMs}ms")
                val op = activeOperation
                val wasWarm = linkEncryptedAndReady
                val wasDirectReuse = tryingDirectReuseMac
                tryingDirectReuseMac = false
                teardownGattOnly()
                _state.value = _state.value.copy(isLinkWarm = false)
                if (wasDirectReuse) {
                    lastVerifiedAtMs = 0L
                    appendLog("Direct MAC timed out; falling back to fresh BLE scan…")
                    scanForCaseDevice(token)
                } else if (wasWarm && !didRetryOnWarmDrop && op != null) {
                    appendLog("Warm link timed out; reconnecting fresh…")
                    runOperation(op, allowRetryOnDrop = false)
                } else if (pendingCandidates.isNotEmpty()) {
                    tryNextCandidate(token)
                } else {
                    lastVerifiedAtMs = 0L
                    fail(
                        token,
                        "Connection to Charging Case timed out. Briefly open the lid and try again."
                    )
                }
            }
        }
    }

    private fun fail(token: Int, message: String) {
        if (token != sessionToken) return
        appendLog("ERROR: $message")
        activeOperation = null
        teardownAll()
        _state.value = _state.value.copy(
            isBusy = false,
            isLinkWarm = false,
            pendingEnabled = null,
            phase = CaseChargingSoundsPhase.ERROR,
            statusMessage = null,
            errorMessage = message
        )
    }

    @SuppressLint("MissingPermission")
    private fun stopScanOnly() {
        scanJob?.cancel()
        scanJob = null
        activeScanCallback?.let { cb ->
            runCatching { bluetoothManager?.adapter?.bluetoothLeScanner?.stopScan(cb) }
            activeScanCallback = null
        }
    }

    @SuppressLint("MissingPermission")
    private fun teardownGattOnly() {
        timeoutJob?.cancel()
        timeoutJob = null
        idleCloseJob?.cancel()
        idleCloseJob = null
        linkEncryptedAndReady = false
        writeInFlight = false
        queuedNextWrite = null
        activeChar = null
        val g = activeGatt
        activeGatt = null
        if (g != null) {
            runCatching { g.disconnect() }
            runCatching { g.close() }
        }
    }

    private fun teardownAll() {
        stopScanOnly()
        teardownGattOnly()
        handler.removeCallbacksAndMessages(null)
    }

    private fun persistEnabledState(enabled: Boolean) {
        appContext.getSharedPreferences(STATE_PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_LAST_ENABLED, enabled)
            .apply()
    }

    private suspend fun deriveRotatingCaseLtkCandidates(
        macUpper: String,
        knownMatchedStep: Int?
    ): List<DerivedCaseLtk> {
        val table = cachedTable ?: FindMyBeaconMatcher.loadAndDeriveTable(appContext).also {
            cachedTable = it
        }
        if (!table.hasKeys) return emptyList()

        val caseRec = table.records.firstOrNull { it.kind == NearbyTargetKind.CASE } ?: return emptyList()
        val matchedStep: Int = knownMatchedStep
            ?: table.byMac[macUpper]?.firstOrNull { it.kind == NearbyTargetKind.CASE }?.step
            ?: FindMyBeaconMatcher.wideSearchMac(appContext, table.records, macUpper)
                ?.first
                ?.takeIf { it.kind == NearbyTargetKind.CASE }?.step
            ?: run {
                appendLog("No ratchet step match for Case MAC $macUpper")
                return emptyList()
            }

        val primarySeed = caseRec.primarySecrets.firstOrNull()?.second ?: return emptyList()
        val nowMs = System.currentTimeMillis()
        val learnedStep = loadLearnedOwnerStep(nowMs)
        val wallStep = estimateWallClockPrimaryStep(caseRec, nowMs)

        val candidateSteps = linkedSetOf<Int>()
        if (learnedStep != null) {
            candidateSteps += learnedStep
            candidateSteps += learnedStep + 1
        }
        if (wallStep != null) {
            candidateSteps += wallStep
            candidateSteps += (wallStep - 1).coerceAtLeast(0)
            candidateSteps += wallStep + 1
        }
        if (learnedStep != null) {
            candidateSteps += (learnedStep - 1).coerceAtLeast(0)
        }
        candidateSteps += matchedStep + 1
        candidateSteps += matchedStep
        val orderedSteps = candidateSteps.take(6)
        appendLog("Owner LTK plan: learned=$learnedStep matched=$matchedStep wall=$wallStep queue=$orderedSteps")

        val ltkMap = BeaconRatchet.deriveOwnerLtks(primarySeed, orderedSteps)
        return orderedSteps.mapNotNull { step ->
            val ltk = ltkMap[step] ?: return@mapNotNull null
            val tag = when (step) {
                learnedStep -> "learned-step"
                matchedStep -> "mac-step"
                else -> "probe-step"
            }
            DerivedCaseLtk(step = step, label = tag, ltk = ltk)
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
            gatt.writeCharacteristic(
                characteristic,
                value,
                BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            )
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
        val entry = "$ts  $line"
        Log.i(TAG, line)
        _state.value = _state.value.copy(
            debugLogs = (_state.value.debugLogs + entry).takeLast(40)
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
