/*
    LibrePods - AirPods liberated from Apple's ecosystem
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

package me.kavishdevar.librepods.debug

import me.kavishdevar.librepods.core.bluetooth.ble.startBudgetedScan

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import org.lsposed.hiddenapibypass.HiddenApiBypass
import me.kavishdevar.librepods.core.bluetooth.aacp.LocalBluetoothAddress
import me.kavishdevar.librepods.core.devices.AppleDevice
import me.kavishdevar.librepods.core.findmy.EnrollmentTraceDirection
import me.kavishdevar.librepods.core.findmy.EnrollmentTracePacket
import me.kavishdevar.librepods.core.findmy.FindMyEnrollmentTrace
import me.kavishdevar.librepods.core.findmy.FindMyReplayPayload
import me.kavishdevar.librepods.core.devices.ConnectionState
import me.kavishdevar.librepods.services.LibrePodsService
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.coroutines.resume

private const val TAG = "FindMyEnroll"

/** Full packet hex is disabled so keys, account data and certificates never enter logs. */
private const val REDACT_SENSITIVE_PAYLOAD_LOGS = true
private const val MAX_LOG_CHARS = 200_000

/** Apple, Inc. Bluetooth Company Identifier (Manufacturer Specific Data) */
private const val APPLE_MANUFACTURER_ID = 0x004C

/**
 * DULT – **Detecting Unwanted Location Trackers** (Service UUID `0xFCB2`).
 *
 * Cross-vendor beacon from the Apple/Google IETF draft: a device broadcasts it as soon as
 * it is registered as a **locatable tracker**. This is the actual success indicator for a
 * Find My enrollment.
 *
 * Payload: `[0]` NetworkID (`0x01` Apple, `0x02` Google) · `[1]` Bit0 = near-owner
 * (`1` = owner nearby, unwanted tracking alerts suppressed).
 *
 * Measured on AirPods: no `0xFCB2` before enrollment, then `01 01 AA 00`
 * (Apple, near-owner=1) afterwards.
 */
private val DULT_SERVICE_UUID = UUID.fromString("0000fcb2-0000-1000-8000-00805f9b34fb")

/** Duration of the BLE scan before establishing a connection */
private const val BLE_SCAN_DURATION_MS = 5_000L

/** Minimum RSSI for an advertisement to be considered "nearby" */
private const val BLE_SCAN_MIN_RSSI = -65

/** Timeout for the BLE bonding procedure (createBond) */
private const val BOND_TIMEOUT_MS = 10_000L

/** Maximum ATT payload per BLE specification (MTU 517 - 3) */
private const val MAX_ATT_PAYLOAD = 512

/** Synthetic status code for timeouts / local errors */
private const val STATUS_LOCAL_TIMEOUT = 0x133

/**
 * Timeout for a single GATT connect attempt. The Android stack aborts an LE connect itself
 * after 30 s with GATT_CONNECTION_TIMEOUT (147) – we intervene shortly before that so the
 * state machine does not block for 30 s per attempt.
 */
private const val CONNECT_TIMEOUT_MS = 18_000L

/**
 * Timeout for background connect (autoConnect=true).
 *
 * The ColorOS stack sets a direct LE connect to "Accept-List + connectability ARMED":
 * it has the controller scan with the accept list and only connects when the peer sends a
 * *connectable* advertisement. With ADV_NONCONN_IND that never happens.
 * Background connect, by contrast, stays registered in the background connection list and
 * triggers the moment the AirPods advertise as connectable (e.g., in pairing mode).
 * Therefore this round gets a significantly longer time window.
 */
private const val BACKGROUND_CONNECT_TIMEOUT_MS = 90_000L

/**
 * Number of connection rounds:
 * 1 = direct LE connect, 2 = TRANSPORT_AUTO, 3 = background connect (autoConnect=true).
 * Every round after the first starts with a re-scan.
 */
private const val CONNECT_ATTEMPTS = 3

/** Duration of the re-scan between two connection rounds */
private const val BLE_RESCAN_DURATION_MS = 3_000L

/**
 * Timeout for a single GATT operation (descriptor read/write, characteristic write).
 *
 * Measured from the last run: at a ~2 s connection interval, **every** operation takes
 * ~4 s (CCCD read 3.6 s, init write 4.0 s, indications every 4 s). The previous 5 s timeout
 * was too tight – a timeout leaves the operation stuck in the stack and all subsequent
 * operations fail with ERROR_GATT_WRITE_REQUEST_BUSY (201).
 */
private const val GATT_OP_TIMEOUT_MS = 15_000L

/** Retries when the stack responds with ERROR_GATT_WRITE_REQUEST_BUSY (201). */
private const val GATT_BUSY_RETRIES = 4

/** Delay between two busy retries so the GATT queue can drain. */
private const val GATT_BUSY_RETRY_DELAY_MS = 500L

/** Tail window after the last write: duration for collecting incoming indications. */
private const val INDICATION_TAIL_MS = 5_000L

/**
 * Above this duration, a GATT operation is considered "slow" (slow connection interval).
 * At an 11.25 ms interval a 244-byte write takes < 50 ms; at a 2 s interval ~4,000 ms.
 */
private const val SLOW_OP_THRESHOLD_MS = 300L

/**
 * Legacy bonding before service discovery (without probe reconnect).
 * Empirically ineffective, therefore disabled. The active path is [PROBE_RECONNECT_BEFORE_BOND].
 */
private const val BOND_BEFORE_ENROLLMENT = false

/**
 * iPhone pattern from the sysdiagnose HCI log (btsnoop):
 *
 * ```
 * t=145.8 s  LE Connect #1 (Handle 0x004e) → MTU → Service Discovery → Error Response → DISCONNECT
 * t=154.2 s  LE Connect #2 (Handle 0x0051) → MTU → Service Discovery
 * t=154.9 s  SMP Pairing (Opcode 01→09)
 * t=155.5 s  ONLY NOW the 0xFD44 writes (Handle 0x0014) and indications (Handle 0x0013)
 * ```
 *
 * The AirPods only allow the 0xFD44 exchange after a completed LE pairing on a
 * **freshly established** connection. Without a probe reconnect we only receive
 * the 116-byte device info response.
 */
private const val PROBE_RECONNECT_BEFORE_BOND = true

/**
 * Bonding in the probe path (after reconnect).
 *
 * **Disabled**, because the bluetoothd log proves that `createBond(TRANSPORT_LE)` still
 * creates a BR/EDR bond:
 *
 * ```
 * smp_proc_pairing_cmpl: Pairing process has completed successfully remote:..:fd:25 sec_level:0x1
 * oplus_btm_sec_use_smp_br_chnl: link_key_type = 0x7   // LINK_KEY_TYPE_UNAUTHENTICATED_P256 (BR/EDR)
 * ```
 *
 * sec_level 0x1 = SMP_SEC_UNAUTHENTICATE (Just Works). Pairing thus runs over the
 * **BR/EDR channel** (SMP-over-BR/EDR), not over LE — also visible in the log from the
 * "Access to contacts and call history" (PBAP) pairing dialog.
 *
 * And even though SMP pairing completes successfully, `01 0B 01` in the same run still
 * returns only 116 bytes. Encryption is therefore **not** the decisive criterion.
 * Bonding only causes a blocking system dialog and can even degrade the link
 * (in the 14:55 run: bond timeout → 7.9 s / 11.9 s per GATT op → peer disconnect).
 */
private const val BOND_IN_PROBE_BRANCH = false

/** Delay between probe disconnect and second LE connection (iPhone pattern). */
private const val PROBE_RECONNECT_DELAY_MS = 600L

/**
 * Delay after AACP setup before sending `0x0026`.
 *
 * `AACPManager.connect()` starts `sendDelayedInitPackets()`: handshake, capabilities,
 * notification registration, country code, magic keys, and CONNECT_PRIORITY_LIST – six
 * packets spaced 200 ms apart, plus waiting for `socket.isConnected`. Before this sequence
 * completes, the AirPods ignore any further opcode.
 */
private const val AACP_INIT_SETTLE_MS = 2_500L

/** Wait time for the `0x0027` response after `CERTIFICATES_REQUEST` (capture: 55 ms). */
private const val CERTIFICATES_WAIT_MS = 1_500L

/** Maximum number of times CONNECTION_PRIORITY_HIGH may be re-requested per run. */
private const val MAX_REPRIORITIZATIONS = 3

/**
 * Minimum size of the response to `01 0B 01`.
 *
 * **Corrected against the capture:** the iPhone also receives only **116 bytes** there
 * (`01 0C 01 03` + serial number fields + RPA). Frame 155,622 in
 * `bluetoothd-hci-latest.pklg` shows the exact same bytes that we receive.
 *
 * An earlier version of this code compared against 2,071 B here and declared the
 * 116-byte response a failure. That was wrong: 116 B is the **normal case**, and the
 * actual attestation only arrives in response to the `00 01 F6` block.
 */
private const val EXPECTED_INIT_RESPONSE_MIN_SIZE = 100

/** Original ATT value size observed in both authorized HCI captures (MTU 247). */
private const val REPLAY_ATT_VALUE_BYTES = FindMyReplayPayload.ORIGINAL_ATT_VALUE_BYTES

/**
 * Duration of the verification scan after enrollment.
 *
 * The DULT beacon runs on a **duty cycle** and rotates between addresses: observed on
 * `78:79:84:2C:FD:25` and `C0:00:00:00:00:00`, each only for a few minutes, with the
 * AirPods advertising only `0xFD44` in between. A 5-second window therefore usually hits
 * the wrong phase – 120 s gives the beacon multiple duty-cycle windows.
 */
private const val FINDMY_VERIFY_SCAN_MS = 120_000L

/**
 * Writes to `4f860002` (Handle `0x0016`) at the end of the flow.
 *
 * **Disabled by default**, because they are not part of the iPhone flow: in
 * `bluetoothd-hci-latest.pklg` not a single write goes to Handle `0x0016`. All writes from
 * the iPhone go to `0x0013` (value of 4f860001, 11×) and `0x0014` (CCCD, 3×).
 *
 * In addition, this characteristic requires an **authorized** connection: the last write
 * fails with `status=8 GATT_INSUFFICIENT_AUTHORIZATION` and the peer drops the link
 * before the run can be evaluated. Enable only for targeted experiments.
 */
private const val CONFIG_WRITES_ENABLED = false

/**
 * The Classic address comes exclusively from the current run / UI input field.
 * A device-specific address must not be hardcoded in source code.
 */

/**
 * Previously, a hardcoded RPA from the development setup (`78:79:84:2C:FD:25`) was listed
 * here. It was appended as a candidate to every scan — even on other devices, where it
 * points nowhere and costs an 18 s timeout per connection round.
 *
 * Removed: the target comes exclusively from the scan.
 */

/**
 * Apple's placeholder address for AirPods in **pairing mode** (`C0:00:00:00:00:00`).
 *
 * In this state, the AirPods advertise with Apple Proximity Pairing
 * (manufacturer type `0x07`) and Service Data `0xFCB2` instead of `0xFD44`. The 0xFD44
 * service is still present on the device, but the GATT flow is rejected:
 * CCCD read takes 7.6 s, followed by `status=19 GATT_CONN_TERMINATE_PEER_USER`.
 */
private const val PAIRING_MODE_PLACEHOLDER_ADDR = "C0:00:00:00:00:00"

/** Matches BluetoothDevice.ADDRESS_TYPE_PUBLIC / ADDRESS_TYPE_RANDOM (system API). */
private const val ADDRESS_TYPE_PUBLIC = 0
private const val ADDRESS_TYPE_RANDOM = 1

/**
 * Test option: automatically disconnect the Classic link before scanning.
 *
 * Defaults to `false`, because according to the capture the AirPods advertise as
 * connectable on their RPA specifically **during/after an active Classic connection**
 * or when opening the case lid. Disconnecting can be enabled via
 * `startEnrollment(suspendClassicLink = true)`.
 */
private const val DEFAULT_SUSPEND_CLASSIC_LINK = false

/** Maximum wait time until the Classic link is fully disconnected */
private const val CLASSIC_LINK_TIMEOUT_MS = 3_000L

/** Find My Network (0xFD44) GATT Service UUID */
private val FIND_MY_SERVICE_UUID = UUID.fromString("0000fd44-0000-1000-8000-00805f9b34fb")

/** Characteristic UUID family 4f860001..4f860006 */
private val CHAR_01_UUID = UUID.fromString("4f860001-943b-49ef-bed4-2f730304427a")
private val CHAR_02_UUID = UUID.fromString("4f860002-943b-49ef-bed4-2f730304427a")
private val CHAR_03_UUID = UUID.fromString("4f860003-943b-49ef-bed4-2f730304427a")
private val CHAR_04_UUID = UUID.fromString("4f860004-943b-49ef-bed4-2f730304427a")
private val CHAR_05_UUID = UUID.fromString("4f860005-943b-49ef-bed4-2f730304427a")
private val CHAR_06_UUID = UUID.fromString("4f860006-943b-49ef-bed4-2f730304427a")

/** All characteristics of the 0xFD44 service in order (for the CCCD fallback probe) */
private val FIND_MY_CHARACTERISTIC_UUIDS = listOf(
    CHAR_01_UUID,
    CHAR_02_UUID,
    CHAR_03_UUID,
    CHAR_04_UUID,
    CHAR_05_UUID
)

/** Standard Client Characteristic Configuration Descriptor (CCCD) */
private val CCCD_UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

/** Step 2: 3-byte Initiate Pairing trigger on 4f860001 */
private val INITIATE_PAIRING_CMD = byteArrayOf(0x01, 0x0B, 0x01)

/** Step 5: Configuration writes on 4f860002 (each expects an indication response) */
private val CONFIG_STEP_WRITES: List<ByteArray> = listOf(
    byteArrayOf(0x01, 0x09, 0x02),
    byteArrayOf(0x01, 0x08, 0x02, 0x1D, 0xE2.toByte(), 0xAC.toByte(), 0x4A, 0xBE.toByte(), 0x00, 0x00, 0x00),
    byteArrayOf(0x01, 0x06, 0x02),
    byteArrayOf(0x01, 0x03, 0x02, 0xC0.toByte(), 0x03),
    byteArrayOf(0x01, 0x27, 0x02),
    byteArrayOf(0x01, 0x07, 0x02, 0x02),
    byteArrayOf(0x01, 0x05, 0x02, 0xCA.toByte(), 0xB0.toByte(), 0x08, 0x00, 0x42, 0x00, 0x00, 0x00)
)

enum class EnrollmentMode {
    /** Mode A: Local NIST P-224 {d, P} + 32-byte SK0 without Apple signature */
    UNSIGNED_TEST,
    /** Mode B: Raw captured hex/binary payload; framing and size are validated at runtime. */
    REPLAY_PAYLOAD
}

enum class EnrollmentPhase {
    IDLE,
    SCANNING,
    CONNECTING,
    BONDING,
    MTU_REQUEST,
    SERVICE_DISCOVERY,
    ENABLE_CCCD,
    INITIATE_PAIRING,
    RECEIVING_ATTESTATION,
    SENDING_PAYLOAD,
    WAITING_PAYLOAD_RESPONSE,
    CONFIG_WRITES,
    COMPLETED,
    ERROR
}

enum class EnrollmentOutcome {
    NONE,
    TRANSPORT_FINISHED,
    BEACON_OBSERVED,
    NO_BEACON_OBSERVED,
    SCAN_UNRELIABLE
}

data class EnrollmentState(
    val phase: EnrollmentPhase = EnrollmentPhase.IDLE,
    val statusMessage: String = "Ready",
    val isRunning: Boolean = false,
    val outcome: EnrollmentOutcome = EnrollmentOutcome.NONE,
    val negotiatedMtu: Int? = null,
    val lastResponseSummary: String? = null,
    val errorMessage: String? = null
)

private data class IndicationFragment(
    val characteristicUuid: UUID,
    val value: ByteArray
)

/**
 * Shared singleton holder so state & logs persist across screen navigation.
 */
object FindMyEnrollmentHolder {
    @Volatile
    private var instance: FindMyEnrollmentManager? = null

    fun get(context: Context): FindMyEnrollmentManager {
        return instance ?: synchronized(this) {
            instance ?: FindMyEnrollmentManager(context.applicationContext).also { instance = it }
        }
    }
}

/**
 * Experimental GATT State Machine for Apple Find My Network (0xFD44) AirPods enrollment.
 */
@SuppressLint("MissingPermission")
class FindMyEnrollmentManager(private val context: Context) {

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    private val _state = MutableStateFlow(EnrollmentState())
    val state: StateFlow<EnrollmentState> = _state.asStateFlow()

    private val _log = MutableStateFlow("")
    val log: StateFlow<String> = _log.asStateFlow()

    private var gatt: BluetoothGatt? = null
    private var enrollJob: Job? = null
    private var negotiatedMtu: Int = 23

    /**
     * Serializes **all** GATT operations (descriptor read/write, characteristic write).
     *
     * A BluetoothGatt only executes one operation at a time. Starting a second one anyway
     * causes the stack to respond with ERROR_GATT_WRITE_REQUEST_BUSY (201) – which is
     * exactly why the CONFIG_WRITES step failed in the last run.
     */
    private val gattMutex = Mutex()

    @Volatile
    private var pendingConnectionResult: CancellableContinuation<BluetoothGatt>? = null
    @Volatile
    private var pendingMtuResult: CompletableDeferred<Int>? = null
    @Volatile
    private var pendingServiceDiscovery: CompletableDeferred<Int>? = null
    @Volatile
    private var pendingDescriptorWrite: CompletableDeferred<Int>? = null
    @Volatile
    private var pendingDescriptorRead: CompletableDeferred<Pair<Int, ByteArray?>>? = null
    @Volatile
    private var pendingWriteResult: CompletableDeferred<Int>? = null

    /** Last link state reported by onConnectionStateChange (for reconnect after bonding). */
    @Volatile
    private var lastConnectionState: Int = BluetoothProfile.STATE_DISCONNECTED

    /** Active BroadcastReceiver for ACTION_BOND_STATE_CHANGED. */
    @Volatile
    private var bondReceiver: BroadcastReceiver? = null

    /** Snapshot of the Classic connection so it can be restored after enrollment. */
    @Volatile
    private var classicSnapshot: ClassicLinkSnapshot? = null

    private var indicationChannel = Channel<IndicationFragment>(Channel.UNLIMITED)
    private val queuedIndications = ConcurrentHashMap<UUID, ConcurrentLinkedQueue<IndicationFragment>>()
    private val enrollmentTracePackets = ConcurrentLinkedQueue<EnrollmentTracePacket>()

    private val dateFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    // ──────────────────────────────────── Logging ────────────────────────────────────

    private fun appendLog(msg: String) {
        val timestamp = dateFormat.format(Date())
        val line = "[$timestamp] $msg"
        Log.d(TAG, line)
        _log.update { previous ->
            val combined = if (previous.isEmpty()) line else "$previous\n$line"
            if (combined.length <= MAX_LOG_CHARS) combined else combined.takeLast(MAX_LOG_CHARS)
        }
    }

    private fun logHex(direction: String, label: String, data: ByteArray) {
        val sensitive = data.size > 16 || label.contains("key", ignoreCase = true) ||
            label.contains("payload", ignoreCase = true) ||
            label.contains("attestation", ignoreCase = true) ||
            label.contains("cert", ignoreCase = true) ||
            label.contains("pkt#", ignoreCase = true)
        if (REDACT_SENSITIVE_PAYLOAD_LOGS && sensitive) {
            appendLog("$direction [$label] (${data.size} B, payload redacted)")
        } else {
            appendLog("$direction [$label] (${data.size} B): ${data.toHexSpaced()}")
        }
    }

    private val receivedPacketCounters = ConcurrentHashMap<String, Int>()

    /** Counter for repeated HIGH-priority requests within a single run. */
    @Volatile
    private var slowLinkReprioritizations = 0

    /**
     * Set as soon as the peer terminates the LE connection.
     *
     * No further GATT operation may be started afterwards – otherwise the flow keeps
     * firing onto a closed socket and only produces GATT_PREPARE_QUEUE_FULL (9).
     */
    @Volatile
    private var linkLost = false

    /** AirPods response to the first `01 0B 01` – reference for the state re-check. */
    @Volatile
    private var lastInitResponse: ByteArray? = null

    /** Result of the state re-check for the final summary. */
    @Volatile
    private var reCheckResult: String = "not performed"

    /** Result of the Find My scan for the final summary. */
    @Volatile
    private var findMyAdvertisementFound: Boolean? = null

    @Volatile
    private var findMyScanReliable: Boolean = false

    /** LE addresses that were actually connected during this authorized run. */
    private val enrollmentLeAddresses = ConcurrentHashMap.newKeySet<String>()

    /**
     * Logs incoming indications without plaintext payload. Length and digest allow
     * comparison against a reference run without logging key material.
     */
    private fun logIncomingIndication(uuid: UUID, value: ByteArray) {
        val label = uuid.shortLabel()
        enrollmentTracePackets.add(
            EnrollmentTracePacket(
                direction = EnrollmentTraceDirection.INBOUND,
                characteristic = label,
                valueBytes = value.size
            )
        )
        synchronized(receivedPacketCounters) {
            val next = (receivedPacketCounters[label] ?: 0) + 1
            receivedPacketCounters[label] = next
            logHex("RX←IND", "$label pkt#$next", value)
            appendLog(
                "TRACE INBOUND: char=$label packet=${next} bytes=${value.size} " +
                    "sha256_64=${traceDigest(value)}"
            )
        }
    }

    private fun traceDigest(value: ByteArray): String =
        MessageDigest.getInstance("SHA-256")
            .digest(value)
            .take(8)
            .joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    fun getFullLog(): String = _log.value

    fun clearLog() {
        _log.value = ""
    }

    // ──────────────────────────────── Public API ─────────────────────────────────────

    fun startEnrollment(
        macAddress: String,
        mode: EnrollmentMode,
        customHexPayload: String? = null,
        customBinaryPayload: ByteArray? = null,
        /** When true, exclusively uses assets/replay_payload.bin. */
        useBundledReplayPayload: Boolean = false,
        /** Test option: disconnect Classic link before scanning (default: off). */
        suspendClassicLink: Boolean = DEFAULT_SUSPEND_CLASSIC_LINK
    ) {
        if (_state.value.isRunning) {
            appendLog("⚠ Enrollment is already running")
            return
        }

        val normalizedMac = macAddress.trim().uppercase(Locale.US)
        if (!normalizedMac.matches(Regex("([0-9A-F]{2}:){5}[0-9A-F]{2}"))) {
            val err = "Invalid BLE MAC address: '$macAddress'"
            appendLog("✖ $err")
            _state.value = EnrollmentState(
                phase = EnrollmentPhase.ERROR,
                statusMessage = err,
                isRunning = false,
                errorMessage = err
            )
            return
        }

        val missingPermissions = listOf(
            Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.BLUETOOTH_SCAN
        ).filter {
            ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missingPermissions.isNotEmpty()) {
            val err = "Missing permission(s): ${missingPermissions.joinToString()}"
            appendLog("✖ $err")
            _state.value = EnrollmentState(
                phase = EnrollmentPhase.ERROR,
                statusMessage = err,
                isRunning = false,
                errorMessage = err
            )
            return
        }

        clearLog()
        indicationChannel.close()
        indicationChannel = Channel(Channel.UNLIMITED)
        queuedIndications.clear()

        enrollJob = scope.launch {
            try {
                _state.value = EnrollmentState(
                    phase = EnrollmentPhase.SCANNING,
                    statusMessage = "Scanning for nearby Apple BLE devices (${BLE_SCAN_DURATION_MS / 1000}s scan) …",
                    isRunning = true
                )
                appendLog("════════════════════════════════════════")
                appendLog("Find My Enrollment (Experimental) started")
                appendLog("Mode: $mode | Target: ${redactBluetoothAddress(normalizedMac)}")
                appendLog("════════════════════════════════════════")

                runEnrollmentSequence(
                    macAddress = normalizedMac,
                    mode = mode,
                    customHexPayload = customHexPayload,
                    customBinaryPayload = customBinaryPayload,
                    useBundledReplayPayload = useBundledReplayPayload,
                    suspendClassicLink = suspendClassicLink
                )

                _state.update {
                    it.copy(
                        phase = EnrollmentPhase.COMPLETED,
                        outcome = when {
                            findMyAdvertisementFound == true -> EnrollmentOutcome.BEACON_OBSERVED
                            !findMyScanReliable -> EnrollmentOutcome.SCAN_UNRELIABLE
                            findMyAdvertisementFound == false -> EnrollmentOutcome.NO_BEACON_OBSERVED
                            else -> EnrollmentOutcome.TRANSPORT_FINISHED
                        },
                        statusMessage = "Transport finished; beacon result: " +
                            when {
                                findMyAdvertisementFound == true -> "observed"
                                !findMyScanReliable -> "scan unreliable"
                                findMyAdvertisementFound == false -> "not observed"
                                else -> "unknown"
                            },
                        isRunning = false
                    )
                }
                appendLog("═══ Find My Enrollment finished ═══")
            } catch (e: Exception) {
                val msg = e.message ?: e::class.java.simpleName
                appendLog("✖ ERROR: $msg")
                Log.e(TAG, "Enrollment failed", e)
                _state.update {
                    it.copy(
                        phase = EnrollmentPhase.ERROR,
                        statusMessage = "Error: $msg",
                        isRunning = false,
                        errorMessage = msg
                    )
                }
            } finally {
                try {
                    gatt?.disconnect()
                    gatt?.close()
                } catch (_: Exception) {
                }
                gatt = null

                // Re-establish AAP/Classic connection
                try {
                    restoreClassicLink(classicSnapshot)
                } catch (_: Exception) {
                }
                classicSnapshot = null
            }
        }
    }

    fun cancel() {
        appendLog("▶ Cancelled by user")
        enrollJob?.cancel()
        try {
            gatt?.disconnect()
            gatt?.close()
        } catch (_: Exception) {
        }
        gatt = null

        try {
            restoreClassicLink(classicSnapshot)
        } catch (_: Exception) {
        }
        classicSnapshot = null

        _state.update {
            it.copy(
                phase = EnrollmentPhase.IDLE,
                statusMessage = "Cancelled",
                isRunning = false
            )
        }
    }

    // ──────────────────────────── Main State Machine ─────────────────────────────────

    private suspend fun runEnrollmentSequence(
        macAddress: String,
        mode: EnrollmentMode,
        customHexPayload: String?,
        customBinaryPayload: ByteArray?,
        useBundledReplayPayload: Boolean,
        suspendClassicLink: Boolean
    ) {
        val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        val adapter = btManager.adapter
            ?: throw IllegalStateException("BluetoothAdapter unavailable")
        if (!adapter.isEnabled) {
            throw IllegalStateException("BluetoothAdapter is disabled")
        }

        slowLinkReprioritizations = 0
        linkLost = false
        lastInitResponse = null
        reCheckResult = "not performed"
        findMyAdvertisementFound = null
        findMyScanReliable = false
        enrollmentLeAddresses.clear()
        receivedPacketCounters.clear()

        // ── Step 0a: Optionally disconnect Classic link ───────────────────────────
        if (suspendClassicLink) {
            updatePhase(EnrollmentPhase.BONDING, "Disconnecting Classic connection …")
            classicSnapshot = suspendClassicLink(macAddress)
        } else {
            appendLog(
                "ℹ Classic link remains active (test option off). AirPods often advertise as " +
                    "connectable on their RPA specifically then or when opening the case lid."
            )
        }

        // ── Step 0a: Classic authentication as in the iPhone capture (t = 128 s) ─────
        // Runs 17 s BEFORE the first LE connection there; LibrePods previously skipped it.
        runClassicGapa(macAddress)

        // ── Step 0b: Real BLE scan (5 s, SCAN_MODE_LOW_LATENCY) ──────────────────────
        updatePhase(EnrollmentPhase.SCANNING, "Scanning for nearby Apple BLE devices (${BLE_SCAN_DURATION_MS / 1000}s scan) …")
        val scanResults = scanForAppleBleDevices(excludedAddress = macAddress)

        // Strongest connectable match; prefers one that directly advertises 0xFD44.
        val fd44Candidate = scanResults.firstOrNull { result ->
            result.scanRecord?.serviceUuids?.any { it.uuid == FIND_MY_SERVICE_UUID } == true
        }
        val bestScanResult = fd44Candidate ?: scanResults.firstOrNull()

        if (bestScanResult != null) {
            appendLog(
                "✔ Selected: ${redactBluetoothAddress(bestScanResult.device.address)} " +
                    "(rssi=${bestScanResult.rssi} dBm, type=${deviceTypeName(bestScanResult.device.type)}, " +
                    "fd44=${fd44Candidate != null})"
            )
        } else {
            appendLog(
                "⚠ No connectable Apple advertisement – target is Classic BD_ADDR " +
                    "${redactBluetoothAddress(macAddress)}, which is intentionally NOT used."
            )
        }

        // Candidates exclusively from connectable scan matches (+ fallback RPA).
        // The Classic BD_ADDR and entered Classic MAC never appear here.
        val candidateDevices: List<BluetoothDevice> =
            buildLeCandidates(adapter, scanResults, macAddress)

        if (candidateDevices.isEmpty()) {
            throw IllegalStateException(
                "No connectable LE target found. The Classic BD_ADDR " +
                    "${redactBluetoothAddress(macAddress)} is unusable as an " +
                    "LE target (ADV_NONCONN_IND), and no matching advertisement was " +
                    "found during the scan."
            )
        }

        candidateDevices.forEach { candidate ->
            appendLog(
                "▶ Candidate: ${redactBluetoothAddress(candidate.address)} | " +
                    "type=${deviceTypeName(candidate.type)} | " +
                    "bondState=${bondStateName(candidate.bondState)}"
            )
        }

        // ── Step 1: Connect GATT ──────────────────────────────────────────────────
        // Round 1: direct LE connect (TRANSPORT_LE, autoConnect=false)
        // Round 2: direct connect with TRANSPORT_AUTO
        // Round 3: background connect (autoConnect=true) with extended time window
        updatePhase(EnrollmentPhase.CONNECTING, "Connecting GATT (TRANSPORT_LE) …")
        var gattAttempt: BluetoothGatt? = null
        var deviceAttempt: BluetoothDevice? = null
        var lastConnectError: Exception? = null
        var activeCandidates: List<BluetoothDevice> = candidateDevices
        var usedTransport = BluetoothDevice.TRANSPORT_LE
        var usedAutoConnect = false

        // When the Classic link (A2DP/HFP) to the AirPods is up, they may only advertise
        // non-connectable – in that case an LE connect is physically doomed to fail.
        if (isClassicLinkActive(context, macAddress)) {
            appendLog(
                "ℹ Classic link to ${redactBluetoothAddress(macAddress)} is active. This is not an error – according to the capture, AirPods " +
                    "often advertise as connectable on their RPA specifically then."
            )
        }

        // Give the stack time to finish scan-disable and Filter Accept List updates.
        // Otherwise ColorOS queues createLeConnection behind an Accept List operation
        // ("Deferred until filter accept list has completed") and never sends a CONNECT_IND.
        delay(400)

        connectLoop@ for (round in 1..CONNECT_ATTEMPTS) {
            val transport = if (round == 2) {
                BluetoothDevice.TRANSPORT_AUTO
            } else {
                BluetoothDevice.TRANSPORT_LE
            }
            // Final round: background connect. It waits in the background connection list
            // and triggers as soon as the AirPods advertise as connectable (pairing mode).
            val autoConnect = round == 3
            val roundTimeoutMs =
                if (autoConnect) BACKGROUND_CONNECT_TIMEOUT_MS else CONNECT_TIMEOUT_MS

            if (round == 3) {
                appendLog(
                    "ℹ Round 3 is a background connect (${roundTimeoutMs / 1000}s): put the " +
                        "AirPods into pairing mode NOW (lid open, hold case button ~15 s " +
                        "until the LED flashes white). The connect will trigger automatically " +
                        "as soon as they advertise as connectable."
                )
            }

            if (round > 1) {
                appendLog("↻ Re-scanning before round $round (Apple devices advertise in bursts) …")
                updatePhase(EnrollmentPhase.SCANNING, "Re-scanning before connection round $round …")
                val rescan = scanForAppleBleDevices(
                    scanDurationMs = BLE_RESCAN_DURATION_MS,
                    excludedAddress = macAddress
                )
                if (rescan.isNotEmpty()) {
                    val rebuilt = buildLeCandidates(adapter, rescan, macAddress)
                    if (rebuilt.isNotEmpty()) activeCandidates = rebuilt
                }
                delay(400)
                updatePhase(
                    EnrollmentPhase.CONNECTING,
                    "Connecting GATT (${transportName(transport)}, autoConnect=$autoConnect) …"
                )
            }

            for (candidate in activeCandidates) {
                try {
                    appendLog(
                        "▶ Connection attempt round $round/$CONNECT_ATTEMPTS " +
                            "(${transportName(transport)}, autoConnect=$autoConnect) to " +
                            "${redactBluetoothAddress(candidate.address)} …"
                    )
                    gattAttempt = connectGatt(candidate, transport, autoConnect, roundTimeoutMs)
                    deviceAttempt = candidate
                    usedTransport = transport
                    usedAutoConnect = autoConnect
                    break@connectLoop
                } catch (e: Exception) {
                    lastConnectError = e
                    appendLog(
                        "✖ Connection attempt round $round/$CONNECT_ATTEMPTS failed: ${e.message}"
                    )
                }
            }
        }

        if (gattAttempt == null) {
            appendLog("  ℹ Attempted LE targets (all connectable or fallback RPA):")
            activeCandidates.forEach { candidate ->
                appendLog(
                    "  ℹ ${redactBluetoothAddress(candidate.address)}: " +
                        "type=${deviceTypeName(candidate.type)}, " +
                        "bondState=${bondStateName(candidate.bondState)}"
                )
            }
            appendLog("  ℹ Only non-connectable advertisements seen ⇒ ADV_NONCONN_IND. The controller cannot send CONNECT_IND to them – the stack waits with the Filter Accept List for a connectable advertisement and aborts after timeout.")
            appendLog("  ℹ Confirmed in bluetoothd log: 'set_connectability_state: ARMING → ARMED' followed by silence until 'leConnectionCancelConnect' – no LE_CREATE_CONNECTION.")
            appendLog("  ℹ Fix: put AirPods into pairing mode (lid open, hold case button ~15 s until LED flashes white) while running a background connect (round 3).")
            appendLog("  ℹ Also check: are the AirPods still connected to an iPhone/Mac/iPad? Turn Bluetooth off there.")
        }

        var connectedGatt: BluetoothGatt = gattAttempt
            ?: throw IllegalStateException(
                "No GATT connection possible: ${lastConnectError?.message ?: "unknown error"}"
            )
        val device: BluetoothDevice = deviceAttempt ?: candidateDevices.first()
        gatt = connectedGatt
        enrollmentLeAddresses.add(device.address.uppercase(Locale.US))
        appendLog(
            "✔ GATT connected via ${transportName(usedTransport)} " +
                "(autoConnect=$usedAutoConnect, lastConnectionState=${deviceStateName(lastConnectionState)})"
        )
        // Immediately after link setup: request fast connection interval.
        requestHighPriority(connectedGatt, "immediately after connect")

        // ── Step 1a: Probe – MTU + Service Discovery on the first connection ────────
        // This is exactly what the iPhone does in the capture: connect, MTU, Service
        // Discovery – then disconnect again (Handle 0x004e ends with an Error Response).
        updatePhase(EnrollmentPhase.MTU_REQUEST, "Requesting MTU 517 (probe connection) …")
        var probedService: BluetoothGattService? = probeLink(connectedGatt, "probe connection")

        // ── Step 1b: iPhone pattern – disconnect, reconnect, then LE-bond ───────────
        if (PROBE_RECONNECT_BEFORE_BOND) {
            appendLog(
                "▶ iPhone pattern: disconnect probe connection, reconnect, then LE-bond " +
                    "(capture: Handle 0x004e → 0x0051, SMP before 0xFD44 exchange)."
            )
            try {
                connectedGatt.disconnect()
                connectedGatt.close()
            } catch (_: Exception) {
            }
            // The intentional disconnect sets linkLost – reset it for the new connection.
            linkLost = false
            delay(PROBE_RECONNECT_DELAY_MS)

            connectedGatt = connectGatt(device)
            gatt = connectedGatt
            appendLog("✔ GATT reconnected (2nd connection)")
            requestHighPriority(connectedGatt, "2nd connection")
            probedService = probeLink(connectedGatt, "2nd connection")

            if (!BOND_IN_PROBE_BRANCH) {
                appendLog(
                    "ℹ Bonding skipped in probe path (BOND_IN_PROBE_BRANCH=false): " +
                        "according to the bluetoothd log, createBond(TRANSPORT_LE) still creates a " +
                        "BR/EDR bond (link_key_type=0x7), and SMP pairing does not change the " +
                        "116-byte response."
                )
            } else if (device.bondState != BluetoothDevice.BOND_BONDED) {
                updatePhase(EnrollmentPhase.BONDING, "Bonding (SMP) before 0xFD44 exchange …")
                if (ensureBonded(device)) {
                    appendLog("✔ Bonding/Encryption active (bondState=${bondStateName(device.bondState)})")
                    requestHighPriority(connectedGatt, "after BOND_BONDED")
                } else {
                    appendLog("⚠ Bonding failed – continuing without encryption")
                }
            } else {
                appendLog("✔ Device is already bonded – skipping SMP step")
            }

            // Bonding may renegotiate the link → reconnect if needed.
            if (lastConnectionState != BluetoothProfile.STATE_CONNECTED) {
                appendLog(
                    "ℹ Link disconnected after bonding (${deviceStateName(lastConnectionState)}) – reconnecting …"
                )
                try {
                    connectedGatt.close()
                } catch (_: Exception) {
                }
                linkLost = false
                connectedGatt = connectGatt(device)
                gatt = connectedGatt
                appendLog("✔ GATT reconnected (after bonding)")
                requestHighPriority(connectedGatt, "after bonding reconnect")
                probedService = probeLink(connectedGatt, "after bonding")
            }
        } else if (BOND_BEFORE_ENROLLMENT) {
            updatePhase(EnrollmentPhase.BONDING, "Checking bonding (bondState=${bondStateName(device.bondState)}) …")
            if (ensureBonded(device)) {
                appendLog("✔ Bonding/Encryption active (bondState=${bondStateName(device.bondState)})")
                requestHighPriority(connectedGatt, "immediately after BOND_BONDED")
            } else {
                appendLog("⚠ Device is not bonded – CCCD writes may fail with status=14/5/15")
            }
            if (lastConnectionState != BluetoothProfile.STATE_CONNECTED) {
                appendLog(
                    "ℹ LE link not connected after bonding (${deviceStateName(lastConnectionState)}) – reconnecting …"
                )
                try {
                    connectedGatt.close()
                } catch (_: Exception) {
                }
                linkLost = false
                connectedGatt = connectGatt(device)
                gatt = connectedGatt
                appendLog("✔ GATT reconnected")
                probedService = probeLink(connectedGatt, "after bonding")
            }
        } else {
            appendLog("ℹ Bonding skipped (BOND_BEFORE_ENROLLMENT=false, PROBE_RECONNECT_BEFORE_BOND=false).")
        }

        // ── Step 1c: Resolve service 0xFD44 ───────────────────────────────────────
        val service = probedService
            ?: connectedGatt.getService(FIND_MY_SERVICE_UUID)
            ?: run {
                val found = connectedGatt.services.joinToString { it.uuid.toString() }
                throw IllegalStateException("Service 0xFD44 not found! Discovered services: [$found]")
            }

        appendLog("✔ Service 0xFD44 found (${service.characteristics.size} characteristics):")
        service.characteristics.forEach { c ->
            appendLog("  • ${c.uuid} (instanceId=${c.instanceId}, props=0x${c.properties.toString(16)})")
        }

        val char01 = service.getCharacteristic(CHAR_01_UUID)
            ?: throw IllegalStateException("Characteristic 4f860001-... not found")
        val char02 = service.getCharacteristic(CHAR_02_UUID)

        // ── Step 1d: CCCD read + write on 4f860001 (with fallback probe) ────────────
        updatePhase(EnrollmentPhase.ENABLE_CCCD, "Enabling indications on 4f860001 …")
        val cccdStatus = enableIndications(connectedGatt, char01)
        if (cccdStatus == BluetoothGatt.GATT_SUCCESS) {
            appendLog("✔ CCCD (ENABLE_INDICATION_VALUE) written on 4f860001")
        } else {
            appendLog("✖ CCCD write on 4f860001 failed: status=$cccdStatus (${gattStatusName(cccdStatus)})")
            probeAllCccdWrites(connectedGatt, service)
            throw IllegalStateException(
                "CCCD write on 4f860001 failed (status=$cccdStatus – ${gattStatusName(cccdStatus)})"
            )
        }

        // Step 1e: iPhone pattern – CONNECT_PRIORITY_LIST over AACP, right before the BLE exchange.
        notifyConnectPriorityList(macAddress)

        // Step 2: Initiate Pairing [01 0B 01]
        updatePhase(EnrollmentPhase.INITIATE_PAIRING, "Sending Initiate Pairing [01 0B 01] …")
        logHex("TX→", "4f860001/init", INITIATE_PAIRING_CMD)
        writeCharacteristic(connectedGatt, char01, INITIATE_PAIRING_CMD)
        appendLog("✔ Initiate Pairing sent")

        // Step 3: Receive AirPods initial response / attestation (e.g., 01 0C 01 ...)
        updatePhase(EnrollmentPhase.RECEIVING_ATTESTATION, "Receiving indications from 4f860001 …")
        val firstMessage = receiveReassembledIndication(
            expectedUuid = CHAR_01_UUID,
            firstFragmentTimeoutMs = 10_000,
            interFragmentTimeoutMs = 600
        )
        if (firstMessage != null) {
            logReassembled("4f860001/step3-1", firstMessage)
            analyzeIndicationPayload("Step 3 (Init response)", firstMessage.reassembled)
            // Keep the raw size including the single ATT framing byte for the state re-check;
            // analysis itself continues to use the deframed payload.
            lastInitResponse = firstMessage.rawConcatenated.copyOf()

            // Pre-check: are the AirPods responding properly?
            val initLen = firstMessage.rawConcatenated.size
            if (initLen < EXPECTED_INIT_RESPONSE_MIN_SIZE) {
                appendLog("⚠ The response to 01 0B 01 is unexpectedly short ($initLen B).")
                appendLog(
                    "  ℹ Expected ~116 B of device info (serial numbers + RPA). " +
                        "The actual attestation follows only after the 00 01 F6 block."
                )
            } else {
                appendLog(
                    "✔ Init response received ($initLen B) – matches the iPhone capture " +
                        "(116 B there as well). The attestation follows after the 00 01 F6 block."
                )
            }

            // Some firmware versions push a second multi-fragment attestation block immediately after 01 0C 01
            val followUp = receiveReassembledIndication(
                expectedUuid = CHAR_01_UUID,
                firstFragmentTimeoutMs = 800,
                interFragmentTimeoutMs = 600
            )
            if (followUp != null) {
                logReassembled("4f860001/step3-2", followUp)
                analyzeIndicationPayload("Step 3 (Attestation)", followUp.reassembled)
            }
        } else {
            appendLog("⚠ No indication received within 10 s after 01 0B 01")
        }

        // Step 4: Send Pairing Payload (Mode A or Mode B)
        // From here on, only the actual payload dialog is measured; init/service discovery
        // stay separate so OUTBOUND and INBOUND are not mixed.
        enrollmentTracePackets.clear()
        updatePhase(EnrollmentPhase.SENDING_PAYLOAD, "Sending pairing payload ($mode) …")
        // The AirPods raise the interval back up to ~2 s after the pairing exchange
        // (log: CCCD write 25 ms, but frag#0 then 3619 ms). Request HIGH again before the
        // bulk transfer and give it a moment to take effect.
        requestHighPriority(connectedGatt, "before payload transfer")
        delay(300)
        ensureLinkAlive("SENDING_PAYLOAD")
        var replayCommitTail: ByteArray? = null
        when (mode) {
            EnrollmentMode.UNSIGNED_TEST -> {
                val (initBody, _) = buildUnsignedTestPayloads()

                // Phase 4b now comes from the capture – **no more zero-padding**.
                //
                // This is the actual experiment: 4a carries our own P-224 keys, 4b carries
                // the complete captured block (1,626 B). If the `01 03 01 …` ack still
                // arrives, the binding between 4a and 4b is weak – meaning our own keys can
                // be provisioned. If not, it is strong and the BLE path is ruled out; only
                // CloudKit remains.
                val capturedRaw = run {
                    val packets = resolveReplayPayloadPackets(
                        customHexPayload,
                        customBinaryPayload,
                        useBundledReplayPayload = false
                    )
                    val buf = ByteArray(packets.sumOf { it.size })
                    var off = 0
                    packets.forEach { p -> p.copyInto(buf, off); off += p.size }
                    buf
                }
                val capturedPayload = FindMyReplayPayload.parse(capturedRaw)
                replayCommitTail = capturedPayload.commitTail
                val testBlobBody = capturedPayload.phase4bFramed

                // Phase 4a: Send 00 01 F6 ... block framed with 0x00 / 0x01 fragment byte -> starts with 00 00 01 F6 ...
                val initChunks = chunkPayload(initBody, prefixFraming = true)
                appendLog("Sending Phase-4a block (00 00 01 F6 …, ${initBody.size} B payload in ${initChunks.size} fragment(s)):")
                initChunks.forEachIndexed { idx, chunk ->
                    logHex("TX→", "4f860001/f6#$idx", chunk)
                    writeCharacteristic(connectedGatt, char01, chunk)
                }

                // Wait for AirPods BAA Attestation (~1762 B across fragments starting with 00 01 01 ...)
                updatePhase(EnrollmentPhase.RECEIVING_ATTESTATION, "Waiting for AirPods attestation (after 00 00 01 F6) …")
                val attestationResp = receiveReassembledIndication(
                    expectedUuid = CHAR_01_UUID,
                    firstFragmentTimeoutMs = 10_000,
                    interFragmentTimeoutMs = 700
                )
                if (attestationResp != null) {
                    logReassembled("4f860001/attestation", attestationResp)
                    analyzeIndicationPayload("AirPods Attestation", attestationResp.reassembled)
                } else {
                    appendLog("⚠ No attestation indication after 00 00 01 F6 (timeout)")
                }

                // According to the HCI comparison, the capture 4b block is an inbound device
                // response (1626 B), not an outbound write. The real Apple host sends a
                // separate 1762-B block at this point, which still needs to be generated
                // dynamically. Therefore the 1626-B block is not erroneously sent back.
                appendLog(
                    "⏸ Unsigned test: capture 4b (${testBlobBody.size} B) marked as INBOUND; " +
                        "OUTBOUND block of ${FindMyReplayPayload.REFERENCE_OUTBOUND_PAIRING_BYTES} B is still missing."
                )
            }

            EnrollmentMode.REPLAY_PAYLOAD -> {
                val payloadPackets = resolveReplayPayloadPackets(
                    customHexPayload,
                    customBinaryPayload,
                    useBundledReplayPayload
                )
                // The capture contains TWO framed blocks:
                //   0..277   : Phase-4a  `00 01 F6`  (framing 00 at start, 01 at end)
                //   278..END : Phase-4b  `02 01 04`  (framing 00 at 278, header from 279)
                // In the iPhone flow, an AirPods response arrives between the two. Split at
                // the real block boundary here and wait for the indication in between.
                val raw = ByteArray(payloadPackets.sumOf { it.size })
                var writeOffset = 0
                payloadPackets.forEach { chunk ->
                    chunk.copyInto(raw, writeOffset)
                    writeOffset += chunk.size
                }

                val splitAt = replaySplitIndex(raw)
                if (splitAt <= 0) {
                    throw IllegalArgumentException(
                        "Replay payload does not contain a valid Phase-4b marker 02 01 04"
                    )
                } else {
                    val parsedPayload = FindMyReplayPayload.parse(raw)
                    replayCommitTail = parsedPayload.commitTail
                    val partA = parsedPayload.phase4aFramed
                    val partB = parsedPayload.phase4bFramed
                    appendLog(
                        "ℹ Replay split: profile=${parsedPayload.profile}, " +
                            "Phase-4a=${partA.size} B, Phase-4b=${partB.size} B, " +
                            "tail=${parsedPayload.commitTail?.size ?: 0} B"
                    )

                    // iPhone capture: before Phase 4a, the CCCD is written again
                    // (Handle 0x0014 = 0x0002, t = 155.631 s) – immediately after the
                    // 116-byte response and before the 00 00 01 F6 block.
                    rearmIndications(connectedGatt, char01, "before Phase-4a")

                    sendCapturedBlock(connectedGatt, char01, partA, "4a")
                    ensureLinkAlive("after Phase-4a")

                    updatePhase(
                        EnrollmentPhase.RECEIVING_ATTESTATION,
                        "Waiting for response after replay Phase-4a …"
                    )
                    val partAResp = receiveReassembledIndication(
                        expectedUuid = CHAR_01_UUID,
                        firstFragmentTimeoutMs = 15_000,
                        interFragmentTimeoutMs = 700
                    )
                    if (partAResp != null) {
                        logReassembled("4f860001/replay-4a-resp", partAResp)
                        analyzeIndicationPayload("Replay Phase-4a", partAResp.reassembled)

                        // Crucial check: the AirPods send a 52-byte device ID field in their
                        // attestation (A2 36 04 34 + 52 B). If the same field appears in the
                        // capture payload, the capture belongs to this exact pairing and is
                        // actually reusable.
                        val attestationId = extractDeviceIdentifier(partAResp.reassembled)
                        if (attestationId != null) {
                            if (containsBytes(raw, attestationId)) {
                                appendLog(
                                    "✔ Device ID identical in attestation and payload – " +
                                        "capture matches these exact AirPods."
                                )
                            } else {
                                appendLog(
                                    "⚠ Device ID from attestation does NOT appear in payload – " +
                                        "capture belongs to a different pairing."
                                )
                                appendLog("  Attestation device ID: present, value redacted")
                            }
                        } else {
                            appendLog("ℹ Device ID field (36 04 34 + 52 B) not found in attestation.")
                        }
                    } else {
                        appendLog(
                            "⚠ No response to replay Phase-4a (timeout) – " +
                                "the AirPods do not accept the captured 00 01 F6 block."
                        )
                    }
                    ensureLinkAlive("after replay Phase-4a response")

                    // The 1762 B above are the AirPods response to 4a. Next in the host
                    // flow is the captured 1626-B block as the 4b write.
                    rearmIndications(connectedGatt, char01, "before Phase-4b")
                    sendCapturedBlock(connectedGatt, char01, partB, "4b")
                    appendLog(
                        "✔ Replay Phase-4b sent: ${partB.size} B; " +
                            "waiting for device response."
                    )
                }
            }
        }
        appendLog("✔ Pairing payload completely sent")

        // Wait for attestation / status indication after pairing payload
        updatePhase(EnrollmentPhase.WAITING_PAYLOAD_RESPONSE, "Waiting for response indication after payload …")
        val postPayload1 = receiveReassembledIndication(
            expectedUuid = CHAR_01_UUID,
            firstFragmentTimeoutMs = 20_000,
            interFragmentTimeoutMs = 700
        )
        if (postPayload1 != null) {
            logReassembled("4f860001/post-payload-1", postPayload1)
            analyzeIndicationPayload("Step 4 (Payload response)", postPayload1.reassembled)

            // Check if another indication follows (e.g., error or confirmation)
            val postPayload2 = receiveReassembledIndication(
                expectedUuid = CHAR_01_UUID,
                firstFragmentTimeoutMs = 1_500,
                interFragmentTimeoutMs = 600
            )
            if (postPayload2 != null) {
                logReassembled("4f860001/post-payload-2", postPayload2)
                analyzeIndicationPayload("Step 4 (Follow-up response)", postPayload2.reassembled)
            }
        } else {
            appendLog("⚠ No response indication after pairing payload (timeout)")
        }

        // The iPhone capture tail is not appended in the current iPad asset.
        // For the explicit replay test we therefore use the exact known 7-byte tail and
        // mark it as a fallback. The result remains experimental.
        val commitTailToSend = replayCommitTail ?: if (mode == EnrollmentMode.REPLAY_PAYLOAD) {
            FindMyReplayPayload.COMMIT_TAIL.copyOf()
        } else {
            null
        }
        commitTailToSend?.let { commitTail ->
            updatePhase(
                EnrollmentPhase.WAITING_PAYLOAD_RESPONSE,
                "Sending commit tail …"
            )
            logHex("TX→", "4f860001/commit", commitTail)
            try {
                writeCharacteristic(connectedGatt, char01, commitTail)
                appendLog(
                    if (replayCommitTail != null) {
                        "✔ Capture commit tail sent"
                    } else {
                        "✔ iPhone commit tail fallback sent (7 B)"
                    }
                )
            } catch (e: Exception) {
                appendLog("⚠ Commit tail failed: ${e.message}")
            }
            delay(3_000)
        } ?: appendLog("ℹ No commit tail for this mode – no trailing write sent")

        val traceSummary = FindMyEnrollmentTrace.summarize(enrollmentTracePackets)
        appendLog(
            "Trace pairing dialog: OUT=${traceSummary.outboundValueSizes.joinToString("/")} " +
                "(${traceSummary.outboundBytes} B), IN=${traceSummary.inboundValueSizes.joinToString("/")} " +
                "(${traceSummary.inboundBytes} B)"
        )
        if (!traceSummary.matchesReferencePairingShape) {
            appendLog(
                "⚠ Runtime direction/length structure does not exactly match the two " +
                    "Apple reference captures. This is not proof of a successful enrollment."
            )
        } else {
            appendLog("✔ Direction/length structure matches the Apple reference enrollment")
        }

        // Step 5: Enable indications on all remaining 0xFD44 characteristics
        // (present in the last run: 4f860002, 4f860004, 4f860006).
        // Config writes target 4f860002; the others deliver status/completion indications.
        if (linkLost) {
            appendLog(
                "✖ LE link terminated by peer – skipping CCCD activation and config writes."
            )
        }
        updatePhase(
            EnrollmentPhase.CONFIG_WRITES,
            "Enabling indications on all 0xFD44 characteristics …"
        )
        service.characteristics.forEach { ch ->
            if (ch.uuid == CHAR_01_UUID) return@forEach
            val supportsIndicate =
                ch.properties and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0
            val supportsNotify =
                ch.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0
            if (!supportsIndicate && !supportsNotify) {
                appendLog("ℹ ${ch.uuid.shortLabel()}: no Indicate/Notify property – skipped")
                return@forEach
            }
            val status = enableIndications(connectedGatt, ch)
            appendLog(
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    "✔ Indications enabled on ${ch.uuid.shortLabel()}  " +
                        "[${componentLabel(ch.uuid)}]"
                } else {
                    "⚠ Indications on ${ch.uuid.shortLabel()} failed: " +
                        "status=$status (${gattStatusName(status)})"
                }
            )
        }

        // Step 6: Configuration Writes on 4f860002 (not part of the iPhone flow, see constant)
        if (char02 != null && CONFIG_WRITES_ENABLED) {
            updatePhase(EnrollmentPhase.CONFIG_WRITES, "Configuration writes on 4f860002 …")
            var configFailed = 0
            for ((index, configCmd) in CONFIG_STEP_WRITES.withIndex()) {
                logHex("TX→", "4f860002/cfg#$index", configCmd)
                try {
                    writeCharacteristic(connectedGatt, char02, configCmd)
                } catch (e: Exception) {
                    appendLog("✖ Config #$index failed: ${e.message}")
                    if (isAuthorizationFailure(e)) {
                        appendLog(
                            "  ℹ GATT_INSUFFICIENT_AUTHORIZATION: the AirPods require an " +
                                "authorized connection (authenticated bond). Our LE bond is " +
                                "Just Works (key_type 0x33, without LENC) – so the peer disconnects."
                        )
                        appendLog(
                            "  ℹ These writes are NOT part of the iPhone flow: not a single " +
                                "write goes to Handle 0x0016 (4f860002) there. For evaluation, " +
                                "re-run with CONFIG_WRITES_ENABLED=false."
                        )
                    }
                    appendLog("  ℹ Aborting config writes – tail window will still collect all indications")
                    configFailed = CONFIG_STEP_WRITES.size - index
                    break
                }

                val cfgResp = receiveReassembledIndication(
                    expectedUuid = CHAR_02_UUID,
                    firstFragmentTimeoutMs = 5_000,
                    interFragmentTimeoutMs = 400
                )
                if (cfgResp != null) {
                    logReassembled("4f860002/cfg#$index-resp", cfgResp)
                    analyzeIndicationPayload("Config #$index", cfgResp.reassembled)
                } else {
                    appendLog("⚠ Config #$index: No indication response (timeout)")
                }
            }
            appendLog(
                if (configFailed == 0) "✔ All ${CONFIG_STEP_WRITES.size} config writes completed"
                else "⚠ Config writes aborted with $configFailed error(s)"
            )
        } else if (char02 == null) {
            appendLog("ℹ Characteristic 4f860002 not present on this address (possibly only on rotating address after pairing)")
        } else {
            appendLog(
                "ℹ Configuration writes skipped (CONFIG_WRITES_ENABLED=false) – in the " +
                    "iPhone capture not a single write goes to Handle 0x0016."
            )
        }

        // Step 7: Tail window – collect all incoming indications/notifications.
        // They are already logged in the GATT callback; here any remaining unconsumed
        // packets are drained from the channel and printed as well.
        updatePhase(
            EnrollmentPhase.COMPLETED,
            "Tail window: collecting indications (${INDICATION_TAIL_MS / 1000} s) …"
        )
        val tailFragments = mutableListOf<IndicationFragment>()
        val tailDeadline = SystemClock.elapsedRealtime() + INDICATION_TAIL_MS
        while (true) {
            val remaining = tailDeadline - SystemClock.elapsedRealtime()
            if (remaining <= 0) break
            val fragment = withTimeoutOrNull(remaining) { indicationChannel.receive() } ?: break
            tailFragments.add(fragment)
        }
        appendLog(
            "══ Tail window finished: ${tailFragments.size} additional indication(s) after last write ══"
        )
        tailFragments.forEach { fragment ->
            logHex("RX←TAIL", fragment.characteristicUuid.shortLabel(), fragment.value)
        }
        val totals = synchronized(receivedPacketCounters) { receivedPacketCounters.toMap() }
        if (totals.isEmpty()) {
            appendLog("ℹ No indication/notification was received at all.")
        } else {
            appendLog(
                "ℹ Total received packets: " +
                    totals.entries.joinToString(", ") { "${it.key}=${it.value}" }
            )
        }
        // Step 7b: State re-check – did the behavior of 4f860001 change?
        // This is the only directly measurable feedback on whether the AirPods adopted the
        // enrollment state: an already-paired device responds differently to 01 0B 01 than
        // an unpaired one.
        val initReference = lastInitResponse
        if (!linkLost && initReference != null) {
            appendLog("▶ Re-check: sending [01 0B 01] again and comparing the response …")
            try {
                writeCharacteristic(connectedGatt, char01, INITIATE_PAIRING_CMD)
                val again = receiveReassembledIndication(
                    expectedUuid = CHAR_01_UUID,
                    firstFragmentTimeoutMs = 10_000,
                    interFragmentTimeoutMs = 700
                )
                if (again != null) {
                    logReassembled("4f860001/init-again", again)
                    val againRaw = again.rawConcatenated
                    if (againRaw.contentEquals(initReference)) {
                        reCheckResult = "unchanged (${againRaw.size} B)"
                        appendLog(
                            "ℹ Response unchanged (${againRaw.size} B) – the AirPods report " +
                                "the same state as before enrollment."
                        )
                    } else {
                        reCheckResult = "CHANGED (${initReference.size} B → ${againRaw.size} B)"
                        appendLog(
                            "✔ Response changed (${initReference.size} B → " +
                                "${againRaw.size} B) – the AirPods state is now different!"
                        )
                        logHex("RX←BEFORE", "init", initReference)
                        logHex("RX←AFTER", "init", againRaw)
                    }
                } else {
                    reCheckResult = "no response"
                    appendLog("⚠ Re-check: no response to repeated 01 0B 01")
                }
            } catch (e: Exception) {
                val message = e.message ?: "unknown"
                if (message.contains("status=3 ") || message.contains("WRITE_NOT_PERMITTED")) {
                    // This is not a technical error, but a state change:
                    // the exact same write was permitted before the pairing block.
                    reCheckResult = "write no longer permitted (status=3)"
                    appendLog(
                        "ℹ Re-check: `01 0B 01` is now rejected with GATT_WRITE_NOT_PERMITTED – " +
                            "before the pairing block the same write was permitted. This is a " +
                            "**state change** on the AirPods, not an error."
                    )
                    appendLog(
                        "  ℹ Characteristic 4f860001 is write-protected after the pairing block; " +
                            "a repeat state comparison is no longer possible on this connection."
                    )
                } else {
                    reCheckResult = "failed: $message"
                    appendLog("⚠ Re-check failed: $message")
                }
            }
        }

        // Step 8: Disconnect link so the AirPods advertise freely again, then check
        // whether they broadcast Find My (type 0x12).
        updatePhase(EnrollmentPhase.COMPLETED, "Disconnecting link for Find My verification …")
        try {
            connectedGatt.disconnect()
            connectedGatt.close()
            gatt = null
        } catch (_: Exception) {
        }
        linkLost = false
        delay(2_000)

        updatePhase(
            EnrollmentPhase.COMPLETED,
            "Checking for DULT beacon (${FINDMY_VERIFY_SCAN_MS / 1000} s scan) …"
        )
        findMyAdvertisementFound = scanForFindMyAdvertisement(FINDMY_VERIFY_SCAN_MS)

        // Final summary: the decisive metrics at a glance.
        appendLog("════════════ RESULT ════════════")
        appendLog(
            "  Init response 01 0B 01 : ${lastInitResponse?.size ?: 0} B " +
                "(iPhone reference 116 B)"
        )
        if ((lastInitResponse?.size ?: 0) < EXPECTED_INIT_RESPONSE_MIN_SIZE) {
            appendLog("    → Response unexpectedly short")
        } else {
            appendLog("    → Device info response, as expected (not an error)")
        }
        appendLog("  State re-check         : $reCheckResult")
        appendLog(
            "  DULT beacon (0xFCB2)   : " +
                when (findMyAdvertisementFound) {
                    true ->
                        "FOUND (Apple network) – transient: only a few minutes after " +
                            "enrollment, then permanently gone"
                    false -> "not in scan window – either already expired or missed"
                    null -> "skipped"
                }
        )
        appendLog("══════════════════════════════════")

        appendLog("✔ Enrollment sequence finished")
    }

    // ────────────────────────── Mode A & Mode B Payloads ─────────────────────────────

    /**
     * Mode A: Generate local NIST P-224 {d, P} + 32-byte SK0 and assemble:
     *  1) the 276-byte 00 01 F6 ... initiation body (with 0x00/0x01 framing -> starts with 00 00 01 F6 ...)
     *  2) the ~1914-byte unsigned 02 01 04 ... pairing body (with 0x00/0x01 framing -> starts with 00 02 01 04 ...)
     *
     * Uses pure BigInteger EC arithmetic over FIPS 186-4 secp224r1 so it never fails on Android
     * builds where Conscrypt/BoringSSL removed secp224r1 from KeyPairGenerator.
     */
    private fun buildUnsignedTestPayloads(): Pair<ByteArray, ByteArray> {
        appendLog("Generating local NIST P-224 key pair {d, P} & 32-byte SK0 …")

        val keyPair = NistP224.generateKeyPair()
        val sk0 = ByteArray(32).also { SecureRandom().nextBytes(it) }

        logHex("KEY", "P-224 d (priv, 28B)", keyPair.privateD)
        logHex("KEY", "P-224 P (uncompressed 04||X||Y, 57B)", keyPair.publicUncompressed)
        logHex("KEY", "SK0 (32B)", sk0)

        // 1) 00 01 F6 ... initiation body (276 B -> 278 B framed across 2 fragments at MTU 247)
        val initOut = ByteArrayOutputStream()
        initOut.write(byteArrayOf(0x00, 0x01, 0xF6.toByte()))
        initOut.write(keyPair.publicXY)
        initOut.write(sk0)
        val initRemaining = 276 - initOut.size()
        if (initRemaining > 0) {
            initOut.write(ByteArray(initRemaining))
        }
        val initBody = initOut.toByteArray()

        // 2) ~1914-byte unsigned pairing body (02 01 04 ... without Apple BAA signature)
        val blobOut = ByteArrayOutputStream()
        blobOut.write(byteArrayOf(0x02, 0x01, 0x04))
        blobOut.write(keyPair.publicXY)
        blobOut.write(sk0)
        val blobRemaining = 1914 - blobOut.size()
        if (blobRemaining > 0) {
            blobOut.write(ByteArray(blobRemaining))
        }
        val testBlobBody = blobOut.toByteArray()

        appendLog("✔ Unsigned test payloads built: init=${initBody.size} B, blob=${testBlobBody.size} B")
        return initBody to testBlobBody
    }

    /**
     * Mode B: Resolve replay payload from custom hex input, picked binary, or assets/.
     * The returned entries are concatenated later; source ATT boundaries are preserved until
     * the capture parser restores the original 244-byte values.
     */
    private fun resolveReplayPayloadPackets(
        customHexPayload: String?,
        customBinaryPayload: ByteArray?,
        useBundledReplayPayload: Boolean
    ): List<ByteArray> {
        if (useBundledReplayPayload) {
            val data = context.assets.open("replay_payload.bin").use { it.readBytes() }
            appendLog("✔ Using bundled replay payload assets/replay_payload.bin (${data.size} bytes)")
            describeReplayPayload(data)
            return listOf(data)
        }

        if (customBinaryPayload != null && customBinaryPayload.isNotEmpty()) {
            appendLog("✔ Using selected binary file (${customBinaryPayload.size} bytes)")
            return listOf(customBinaryPayload.copyOf())
        }

        if (!customHexPayload.isNullOrBlank()) {
            val lines = customHexPayload.lines()
                .map { it.trim() }
                .filter { it.isNotEmpty() && !it.startsWith("#") && !it.startsWith("//") }

            if (lines.size > 1) {
                appendLog("✔ Using ${lines.size} manual hex packets from input field")
                return lines.map { line -> parseHexString(line) }
            } else {
                val raw = parseHexString(customHexPayload)
                appendLog("✔ Using custom hex payload (${raw.size} bytes)")
                return listOf(raw)
            }
        }

        // Try assets/ binary & hex files
        val binCandidates = listOf(
            "replay_payload.bin",
            "findmy_enrollment_payload.bin",
            "findmy_replay.bin",
            "enrollment_payload.bin"
        )
        for (name in binCandidates) {
            try {
                val data = context.assets.open(name).use { it.readBytes() }
                appendLog("✔ Loaded replay payload from assets/$name (${data.size} bytes)")
                describeReplayPayload(data)
                return listOf(data)
            } catch (_: Exception) {
            }
        }

        val hexCandidates = listOf(
            "replay_payload.hex",
            "findmy_enrollment_payload.hex",
            "findmy_replay.hex",
            "enrollment_payload.hex"
        )
        for (name in hexCandidates) {
            try {
                val text = context.assets.open(name).bufferedReader().use { it.readText() }
                val lines = text.lines()
                    .map { it.trim() }
                    .filter { it.isNotEmpty() && !it.startsWith("#") }
                appendLog("✔ Loaded replay payload from assets/$name (${lines.size} line(s))")
                return if (lines.size > 1) {
                    lines.map { parseHexString(it) }
                } else {
                    listOf(parseHexString(text))
                }
            } catch (_: Exception) {
            }
        }

        throw IllegalStateException(
            "No replay payload available! Please enter a hex payload, pick a file, or " +
                "place assets/replay_payload.bin (.hex)."
        )
    }

    /**
     * Effective ATT payload size per write: negotiated MTU minus 3-byte ATT header,
     * capped at the BLE maximum of 512 bytes and never below 20 bytes.
     */
    private fun effectiveAttPayloadSize(): Int = (negotiatedMtu - 3).coerceIn(20, MAX_ATT_PAYLOAD)

    /**
     * Extracts the 52-byte device ID field from **the AirPods attestation**.
     *
     * In the attestation it is wrapped as `A2 36 04 34` + 52 bytes, whereas in the iPhone
     * payload it appears as `BF 87 68 36 04 34` + 52 bytes (Apple extension 1.2.840.113635.100.8.3).
     * Only `36 04 34` is shared – so the value is extracted from the attestation and then
     * searched as a whole inside the payload.
     */
    private fun extractDeviceIdentifier(attestation: ByteArray): ByteArray? {
        val marker = byteArrayOf(0x36, 0x04, 0x34)
        val candidates = findAllOccurrences(attestation, marker)
        for (index in candidates) {
            val start = index + marker.size
            if (start + 52 > attestation.size) continue
            val value = attestation.copyOfRange(start, start + 52)
            // Sanity check: a device ID is never all zeros.
            if (value.any { it != 0.toByte() }) return value
        }
        return null
    }

    /**
     * Returns the byte offset where the Phase-4b block starts in the replay payload.
     *
     * The `02 01 04` header sits at offset 279; directly before it is the 0x00 framing byte
     * of the first fragment, so Phase-4b starts at 278 and Phase-4a ends at 277.
     *
     * @return Offset of the Phase-4b block start, or -1 if no marker is present.
     */
    private fun replaySplitIndex(data: ByteArray): Int {
        val marker = findAllOccurrences(data, byteArrayOf(0x02, 0x01, 0x04)).firstOrNull()
            ?: return -1
        return if (marker > 0) marker - 1 else -1
    }

    /**
     * Writes `0x0002` (Indication) to the CCCD of `4f860001` again.
     *
     * In the capture, the iPhone does this **three times**, each before a separate block:
     * ```text
     * t = 155.502  CCCD 0x0014 = 0x0002   before `01 0b 01`
     * t = 155.631  CCCD 0x0014 = 0x0002   before Phase-4a
     * t = 161.783  CCCD 0x0014 = 0x0002   before Phase-4b
     * ```
     * The value is always identical (`0x0002` = Indication, not Notification). Our
     * implementation previously set it only once – this re-arm makes the sequence
     * byte-exact. Errors are only logged, not thrown: functionally, indications are
     * already enabled at this point.
     */
    private suspend fun rearmIndications(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        label: String
    ) {
        val status = try {
            enableIndications(gatt, characteristic)
        } catch (e: Exception) {
            appendLog("  ℹ CCCD re-arm ($label) failed: ${e.message}")
            return
        }
        appendLog(
            if (status == BluetoothGatt.GATT_SUCCESS)
                "  ✔ CCCD re-enabled ($label, 0x0002)"
            else
                "  ℹ CCCD re-arm ($label): status=$status (${gattStatusName(status)})"
        )
    }

    /** Sends a captured block using the original 244-byte ATT value boundaries. */
    private suspend fun sendCapturedBlock(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        block: ByteArray,
        label: String
    ) {
        check(effectiveAttPayloadSize() >= REPLAY_ATT_VALUE_BYTES) {
            "Replay requires MTU 247 (at least $REPLAY_ATT_VALUE_BYTES ATT payload bytes), " +
                "currently only ${effectiveAttPayloadSize()} available"
        }
        val fragments = FindMyReplayPayload.fragment(block, REPLAY_ATT_VALUE_BYTES)
        appendLog(
            "Sending capture block [$label], ${block.size} B in ${fragments.size} " +
                "original ATT fragment(s): ${fragments.joinToString { it.size.toString() }} B"
        )
        fragments.forEachIndexed { index, fragment ->
            logHex("TX→", "4f860001/$label#$index", fragment)
            writeCharacteristic(gatt, characteristic, fragment)
        }
    }

    /** Replay-4b stays fragmented identically to the selected capture. */
    private suspend fun sendReplayPhase4b(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        block: ByteArray
    ) = sendCapturedBlock(gatt, characteristic, block, "4b")

    /** Splits [data] into ATT writes matching the MTU and logs each fragment. */
    private suspend fun sendPayloadChunks(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        data: ByteArray,
        label: String
    ) {
        val chunks = chunkPayload(data)
        appendLog(
            "Sending ${chunks.size} ATT fragment(s) [$label], ${data.size} B " +
                "(MTU=$negotiatedMtu → max ${effectiveAttPayloadSize()} B):"
        )
        chunks.forEachIndexed { idx, chunk ->
            logHex("TX→", "4f860001/$label#$idx", chunk)
            writeCharacteristic(gatt, characteristic, chunk)
        }
    }

    /** Finds all occurrences of [pattern] in [data]. */
    private fun findAllOccurrences(data: ByteArray, pattern: ByteArray): List<Int> {
        if (pattern.isEmpty() || data.size < pattern.size) return emptyList()
        val hits = mutableListOf<Int>()
        for (i in 0..(data.size - pattern.size)) {
            var match = true
            for (j in pattern.indices) {
                if (data[i + j] != pattern[j]) {
                    match = false
                    break
                }
            }
            if (match) hits.add(i)
        }
        return hits
    }

    /** Returns all ASCII strings (>= [minLen]) along with their offsets. */
    private fun asciiStringsIn(data: ByteArray, minLen: Int = 8): List<Pair<Int, String>> {
        val out = mutableListOf<Pair<Int, String>>()
        val sb = StringBuilder()
        var start = 0
        for (i in data.indices) {
            val c = data[i].toInt() and 0xFF
            if (c in 0x20..0x7E) {
                if (sb.isEmpty()) start = i
                sb.append(c.toChar())
            } else {
                if (sb.length >= minLen) out.add(start to sb.toString())
                sb.setLength(0)
            }
        }
        if (sb.length >= minLen) out.add(start to sb.toString())
        return out
    }

    /**
     * Documents the structure of the replay payload without logging its contents.
     * The bundled file is an iPad-style capture with 278 B Phase 4a and 1626 B Phase 4b.
     * An iPhone capture may additionally include the 7-B tail.
     *
     * Important: the 4b block contains Apple-signed material. It must not be mixed with
     * unrelated keys or nonces; doing so invalidates the signature.
     */
    private fun describeReplayPayload(data: ByteArray) {
        appendLog("══ Replay payload structure (${data.size} B) ══")
        appendLog(
            "  Content redacted; non-zero: first=${data.indexOfFirst { it != 0.toByte() }}, " +
                "last=${data.indexOfLast { it != 0.toByte() }}"
        )
        // The fourth byte of the 4a block is **not** constant: in the iPhone capture it was
        // `F6`, in the Dec 4 iPad capture `27`. Only the first three bytes are fixed.
        // Previously this checked exact `00 01 F6`, causing the check to fail on every newer
        // payload ("Phase-4a (00 01 F6): not found") even though the block was present.
        listOf(
            byteArrayOf(0x00, 0x00, 0x01) to "Phase-4a (00 00 01 XX)",
            byteArrayOf(0x02, 0x01, 0x04) to "Phase-4b (02 01 04)"
        ).forEach { (sig, label) ->
            val hits = findAllOccurrences(data, sig)
            appendLog("  $label: ${if (hits.isEmpty()) "not found" else "offset " + hits.joinToString()}")
        }
        val derOffsets = findAllOccurrences(data, byteArrayOf(0x30, 0x82.toByte()))
        appendLog("  X.509/DER sequences (30 82): ${if (derOffsets.isEmpty()) "none" else derOffsets.joinToString()}")
        appendLog("  ASCII strings: redacted")
        logCertificateValidity(data)
    }

    /**
     * Reads the `UTCTime` validity windows of the X.509 chain embedded in the payload
     * (ASN.1 tag `17 0D`, 13 ASCII chars `YYMMDDHHMMSSZ`) and compares them against
     * system time.
     *
     * Validity depends on capture and time. Concrete certificate data is not written to the
     * log; only the status of the earliest expiration timestamp is evaluated.
     */
    private fun logCertificateValidity(data: ByteArray) {
        val dates = mutableListOf<String>()
        for (i in 0..(data.size - 15)) {
            if (data[i] != 0x17.toByte() || data[i + 1] != 0x0D.toByte()) continue
            val raw = String(data, i + 2, 13, Charsets.US_ASCII)
            if (!raw.matches(Regex("\\d{12}Z"))) continue
            dates += raw
        }
        if (dates.isEmpty()) {
            appendLog("  ℹ No UTCTime validity timestamps found in payload")
            return
        }

        val now = System.currentTimeMillis()
        val format = java.text.SimpleDateFormat("yyMMddHHmmss'Z'", java.util.Locale.US).apply {
            timeZone = java.util.TimeZone.getTimeZone("UTC")
        }
        val readableFormat = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss'Z'", java.util.Locale.US)
            .apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }

        appendLog("  X.509 validity timestamps in payload (UTC):")
        dates.forEach { value ->
            val millis = runCatching { format.parse(value)?.time }.getOrNull()
            appendLog("    ${if (millis != null) readableFormat.format(java.util.Date(millis)) else value}")
        }

        // A chain is only valid until the **earliest notAfter**.
        //
        // The extracted timestamps appear in DER order: per certificate, notBefore first,
        // then notAfter. Therefore they are evaluated in pairs and only odd indices
        // (notAfter) are considered – calling `min()` over all values previously picked up
        // the Root CA's notBefore (2017) and reported "expired 3511 days ago".
        val parsed = dates.mapNotNull { runCatching { format.parse(it)?.time }.getOrNull() }
        val notAfter = parsed.filterIndexed { index, _ -> index % 2 == 1 }
        val newest = (if (notAfter.isNotEmpty()) notAfter else parsed).minOrNull()
        if (newest == null) return

        if (newest < now) {
            val daysAgo = (now - newest) / 86_400_000L
            appendLog("  ✖ EXPIRED: the certificate chain in the payload expired $daysAgo day(s) ago.")
            appendLog(
                "    The AirPods will inevitably reject the payload because of this – regardless of " +
                    "how accurately it is transmitted."
            )
            appendLog("    Workaround: use a fresh capture (Sub CA is only valid for ~3 days).")
        } else {
            appendLog("  ✔ Payload chain still valid (~${(newest - now) / 3_600_000L} h remaining)")
        }
    }

    /**
     * Automatically chunks payloads larger than (negotiatedMtu - 3) into ATT Write Requests.
     * When [prefixFraming] is true, prepends 0x00 on continuation chunks and 0x01 on the final chunk.
     */
    private fun chunkPayload(data: ByteArray, prefixFraming: Boolean = false): List<ByteArray> {
        val maxAttPayload = effectiveAttPayloadSize()
        if (!prefixFraming) {
            if (data.size <= maxAttPayload) return listOf(data)
            val chunks = mutableListOf<ByteArray>()
            var offset = 0
            while (offset < data.size) {
                val end = minOf(offset + maxAttPayload, data.size)
                chunks.add(data.copyOfRange(offset, end))
                offset = end
            }
            return chunks
        }

        val bodyPerChunk = (maxAttPayload - 1).coerceAtLeast(19)
        val chunks = mutableListOf<ByteArray>()
        var offset = 0
        while (offset < data.size) {
            val end = minOf(offset + bodyPerChunk, data.size)
            val isLast = end >= data.size
            val prefix: Byte = if (isLast) 0x01 else 0x00
            val chunk = ByteArray(1 + (end - offset))
            chunk[0] = prefix
            System.arraycopy(data, offset, chunk, 1, end - offset)
            chunks.add(chunk)
            offset = end
        }
        return chunks
    }

    // ────────────────────────── Indication Reassembly ────────────────────────────────

    private data class ReassembledMessage(
        val fragments: List<ByteArray>,
        val rawConcatenated: ByteArray,
        val reassembled: ByteArray,
        /** Characteristic through which the message arrived (Case / Left / Right bud). */
        val sourceUuid: UUID? = null
    )

    /**
     * Receives one logical indication message (single or multi-fragment) for [expectedUuid].
     * Logs every individual fragment as it arrives, then returns both raw & reassembled bytes.
     *
     * Protocol framing observed in TShark/PKLG:
     *   Byte 0 = 0x00 -> continuation / more fragments follow
     *   Byte 0 = 0x01 -> final (or single) fragment
     */
    private suspend fun receiveReassembledIndication(
        expectedUuid: UUID?,
        firstFragmentTimeoutMs: Long,
        interFragmentTimeoutMs: Long
    ): ReassembledMessage? {
        val fragments = mutableListOf<ByteArray>()
        val rawOut = ByteArrayOutputStream()
        val strippedOut = ByteArrayOutputStream()

        // Wait for first fragment
        val firstFragment = waitForFragment(expectedUuid, firstFragmentTimeoutMs) ?: return null
        val sourceUuid = firstFragment.characteristicUuid
        val first = firstFragment.value
        fragments.add(first)
        rawOut.write(first)
        if (first.size > 1 && (first[0] == 0x00.toByte() || first[0] == 0x01.toByte())) {
            strippedOut.write(first, 1, first.size - 1)
        } else {
            strippedOut.write(first)
        }

        // If byte 0 == 0x00, expect continuation fragments until byte 0 == 0x01 or idle timeout
        var moreExpected = first.isNotEmpty() && first[0] == 0x00.toByte()
        var fragIdx = 1

        while (true) {
            val waitMs = if (moreExpected) firstFragmentTimeoutMs else interFragmentTimeoutMs
            val next = waitForFragment(sourceUuid, waitMs)?.value ?: break
            fragments.add(next)
            rawOut.write(next)
            // Strip 1-byte continuation header (0x00 / 0x01) on fragments 1..N for clean DER/TLV inspection
            if (next.size > 1 && (next[0] == 0x00.toByte() || next[0] == 0x01.toByte())) {
                strippedOut.write(next, 1, next.size - 1)
            } else {
                strippedOut.write(next)
            }
            fragIdx++

            if (next.isNotEmpty() && next[0] == 0x01.toByte()) {
                // Final fragment reached
                break
            }
            moreExpected = next.isNotEmpty() && next[0] == 0x00.toByte()
        }

        return ReassembledMessage(
            fragments = fragments,
            rawConcatenated = rawOut.toByteArray(),
            reassembled = strippedOut.toByteArray(),
            sourceUuid = sourceUuid
        )
    }

    /**
     * Waits for the next indication fragment.
     *
     * `expectedUuid == null` accepts **all** 0xFD44 characteristics – necessary because each
     * component (Case, Left bud, Right bud) delivers its response on its own characteristic,
     * and we would otherwise drop them.
     */
    private suspend fun waitForFragment(expectedUuid: UUID?, timeoutMs: Long): IndicationFragment? {
        return withTimeoutOrNull(timeoutMs) {
            while (!linkLost) {
                if (expectedUuid != null) {
                    queuedIndications[expectedUuid]?.poll()?.let {
                        return@withTimeoutOrNull it
                    }
                }

                // Poll briefly so a peer disconnect is detected immediately instead of
                // waiting out the full timeout.
                val item = withTimeoutOrNull(200) { indicationChannel.receive() } ?: continue
                if (expectedUuid == null || item.characteristicUuid == expectedUuid) {
                    return@withTimeoutOrNull item
                }

                // Responses from other characteristics are preserved for their next consumer.
                queuedIndications
                    .computeIfAbsent(item.characteristicUuid) { ConcurrentLinkedQueue() }
                    .add(item)
            }
            null
        }
    }

    /** Aborts the flow immediately if the peer has terminated the connection. */
    private fun ensureLinkAlive(step: String) {
        if (!linkLost) return
        throw IllegalStateException(
            "LE link was terminated by peer (status=19 GATT_CONN_TERMINATE_PEER_USER) – " +
                "'$step' will not be executed. The AirPods rejected the sent payload."
        )
    }

    private fun logReassembled(label: String, msg: ReassembledMessage) {
        appendLog(
            "══ Reassembled indication [$label]: " +
                "${msg.fragments.size} fragment(s), raw=${msg.rawConcatenated.size} B, " +
                "payload=${msg.reassembled.size} B ══"
        )
        logHex("RX←FULL-RAW", label, msg.rawConcatenated)
        if (!msg.reassembled.contentEquals(msg.rawConcatenated)) {
            logHex("RX←FULL-DEFRAMED", label, msg.reassembled)
        }
    }

    private fun analyzeIndicationPayload(contextLabel: String, data: ByteArray) {
        if (data.isEmpty()) return
        val header = data.take(minOf(4, data.size)).toByteArray().toHexSpaced()
        val hasDerCert = containsBytes(data, byteArrayOf(0x30, 0x82.toByte()))

        val summary = buildString {
            append("$contextLabel: Header=[$header], Len=${data.size}B")
            if (hasDerCert) append(", ASN.1/DER detected; text redacted")
        }
        appendLog("ℹ Analysis: $summary")
        // Which component is responding? The attestation trailer contains the name
        // (in log: … 41 00 02 43 61 73 65 → "Case"). Important because the Find My identity
        // may be bound to the buds rather than the case.
        val component = listOf("Case", "Left", "Right", "AirPods")
            .firstOrNull { containsBytes(data, it.toByteArray()) }
        if (component != null) {
            appendLog("  Component: $component")
        }
        _state.update { it.copy(lastResponseSummary = summary) }
    }

    // ──────────────────── Classic link (AAP) disconnect & restore ────────────────────

    /**
     * State of the Classic connection before enrollment so it can be restored afterwards.
     */
    private class ClassicLinkSnapshot(
        val appleDevice: AppleDevice?,
        val wasConnected: Boolean
    )

    /** Looks up the [AppleDevice] for [macAddress] in LibrePodsService's device registry. */
    private fun findAppleDevice(macAddress: String): AppleDevice? =
        LibrePodsService.instance?.devices?.value
            ?.values
            ?.filterIsInstance<AppleDevice>()
            ?.firstOrNull { it.macAddress.value.equals(macAddress, ignoreCase = true) }

    /**
     * Connects the AACP socket if it is closed. Returns the AppleDevice or `null`.
     */
    private suspend fun ensureAacpConnected(macAddress: String, step: String): AppleDevice? {
        val appleDevice = findAppleDevice(macAddress)
        if (appleDevice == null) {
            appendLog(
                "  ℹ No AppleDevice in LibrePodsService – cannot send $step " +
                    "(is the Classic link not running through LibrePods?)"
            )
            return null
        }
        try {
            appleDevice.aacp.connect()
        } catch (e: Exception) {
            appendLog("  ⚠ AACP connect() failed: ${e.message}")
            return null
        }
        return appleDevice
    }

    /**
     * Executes Classic authentication from the iPhone capture (`0x0026` + `0x002c`).
     *
     * In the capture (t = 128.192–128.946 s), this sequence runs **17 seconds before** the
     * first LE connection. LibrePods previously skipped it; whether it is a prerequisite for
     * BLE enrollment is still open.
     *
     * Important: GAPA authenticates the **accessory to the host** (the AirPods sign the
     * phone's nonce) — i.e., the opposite direction of the BAA step.
     */
    private suspend fun runClassicGapa(macAddress: String) {
        appendLog("▶ [GAPA] Classic authentication (0x0026 + 0x002c) …")
        val appleDevice = ensureAacpConnected(macAddress, "GAPA") ?: return

        // IMPORTANT: connect() starts sendDelayedInitPackets() – handshake, capabilities,
        // notification registration, country code, magic keys, and CONNECT_PRIORITY_LIST,
        // spaced 200 ms apart. Before that completes, the AirPods process nothing: a 0x0026
        // in the middle of that sequence is silently ignored. Wait first.
        appendLog("  ⏳ Waiting for AACP handshake (init sequence) …")
        delay(AACP_INIT_SETTLE_MS)

        val sent = appleDevice.aacp.sendCertificatesRequest()
        appendLog(
            if (sent) "  ✔ CERTIFICATES_REQUEST (0x0026) sent"
            else "  ⚠ CERTIFICATES_REQUEST (0x0026) failed"
        )
        // Without a Classic connection the rest is pointless: the LE part would connect to
        // some random device and then fail with "Service 0xFD44 missing" — which is exactly
        // what happened in an unrelated test run and cost 36 s of timeouts.
        // Previously this only did `return`; the caller kept going to the scan anyway.
        check(sent) {
            "Classic AACP unavailable (0x0026 failed) – enrollment aborted. " +
                "Check whether the AirPods are connected to Android."
        }

        // In the capture, the AirPods respond after 55 ms with the first certificates.
        delay(CERTIFICATES_WAIT_MS)
        val certs = appleDevice.aacp.gapaCertificates
        if (certs.isEmpty()) {
            appendLog("  ⚠ No certificate chain received – skipping GAPA")
            return
        }
        certs.forEach { (name, der) ->
            appendLog("  ✔ Certificate [$name]: ${der.size} B")
        }

        val nonce = ByteArray(32).also { java.security.SecureRandom().nextBytes(it) }
        val challenged = appleDevice.aacp.sendGapaChallenge(nonce)
        appendLog(
            if (challenged) "  ✔ GAPA_CHALLENGE (0x002c) sent with nonce"
            else "  ⚠ GAPA_CHALLENGE (0x002c) failed"
        )
        if (!challenged) return

        // In the capture, the AirPods respond with the signature after 526 ms.
        delay(1_200)
        appendLog("  ℹ GAPA verification: ${appleDevice.aacp.gapaVerification ?: "no response"}")
    }

    /**
     * Sends AACP opcode `0x0014` (`CONNECT_PRIORITY_LIST`) over the existing Classic/AAP link.
     *
     * From the iPhone capture: this packet goes out **in the middle of the Find My window**
     * (t = 150.225 s, while the BLE exchange runs between 149.5 and 152.6 s) — not during
     * AACP connection setup. Therefore the call lives here rather than in
     * `AACPManager.sendDelayedInitPackets`.
     */
    private suspend fun notifyConnectPriorityList(macAddress: String) {
        val appleDevice = findAppleDevice(macAddress)
        if (appleDevice == null) {
            appendLog(
                "  ℹ No AppleDevice in LibrePodsService – cannot send CONNECT_PRIORITY_LIST (0x0014) " +
                    "(is the Classic link not running through LibrePods?)"
            )
            return
        }

        val localMac = withContext(Dispatchers.IO) { LocalBluetoothAddress.get(context) }
        if (localMac == null) {
            appendLog(
                "  ⚠ Local BT address unavailable (LOCAL_MAC_ADDRESS missing, su fallback " +
                    "unsuccessful) – skipping CONNECT_PRIORITY_LIST (0x0014)"
            )
            return
        }

        val macs = listOf(localMac)

        fun trySend(): Boolean = try {
            appleDevice.aacp.sendConnectPriorityList(macs)
        } catch (e: Exception) {
            appendLog("  ⚠ CONNECT_PRIORITY_LIST (0x0014) failed: ${e.message}")
            false
        }

        var sent = trySend()

        // The AACP socket is often closed even though the AppleDevice is known
        // (LibrePods only opens it on demand). Open it here and retry — in the iPhone
        // capture, the Classic/AAP link stays open during the BLE session.
        if (!sent) {
            appendLog(
                "  ℹ AACP socket is closed – establishing Classic/AAP connection and retrying …"
            )
            val opened = try {
                appleDevice.aacp.connect()
            } catch (e: Exception) {
                appendLog("  ⚠ AACP connect() failed: ${e.message}")
                false
            }
            if (opened) {
                // sendDelayedInitPackets() sends handshake, capabilities, notification
                // registration, country code, and magic keys first – afterwards the AirPods
                // are ready for 0x0014.
                delay(2_000)
                sent = trySend()
            } else {
                appendLog("  ⚠ Could not establish Classic/AAP connection")
            }
        }

        appendLog(
            if (sent) "  ✔ AACP CONNECT_PRIORITY_LIST (0x0014) sent: $macs"
            else "  ⚠ AACP CONNECT_PRIORITY_LIST (0x0014) not sent (AACP socket disconnected?)"
        )
    }

    /**
     * Disconnects the Classic connection (AAP L2CAP + ACL) to the AirPods.
     *
     * As long as a Classic link is active, AirPods only broadcast a non-connectable
     * Proximity advertisement – making an LE connect impossible. Only after disconnecting
     * (or in pairing mode) does the advertisement become connectable.
     *
     * @return Snapshot from which [restoreClassicLink] can restore the connection.
     */
    private suspend fun suspendClassicLink(macAddress: String): ClassicLinkSnapshot {
        val appleDevice = findAppleDevice(macAddress)
        val wasConnected = appleDevice?.connectionState?.value == ConnectionState.CONNECTED

        appendLog(
            "▶ [CLASSIC] Disconnecting Classic link to $macAddress " +
                "(AppleDevice=${appleDevice != null}, state=${appleDevice?.connectionState?.value})"
        )

        if (appleDevice == null) {
            appendLog("  ℹ No AppleDevice in LibrePodsService – no AAP link to disconnect")
        } else {
            try {
                appleDevice.disconnect()
                appendLog("  ✔ disconnect() executed (AAP socket + ACL)")
            } catch (e: Exception) {
                appendLog("  ⚠ disconnect() failed: ${e.message}")
            }
        }

        // Wait until the ACL link (A2DP/HFP) is actually gone
        val dropped = withTimeoutOrNull(CLASSIC_LINK_TIMEOUT_MS) {
            while (isClassicLinkActive(context, macAddress)) {
                delay(150)
            }
            true
        } ?: false

        appendLog(
            if (dropped) {
                "  ✔ Classic link is gone – AirPods should now advertise as connectable"
            } else {
                "  ⚠ Classic link still active after ${CLASSIC_LINK_TIMEOUT_MS} ms – " +
                    "advertisement will likely remain non-connectable"
            }
        )
        // Give the AirPods a moment to rebuild the advertisement
        delay(600)
        return ClassicLinkSnapshot(appleDevice, wasConnected)
    }

    /** Re-establishes the AAP connection after enrollment (best effort). */
    private fun restoreClassicLink(snapshot: ClassicLinkSnapshot?) {
        val appleDevice = snapshot?.appleDevice ?: return
        if (!snapshot.wasConnected) return
        appendLog("▶ [CLASSIC] Restoring AAP connection …")
        val ok = try {
            appleDevice.connect()
        } catch (e: Exception) {
            appendLog("  ⚠ Reconnect failed: ${e.message}")
            false
        }
        appendLog(
            if (ok) "  ✔ AAP connection restored"
            else "  ⚠ AAP reconnect failed – reconnect AirPods manually if needed"
        )
    }

    // ──────────────────── LE candidates, address type & Hidden API ──────────────────

    @Volatile
    private var hiddenApiUnlocked = false

    /** Unlocks hidden API restrictions (needed for @SystemApi such as getRemoteLeDevice). */
    private fun ensureHiddenApiAccess() {
        if (hiddenApiUnlocked) return
        hiddenApiUnlocked = true
        try {
            HiddenApiBypass.addHiddenApiExemptions("")
        } catch (_: Throwable) {
            // No bypass available – only the PUBLIC fallback via getRemoteDevice remains.
        }
    }

    /**
     * Creates a [BluetoothDevice] for an LE address **including address type**.
     *
     * `BluetoothAdapter.getRemoteLeDevice(String, int)` is `@SystemApi` and therefore only
     * reachable via reflection. [addressType]: 0 = PUBLIC, 1 = RANDOM
     * (matches BluetoothDevice.ADDRESS_TYPE_PUBLIC / ADDRESS_TYPE_RANDOM).
     */
    private fun remoteLeDevice(
        adapter: BluetoothAdapter,
        address: String,
        addressType: Int
    ): BluetoothDevice? {
        ensureHiddenApiAccess()
        return try {
            val method = BluetoothAdapter::class.java.getMethod(
                "getRemoteLeDevice",
                String::class.java,
                Int::class.javaPrimitiveType
            )
            method.isAccessible = true
            (method.invoke(adapter, address, addressType) as? BluetoothDevice)?.also {
                appendLog("  ✔ getRemoteLeDevice($address, type=$addressType)")
            }
        } catch (e: Throwable) {
            appendLog(
                "  ⚠ getRemoteLeDevice($address, type=$addressType) failed: " +
                    "${e::class.java.simpleName}: ${e.message}"
            )
            null
        }
    }

    /**
     * Builds the LE candidate list.
     *
     * Uses **exclusively** connectable scan matches. The Classic address provided per run is
     * blocked as an LE target (ADV_NONCONN_IND). If no connectable Apple advertisement is
     * seen in the scan window, only the current scan is evaluated.
     */
    private fun buildLeCandidates(
        adapter: BluetoothAdapter,
        scanResults: List<ScanResult>,
        typedAddress: String
    ): List<BluetoothDevice> {
        val result = mutableListOf<BluetoothDevice>()
        scanResults.sortedByDescending { it.rssi }.forEach { r ->
            val addr = r.device.address
            if (addr.equals(typedAddress, ignoreCase = true)) return@forEach
            if (result.none { it.address.equals(addr, ignoreCase = true) }) {
                result.add(r.device)
            }
        }

        // Address C0:00:00:00:00:00 is Apple's placeholder for "AirPods in pairing mode".
        // The 0xFD44 service is present there, but the GATT flow is rejected
        // (measured: CCCD read after 7.6 s, then status=19 GATT_CONN_TERMINATE_PEER_USER).
        // Always sort it last so the real RPA is tried first.
        if (result.size > 1 && result.first().address.equals(PAIRING_MODE_PLACEHOLDER_ADDR, true)) {
            appendLog(
                "ℹ $PAIRING_MODE_PLACEHOLDER_ADDR is the pairing-mode address – will be tried as " +
                    "the last candidate (the AirPods reject the GATT flow on it)."
            )
            result.sortBy { it.address.equals(PAIRING_MODE_PLACEHOLDER_ADDR, true) }
        }

        if (result.isEmpty()) {
            appendLog(
                "ℹ Entered address ${redactBluetoothAddress(typedAddress)} is a " +
                    "Classic BD_ADDR and will not be used as an LE target."
            )
            appendLog("⚠ No matching advertisement in scan window – no target found.")
            appendLog(
                "  Check: AirPods in pairing mode (lid open, hold button), not connected to " +
                    "another device, and in range (RSSI ≥ −65 dBm)."
            )
        }
        return result
    }

    /**
     * Post-enrollment scan checking whether the AirPods now broadcast an Apple
     * Offline Finding advertisement (ManufacturerId 0x004C, type 0x12).
     *
     * Type bytes in Apple Manufacturer Data:
     *  - 0x12 = Find My / Offline Finding  → indicates possible successful enrollment
     *  - 0x07 = Proximity Pairing (normal in-case state)
     *  - 0x10 = Nearby Info
     *  - 0x0F = Nearby Action
     */
    private suspend fun scanForFindMyAdvertisement(scanDurationMs: Long): Boolean {
        val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val scanner = btManager?.adapter?.bluetoothLeScanner
        if (scanner == null) {
            appendLog("⚠ Find My check: no BluetoothLeScanner available")
            return false
        }

        var findMyFound = false
        var dultFound = false
        var callbackCount = 0
        var scanErrorCode: Int? = null
        val seen = ConcurrentHashMap<String, Boolean>()

        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                callbackCount++
                val record = result.scanRecord ?: return
                val mfr = record.getManufacturerSpecificData(APPLE_MANUFACTURER_ID)
                if (mfr == null || mfr.isEmpty()) return
                val type = mfr[0].toInt() and 0xFF
                val key = "${result.device.address}:$type"
                if (seen.put(key, true) != null) return

                val meaning = when (type) {
                    0x12 -> "Find My / Offline Finding ← ENROLLED?"
                    0x07 -> "Proximity Pairing (in-case state)"
                    0x10 -> "Nearby Info"
                    0x0F -> "Nearby Action"
                    else -> "unknown"
                }
                val address = result.device.address.uppercase(Locale.US)
                val targetMatched = enrollmentLeAddresses.contains(address)
                appendLog(
                    "  ▸ ${redactBluetoothAddress(address)} rssi=${result.rssi} dBm " +
                        "mfr[0x004C] type=0x%02X (%s), %d B, target=$targetMatched".format(type, meaning, mfr.size)
                )
                appendLog("    Manufacturer data: ${redactBytes(mfr)}")

                // Also log Service Data – 0xFCB2 only appears in the in-case state.
                record.serviceData?.forEach { (uuid, data) ->
                    val short = uuid.toString().substring(4, 8).uppercase()
                    appendLog("    serviceData 0x$short: ${redactBytes(data)}")
                }

                if (type == 0x12) {
                    if (targetMatched) {
                        findMyFound = true
                        appendLog("  ✔ Apple Offline Finding (type 0x12) observed on connected target")
                    } else {
                        appendLog("  ℹ Type 0x12 from unknown address – not counted as target success")
                    }
                }

                // DULT (Detecting Unwanted Location Trackers) – the actual success indicator.
                // Data format: [0]=NetworkID (0x01 Apple, 0x02 Google), [1]&0x01 = near-owner.
                record.serviceData?.forEach { (uuid, data) ->
                    if (uuid.uuid != DULT_SERVICE_UUID || data.size < 2) return@forEach
                    val networkId = data[0].toInt() and 0xFF
                    val nearOwner = (data[1].toInt() and 0x01) == 1
                    val network = when (networkId) {
                        0x01 -> "Apple"
                        0x02 -> "Google"
                        else -> "unknown (0x%02X)".format(networkId)
                    }
                    // The Find My address rotates; C0:00:00:00:00:00 is an observed
                    // placeholder. Therefore the target check must not discard the beacon.
                    // Still, observing it is not proof of persistent Apple account registration.
                    dultFound = true
                    findMyFound = true
                    if (targetMatched) {
                        appendLog(
                            "  ✔ DULT location beacon on connected target: network=$network, nearOwner=$nearOwner"
                        )
                    } else {
                        appendLog(
                            "  ✔ DULT location beacon observed: network=$network, " +
                                "nearOwner=$nearOwner, address rotating/placeholder"
                        )
                    }
                    appendLog(
                        "  ⚠ This is a TRANSIENT state: the beacon only appears for a few " +
                            "minutes after an enrollment attempt and then permanently disappears. " +
                            "It proves the AirPods processed the enrollment block – NOT that it " +
                            "was persisted."
                    )
                    if (nearOwner) {
                        appendLog(
                            "    (nearOwner=1 means: owner nearby, unwanted tracking alerts " +
                                "are suppressed.)"
                        )
                    }
                }
                if (type == 0x07 &&
                    result.device.address.equals(PAIRING_MODE_PLACEHOLDER_ADDR, ignoreCase = true)
                ) {
                    appendLog(
                        "  ℹ In-case advertisement ($PAIRING_MODE_PLACEHOLDER_ADDR, Proximity Pairing). " +
                            "Observation: only appears for a few minutes after an enrollment " +
                            "attempt and does not return afterwards."
                    )
                }
            }

            override fun onScanFailed(errorCode: Int) {
                scanErrorCode = errorCode
                appendLog("  ✖ Find My scan failed: errorCode=$errorCode")
            }
        }

        appendLog(
            "▶ Find My check: ${scanDurationMs / 1000}s scan for DULT (0xFCB2) and Apple type 0x12 …"
        )
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
            .setReportDelay(0L)
            .build()
        var scanStarted = false
        try {
            scanner.startBudgetedScan(null, settings, callback)
            scanStarted = true
            delay(scanDurationMs)
        } catch (e: Exception) {
            appendLog("  ✖ Failed to start Find My scan: ${e.message}")
        } finally {
            try {
                scanner.stopScan(callback)
            } catch (_: Exception) {
            }
        }

        findMyScanReliable = scanStarted && callbackCount > 0 && scanErrorCode == null
        if (!scanStarted) {
            appendLog("ℹ Find My scan was not started; result is unknown.")
        } else if (callbackCount == 0) {
            appendLog("ℹ Find My scan received no scan callbacks; result is unreliable.")
        } else if (scanErrorCode != null) {
            appendLog("ℹ Find My scan ended with error $scanErrorCode; result is unreliable.")
        } else if (!findMyFound) {
            appendLog("ℹ No matching DULT beacon (0xFCB2) and no target type-0x12 advertisement found.")
            appendLog(
                "ℹ Note: the DULT beacon runs on a duty cycle and rotates between " +
                    "addresses (observed: 78:79:84:2C:FD:25 and C0:00:00:00:00:00, each for " +
                    "only a few minutes, with only 0xFD44 in between). A short scan window " +
                    "therefore often only catches the 0xFD44 phase."
            )
            appendLog(
                "  → For verification, increase FINDMY_VERIFY_SCAN_MS or repeat the run " +
                    "until the beacon appears in the window."
            )
        } else if (!dultFound) {
            appendLog(
                "ℹ Only type 0x12 seen, no DULT beacon – for modern firmware 0xFCB2 is " +
                    "the authoritative indicator."
            )
        }
        return findMyFound
    }

    // ────────────────────────── BLE scan & bonding ────────────────────────────────

    /**
     * BLE scan (SCAN_MODE_LOW_LATENCY) for the AirPods' Find My RPA.
     *
     * Filtering rules (derived from the sysdiagnose capture):
     *  - [excludedAddress] (the Classic BD_ADDR) is **always** discarded – its advertisement
     *    is ADV_NONCONN_IND, and the controller will never send a CONNECT_IND to it.
     *  - Only packets with `isConnectable == true` are usable as a target.
     *  - The enrollment RPA advertises **without a device name**; what matters is ManufacturerId
     *    `0x004C` (payload start `0x07`/`0x12`/`0x0F`) or service UUID `0xFD44`.
     *
     * The scan runs for the full [scanDurationMs] window and only stops early once a
     * **connectable** Apple advertisement has been found.
     *
     * @return connectable Apple matches with RSSI >= [minRssi], sorted descending by RSSI.
     */
    private suspend fun scanForAppleBleDevices(
        scanDurationMs: Long = BLE_SCAN_DURATION_MS,
        minRssi: Int = BLE_SCAN_MIN_RSSI,
        excludedAddress: String? = null
    ): List<ScanResult> {
        val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val scanner: BluetoothLeScanner? = btManager?.adapter?.bluetoothLeScanner
        if (scanner == null) {
            appendLog("✖ BluetoothLeScanner unavailable (Bluetooth off?) – skipping scan")
            return emptyList()
        }

        val candidates = ConcurrentHashMap<String, ScanResult>()
        val seenAddresses = ConcurrentHashMap<String, Boolean>()
        // Completed as soon as a *connectable* Apple advertisement is seen → scan may stop.
        val connectableAppleFound = CompletableDeferred<ScanResult>()

        val scanCallback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val record = result.scanRecord
                val address = result.device.address
                val manufacturerIds = record?.manufacturerSpecificData?.let { data ->
                    (0 until data.size()).map { data.keyAt(it) }
                } ?: emptyList()
                val hasAppleManufacturer = manufacturerIds.contains(APPLE_MANUFACTURER_ID)
                val hasFindMyService = record?.serviceUuids?.any { it.uuid == FIND_MY_SERVICE_UUID } ?: false
                // The AirPods enrollment advertisement uses AD Type 0x16 (Service Data, 16-bit):
                //   18 16 44 FD 4C 00 ...  ->  UUID 0xFD44 + service data
                // This UUID is NOT in serviceUuids (log: uuids=[-]) and there is NO
                // manufacturer data. Without this check, the scan always falls back.
                val findMyServiceData = record?.serviceData
                    ?.entries
                    ?.firstOrNull { it.key.uuid == FIND_MY_SERVICE_UUID }
                    ?.value
                val hasFindMyServiceData = findMyServiceData != null

                // 1) Never use Classic BD_ADDR as an LE target
                if (excludedAddress != null && address.equals(excludedAddress, ignoreCase = true)) {
                    if (seenAddresses.put("x:$address", true) == null) {
                        appendLog(
                            "  ✕ ${redactBluetoothAddress(address)} ignored – Classic BD_ADDR (not an LE target, " +
                                "ADV_NONCONN_IND)"
                        )
                    }
                    return
                }

                // 2) Non-connectable advertisements are unusable
                if (!result.isConnectable) {
                    if (seenAddresses.put("nc:$address", true) == null) {
                        appendLog(
                            "  · ${redactBluetoothAddress(address)} rssi=${result.rssi} dBm connectable=false → ignored " +
                                "(appleMfr=$hasAppleManufacturer fd44=$hasFindMyService " +
                                "fd44Data=$hasFindMyServiceData)"
                        )
                    }
                    return
                }

                // 3) From here on: connectable advertisement – log everything, even without device name
                if (seenAddresses.put("c:$address", true) == null) {
                    val appleMfrData =
                        record?.getManufacturerSpecificData(APPLE_MANUFACTURER_ID)
                    val serviceUuids = record?.serviceUuids
                        ?.joinToString(", ") { it.uuid.toString() }
                        ?.ifEmpty { null } ?: "-"
                    appendLog(
                        "  ▸ ${redactBluetoothAddress(address)} rssi=${result.rssi} dBm connectable=true " +
                            "type=${deviceTypeName(result.device.type)} " +
                            "name=<redacted> " +
                            "appleMfr=$hasAppleManufacturer fd44=$hasFindMyService fd44Data=$hasFindMyServiceData"
                    )
                    appendLog("    mfr[0x%04X]=%s".format(APPLE_MANUFACTURER_ID, appleMfrData?.let(::redactBytes) ?: "<none>"))
                    appendLog("    fd44-serviceData=${findMyServiceData?.let(::redactBytes) ?: "<none>"}")
                    appendLog("    uuids=[$serviceUuids]")
                    appendLog("    adv=${record?.bytes?.let(::redactBytes) ?: "<empty>"}")
                }

                if (result.rssi < minRssi) return

                // Only accept advertisements that actually belong to the 0xFD44 enrollment service.
                //
                // Previously `hasAppleManufacturer` was sufficient. That caused Find My beacons
                // (type 0x12) and Nearby Info (type 0x10) from **other** devices to be accepted
                // as targets — one test run connected to a Nordic UART adapter (6e400001-…)
                // instead of the AirPods and hit 36 s of timeouts.
                if (!hasFindMyServiceData && !hasFindMyService) {
                    if (seenAddresses.put("rej:$address", true) == null) {
                        appendLog(
                            "  · ${redactBluetoothAddress(address)} rssi=${result.rssi} dBm → ignored " +
                                "(no 0xFD44 service, only appleMfr=$hasAppleManufacturer)"
                        )
                    }
                    return
                }

                val previous = candidates[address]
                if (previous == null || result.rssi > previous.rssi) {
                    candidates[address] = result
                }
                if (!connectableAppleFound.isCompleted) {
                    connectableAppleFound.complete(result)
                }
            }

            override fun onScanFailed(errorCode: Int) {
                appendLog("✖ BLE scan failed: errorCode=$errorCode")
            }
        }

        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
            .setReportDelay(0L)
            .build()

        appendLog("▶ BLE scan (SCAN_MODE_LOW_LATENCY, ${scanDurationMs / 1000}s, RSSI ≥ $minRssi dBm) …")
        var scanStarted = false
        for (attempt in 1..2) {
            try {
                scanner.startBudgetedScan(null, settings, scanCallback)
                scanStarted = true
                break
            } catch (e: Exception) {
                appendLog("✖ startScan failed (attempt $attempt): ${e.message}")
                if (attempt == 1) delay(1_000)
            }
        }
        if (!scanStarted) {
            appendLog("✖ Could not start BLE scan – continuing without scan")
            return emptyList()
        }

        val scanStartedAt = SystemClock.elapsedRealtime()
        try {
            // Scan full window – early stop only on a *connectable* Apple advertisement.
            val hit = withTimeoutOrNull(scanDurationMs) { connectableAppleFound.await() }
            val elapsed = SystemClock.elapsedRealtime() - scanStartedAt
            if (hit != null) {
                appendLog(
                    "✔ Connectable Apple advertisement after ${elapsed} ms " +
                        "(${redactBluetoothAddress(hit.device.address)}, rssi=${hit.rssi} dBm) – scan stopped"
                )
            } else {
                appendLog(
                    "⚠ No connectable Apple advertisement within ${scanDurationMs} ms – " +
                        "full scan window exhausted"
                )
            }
        } finally {
            try {
                scanner.stopScan(scanCallback)
            } catch (_: Exception) {
            }
        }

        val sorted = candidates.values.sortedByDescending { it.rssi }
        appendLog("✔ BLE scan finished: ${sorted.size} connectable Apple match(es) (RSSI ≥ $minRssi dBm)")
        sorted.forEach { r ->
            val mfr = r.scanRecord?.getManufacturerSpecificData(APPLE_MANUFACTURER_ID)
            appendLog(
                "  • ${redactBluetoothAddress(r.device.address)}  rssi=${r.rssi} dBm  " +
                    "type=${deviceTypeName(r.device.type)}  " +
                    "mfr[0x004C]=${if (mfr == null) "<none>" else redactBytes(r.scanRecord?.getManufacturerSpecificData(APPLE_MANUFACTURER_ID)!!)}"
            )
        }
        return sorted
    }

    /**
     * Performs MTU negotiation and service discovery on [gatt] and returns the 0xFD44
     * service (or `null` if discovery fails).
     *
     * Used for the probe connection and the second connection following the iPhone pattern.
     */
    private suspend fun probeLink(gatt: BluetoothGatt, label: String): BluetoothGattService? {
        requestHighPriority(gatt, "$label: before MTU")
        // Give the controller time to actually apply the new interval.
        delay(300)

        updatePhase(EnrollmentPhase.MTU_REQUEST, "Requesting MTU 517 [$label] …")
        negotiatedMtu = requestMtu(gatt, 517)
        _state.update { it.copy(negotiatedMtu = negotiatedMtu) }
        appendLog(
            "✔ MTU negotiated: $negotiatedMtu bytes " +
                "(max ATT payload = ${negotiatedMtu - 3} bytes) [$label]"
        )

        updatePhase(EnrollmentPhase.SERVICE_DISCOVERY, "Discovering GATT services (0xFD44) [$label] …")
        val status = discoverServices(gatt)
        if (status != BluetoothGatt.GATT_SUCCESS) {
            appendLog(
                "✖ discoverServices failed (status=$status – ${gattStatusName(status)}) [$label]"
            )
            return null
        }

        val service = gatt.getService(FIND_MY_SERVICE_UUID)
        appendLog(
            if (service != null) {
                "✔ Service 0xFD44 present (${service.characteristics.size} characteristics) [$label]"
            } else {
                "⚠ Service 0xFD44 missing on this connection [$label]"
            }
        )
        return service
    }

    /**
     * Starts bonding – preferably **LE-only**.
     *
     * `createBond()` without a transport uses TRANSPORT_AUTO. If the stack does not know the
     * device (`getType() == UNKNOWN`, the normal case for RPA addresses), it picks BR/EDR –
     * visible in the log from the "Access to contacts and call history" (PBAP) pairing dialog.
     * A BR/EDR bond only stores a `LinkKey` in `bt_config.conf` with **no** `LE_KEY_PENC` /
     * `LE_KEY_LENC` – leaving the LE link unencrypted.
     *
     * Therefore try `createBond(TRANSPORT_LE)` via reflection first and fall back to the
     * transportless `createBond()` only on failure.
     */
    private fun startBond(device: BluetoothDevice): Boolean {
        ensureHiddenApiAccess()
        try {
            val method = BluetoothDevice::class.java.getMethod(
                "createBond",
                Int::class.javaPrimitiveType
            )
            method.isAccessible = true
            val transport = method.invoke(device, BluetoothDevice.TRANSPORT_LE) as? Boolean ?: false
            if (transport) {
                appendLog("  ✔ createBond(TRANSPORT_LE) started – LE-only, no PBAP dialog")
                return true
            }
            appendLog("  ⚠ createBond(TRANSPORT_LE) returned false – falling back to createBond()")
        } catch (e: Throwable) {
            appendLog(
                "  ℹ createBond(TRANSPORT_LE) unavailable (${e::class.java.simpleName}) – " +
                    "falling back to createBond()"
            )
        }
        return device.createBond()
    }

    /**
     * Logs the BLE device's bondState and establishes an LE bond/encryption via createBond()
     * if needed. Waits for BOND_BONDED via ACTION_BOND_STATE_CHANGED.
     *
     * @return true if the device is bonded (or was already bonded).
     */
    private suspend fun ensureBonded(device: BluetoothDevice): Boolean {
        val initialBondState = device.bondState
        appendLog(
            "▶ [BONDING] ${redactBluetoothAddress(device.address)} bondState=${bondStateName(initialBondState)}, " +
                "type=${deviceTypeName(device.type)}"
        )
        if (device.type != BluetoothDevice.DEVICE_TYPE_LE) {
            appendLog(
                "  ⚠ The stack tracks ${redactBluetoothAddress(device.address)} as ${deviceTypeName(device.type)} " +
                    "(not LE). Calling createBond() with TRANSPORT_AUTO will select BR/EDR and show " +
                    "the PBAP dialog (\"Access to contacts and call history\")."
            )
            appendLog(
                "  ℹ A BR/EDR bond only yields a LinkKey, NOT an LE LTK – leaving the LE link " +
                    "unencrypted."
            )
        }
        if (initialBondState == BluetoothDevice.BOND_BONDED) {
            appendLog("✔ Device is already bonded – LE link should be encrypted")
            return true
        }

        val bondResult = CompletableDeferred<Boolean>()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(receiverContext: Context?, intent: Intent?) {
                if (intent?.action != BluetoothDevice.ACTION_BOND_STATE_CHANGED) return
                val changed = intent.getParcelableExtra(
                    BluetoothDevice.EXTRA_DEVICE,
                    BluetoothDevice::class.java
                ) ?: return
                if (!changed.address.equals(device.address, ignoreCase = true)) return

                val previous = intent.getIntExtra(BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, -1)
                val current = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, -1)
                appendLog(
                    "  BOND_STATE_CHANGED ${changed.address}: " +
                        "${bondStateName(previous)} → ${bondStateName(current)}"
                )
                when (current) {
                    BluetoothDevice.BOND_BONDED -> bondResult.complete(true)
                    BluetoothDevice.BOND_NONE -> bondResult.complete(false)
                }
            }
        }

        val filter = IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
        bondReceiver = receiver
        try {
            ContextCompat.registerReceiver(
                context,
                receiver,
                filter,
                ContextCompat.RECEIVER_EXPORTED
            )
        } catch (e: Exception) {
            appendLog("✖ BroadcastReceiver registration failed: ${e.message}")
            bondReceiver = null
            return false
        }

        try {
            appendLog(
                "  ℹ If Android shows a pairing dialog, it must be confirmed with \"Pair\" – " +
                    "without confirmation the bond will time out."
            )
            if (!startBond(device)) {
                appendLog("⚠ createBond() returned false – continuing without bond")
                return false
            }
            appendLog("… Bond started, waiting for BOND_BONDED (max ${BOND_TIMEOUT_MS} ms) …")
            val bonded = withTimeoutOrNull(BOND_TIMEOUT_MS) { bondResult.await() }
            if (bonded == null) {
                appendLog("⚠ Bond timeout – current bondState=${bondStateName(device.bondState)}")
                return false
            }
            appendLog("✔ Bond completed – bondState=${bondStateName(device.bondState)}")
            return bonded
        } catch (e: Exception) {
            appendLog("✖ Bonding error: ${e.message}")
            return false
        } finally {
            try {
                context.unregisterReceiver(receiver)
            } catch (_: Exception) {
            }
            bondReceiver = null
        }
    }

    /**
     * Reads the CCCD (0x2902) before writing as in the iPhone capture and returns (status, value).
     *
     * **Must be called under [gattMutex]** – a second concurrent GATT request results in
     * ERROR_GATT_WRITE_REQUEST_BUSY (201).
     */
    private suspend fun readDescriptorLocked(
        gatt: BluetoothGatt,
        descriptor: BluetoothGattDescriptor
    ): Pair<Int, ByteArray?> {
        val deferred = CompletableDeferred<Pair<Int, ByteArray?>>()
        pendingDescriptorRead = deferred
        if (!gatt.readDescriptor(descriptor)) {
            pendingDescriptorRead = null
            appendLog("⚠ readDescriptor(${descriptor.uuid.shortLabel()}) returned false")
            return STATUS_LOCAL_TIMEOUT to null
        }
        return try {
            withTimeoutOrNull(GATT_OP_TIMEOUT_MS) { deferred.await() } ?: run {
                appendLog(
                    "⚠ Timeout on readDescriptor(${descriptor.uuid.shortLabel()}) " +
                        "after ${GATT_OP_TIMEOUT_MS / 1000} s – GATT queue is now blocked"
                )
                STATUS_LOCAL_TIMEOUT to null
            }
        } finally {
            if (pendingDescriptorRead === deferred) pendingDescriptorRead = null
        }
    }

    /**
     * Fallback diagnostics: writes CCCD enable to 4f860001..4f860005 so the log reveals
     * whether only ...0001 or the entire 0xFD44 service is blocked.
     */
    private suspend fun probeAllCccdWrites(
        gatt: BluetoothGatt,
        service: BluetoothGattService
    ) {
        appendLog("══ CCCD fallback probe across all 0xFD44 characteristics ══")
        for (uuid in FIND_MY_CHARACTERISTIC_UUIDS) {
            val characteristic = service.getCharacteristic(uuid)
            if (characteristic == null) {
                appendLog("  • ${uuid.shortLabel()}: not present")
                continue
            }
            val status = enableIndications(gatt, characteristic)
            appendLog(
                "  • ${uuid.shortLabel()} (props=0x%02X) → status=$status (%s)".format(
                    characteristic.properties,
                    gattStatusName(status)
                )
            )
        }
        appendLog("══ CCCD probe finished ══")
    }

    /**
     * Requests CONNECTION_PRIORITY_HIGH (~11 ms connection interval instead of ~2 s).
     *
     * Note: this is only a **request** to the controller. The peripheral may reject the
     * parameter update – in which case the slow interval remains and every GATT operation
     * continues to take ~4 s. The return value is therefore logged.
     */
    private fun requestHighPriority(gatt: BluetoothGatt, reason: String) {
        val accepted = try {
            gatt.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
        } catch (e: Exception) {
            appendLog("⚠ requestConnectionPriority(HIGH) failed ($reason): ${e.message}")
            false
        }
        appendLog(
            if (accepted) {
                "✔ Connection priority HIGH requested ($reason) – ATT operations should now run in the ms range"
            } else {
                "⚠ Connection priority HIGH rejected ($reason) – link remains slow, timeouts will apply"
            }
        )
    }

    /**
     * Measures the duration of a GATT operation and re-requests HIGH priority on a slow link.
     * This shows whether the AirPods accept the connection parameter update.
     */
    private fun noteOperationLatency(gatt: BluetoothGatt, what: String, elapsedMs: Long) {
        appendLog("⏱ $what: ${elapsedMs} ms")
        if (elapsedMs < SLOW_OP_THRESHOLD_MS) return
        if (slowLinkReprioritizations >= MAX_REPRIORITIZATIONS) return
        slowLinkReprioritizations++
        appendLog(
            "⚠ Link running at slow interval ($what took ${elapsedMs} ms) – " +
                "re-requesting HIGH (${slowLinkReprioritizations}/$MAX_REPRIORITIZATIONS)"
        )
        requestHighPriority(gatt, "slow operation: $what")
    }

    // ────────────────────────── Low-level GATT Helpers ───────────────────────────────

    /**
     * Connects to [device] using the given [transport] (TRANSPORT_LE or TRANSPORT_AUTO)
     * and waits for onConnectionStateChange.
     * Aborts after [timeoutMs] so the state machine does not hang indefinitely.
     */
    private suspend fun connectGatt(
        device: BluetoothDevice,
        transport: Int = BluetoothDevice.TRANSPORT_LE,
        autoConnect: Boolean = false,
        timeoutMs: Long = CONNECT_TIMEOUT_MS
    ): BluetoothGatt {
        return try {
            withTimeout(timeoutMs) { awaitGattConnection(device, transport, autoConnect) }
        } catch (e: TimeoutCancellationException) {
            appendLog(
                "✖ GATT connect timeout after ${timeoutMs / 1000} s " +
                    "(${redactBluetoothAddress(device.address)}, ${transportName(transport)}, autoConnect=$autoConnect)"
            )
            connectionFailHint(147)?.let { appendLog("  ℹ $it") }
            throw IllegalStateException(
                "GATT connect timeout after ${timeoutMs / 1000} s – " +
                    "${redactBluetoothAddress(device.address)} " +
                    "not responding (${transportName(transport)}, autoConnect=$autoConnect)"
            )
        }
    }

    private suspend fun awaitGattConnection(
        device: BluetoothDevice,
        transport: Int = BluetoothDevice.TRANSPORT_LE,
        autoConnect: Boolean = false
    ): BluetoothGatt {
        return suspendCancellableCoroutine { cont ->
            pendingConnectionResult = cont
            appendLog(
                "⏳ connectGatt (${transportName(transport)}, autoConnect=$autoConnect) to " +
                    "${redactBluetoothAddress(device.address)} – waiting for link …"
            )
            val gattRef = device.connectGatt(
                context,
                autoConnect,
                gattCallback,
                transport
            )
            if (gattRef == null) {
                pendingConnectionResult = null
                cont.cancel(IllegalStateException("device.connectGatt returned null"))
                return@suspendCancellableCoroutine
            }
            cont.invokeOnCancellation {
                try {
                    gattRef.disconnect()
                    gattRef.close()
                } catch (_: Exception) {
                }
            }
        }
    }

    /**
     * Negotiates the MTU.
     *
     * Important: `onMtuChanged` may arrive **after** the timeout (in logs: timeout after 5 s,
     * callback 79 ms later with mtu=247). Therefore we do not hard-reset to 23, and instead
     * return the last known [negotiatedMtu] – the callback updates it independently of timeout.
     */
    private suspend fun requestMtu(gatt: BluetoothGatt, mtu: Int): Int {
        repeat(2) { attempt ->
            val deferred = CompletableDeferred<Int>()
            pendingMtuResult = deferred
            if (!gatt.requestMtu(mtu)) {
                pendingMtuResult = null
                appendLog("⚠ requestMtu($mtu) returned false (attempt ${attempt + 1})")
                return@repeat
            }
            val result = try {
                withTimeoutOrNull(GATT_OP_TIMEOUT_MS) { deferred.await() }
            } finally {
                if (pendingMtuResult === deferred) pendingMtuResult = null
            }
            if (result != null) return result
            appendLog(
                "⚠ Timeout on requestMtu($mtu) after ${GATT_OP_TIMEOUT_MS / 1000} s " +
                    "(attempt ${attempt + 1})"
            )
        }
        appendLog("⚠ MTU negotiation failed – using current value $negotiatedMtu")
        return negotiatedMtu
    }

    private suspend fun discoverServices(gatt: BluetoothGatt): Int {
        val deferred = CompletableDeferred<Int>()
        pendingServiceDiscovery = deferred
        if (!gatt.discoverServices()) {
            pendingServiceDiscovery = null
            throw IllegalStateException("gatt.discoverServices() returned false")
        }
        return try {
            withTimeout(10_000) { deferred.await() }
        } finally {
            if (pendingServiceDiscovery === deferred) pendingServiceDiscovery = null
        }
    }

    /**
     * Enables notifications/indications on [characteristic]: reads the CCCD first (as in the
     * iPhone capture) and then writes the appropriate enable value.
     *
     * @return GATT status of the descriptor write (0 = GATT_SUCCESS).
     */
    private suspend fun enableIndications(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic
    ): Int = gattMutex.withLock {
        if (linkLost) {
            return@withLock STATUS_LOCAL_TIMEOUT
        }
        val label = characteristic.uuid.shortLabel()
        if (!gatt.setCharacteristicNotification(characteristic, true)) {
            appendLog("⚠ setCharacteristicNotification(true) for $label returned false")
        }

        val cccd = characteristic.getDescriptor(CCCD_UUID)
        if (cccd == null) {
            appendLog("✖ CCCD 0x2902 not found on $label")
            return@withLock BluetoothGatt.GATT_FAILURE
        }

        // 1) Read CCCD first (read-first as in the iPhone capture)
        val (readStatus, readValue) = readDescriptorLocked(gatt, cccd)
        if (readStatus == BluetoothGatt.GATT_SUCCESS) {
            appendLog("✔ CCCD read $label: status=0, value=${readValue?.toHexSpaced() ?: "<empty>"}")
        } else {
            appendLog("⚠ CCCD read $label: status=$readStatus (${gattStatusName(readStatus)})")
            // Queue is blocked after a timeout – wait briefly so the write does not get 201.
            delay(GATT_BUSY_RETRY_DELAY_MS)
        }

        // 2) Choose enable value matching the properties (INDICATE vs. NOTIFY)
        val supportsIndicate =
            characteristic.properties and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0
        val writeValue = if (supportsIndicate) {
            BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
        } else {
            BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        }

        // 3) Descriptor write with busy retry
        var attempt = 0
        while (true) {
            attempt++
            val deferred = CompletableDeferred<Int>()
            pendingDescriptorWrite = deferred

            val startRes: Int = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                gatt.writeDescriptor(cccd, writeValue)
            } else {
                @Suppress("DEPRECATION")
                cccd.value = writeValue
                @Suppress("DEPRECATION")
                if (gatt.writeDescriptor(cccd)) BluetoothGatt.GATT_SUCCESS
                else BluetoothGatt.GATT_FAILURE
            }

            if (startRes != BluetoothStatusCodes.SUCCESS) {
                pendingDescriptorWrite = null
                if (startRes == BluetoothStatusCodes.ERROR_GATT_WRITE_REQUEST_BUSY &&
                    attempt <= GATT_BUSY_RETRIES
                ) {
                    appendLog(
                        "  ↻ writeDescriptor($label) busy (201) – retry $attempt/$GATT_BUSY_RETRIES " +
                            "in ${GATT_BUSY_RETRY_DELAY_MS} ms"
                    )
                    delay(GATT_BUSY_RETRY_DELAY_MS)
                    continue
                }
                appendLog("✖ writeDescriptor($label) returned code=$startRes (${gattStatusName(startRes)})")
                return@withLock startRes
            }

            val opStart = SystemClock.elapsedRealtime()
            val status = try {
                withTimeoutOrNull(GATT_OP_TIMEOUT_MS) { deferred.await() } ?: run {
                    appendLog(
                        "⚠ Timeout on CCCD write for $label after ${GATT_OP_TIMEOUT_MS / 1000} s"
                    )
                    STATUS_LOCAL_TIMEOUT
                }
            } finally {
                if (pendingDescriptorWrite === deferred) pendingDescriptorWrite = null
            }
            noteOperationLatency(gatt, "writeDescriptor($label)", SystemClock.elapsedRealtime() - opStart)
            return@withLock status
        }
        @Suppress("UNREACHABLE_CODE")
        STATUS_LOCAL_TIMEOUT
    }

    private suspend fun writeCharacteristic(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        data: ByteArray
    ) {
        gattMutex.withLock {
            if (linkLost) {
                throw IllegalStateException(
                    "LE link is disconnected – writeCharacteristic(${characteristic.uuid.shortLabel()}) aborted"
                )
            }
            val label = characteristic.uuid.shortLabel()
            var attempt = 0
            while (true) {
                attempt++
                val deferred = CompletableDeferred<Int>()
                pendingWriteResult = deferred

                val startRes: Int = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    gatt.writeCharacteristic(
                        characteristic,
                        data,
                        BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                    )
                } else {
                    @Suppress("DEPRECATION")
                    characteristic.value = data
                    @Suppress("DEPRECATION")
                    characteristic.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                    @Suppress("DEPRECATION")
                    if (gatt.writeCharacteristic(characteristic)) BluetoothGatt.GATT_SUCCESS
                    else BluetoothGatt.GATT_FAILURE
                }

                if (startRes != BluetoothStatusCodes.SUCCESS) {
                    pendingWriteResult = null
                    if (startRes == BluetoothStatusCodes.ERROR_GATT_WRITE_REQUEST_BUSY &&
                        attempt <= GATT_BUSY_RETRIES
                    ) {
                        appendLog(
                            "  ↻ writeCharacteristic($label) busy (201) – retry $attempt/$GATT_BUSY_RETRIES " +
                                "in ${GATT_BUSY_RETRY_DELAY_MS} ms"
                        )
                        delay(GATT_BUSY_RETRY_DELAY_MS)
                        continue
                    }
                    throw IllegalStateException(
                        "writeCharacteristic($label) failed (code=$startRes – ${gattStatusName(startRes)})"
                    )
                }

                val opStart = SystemClock.elapsedRealtime()
                val status = try {
                    withTimeout(GATT_OP_TIMEOUT_MS) { deferred.await() }
                } finally {
                    if (pendingWriteResult === deferred) pendingWriteResult = null
                }
                noteOperationLatency(gatt, "writeCharacteristic($label, ${data.size} B)", SystemClock.elapsedRealtime() - opStart)
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    throw IllegalStateException("ATT write failed (GATT status=$status)")
                }
                enrollmentTracePackets.add(
                    EnrollmentTracePacket(
                        direction = EnrollmentTraceDirection.OUTBOUND,
                        characteristic = label,
                        valueBytes = data.size
                    )
                )
                appendLog(
                    "TRACE OUTBOUND: char=$label bytes=${data.size} " +
                        "sha256_64=${traceDigest(data)}"
                )
                return@withLock
            }
        }
    }

    // ────────────────────────────── GATT Callback ────────────────────────────────────

    private val gattCallback = object : BluetoothGattCallback() {

        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            lastConnectionState = newState
            appendLog(
                "GATT onConnectionStateChange: status=$status (${gattStatusName(status)}) " +
                    "newState=${deviceStateName(newState)}"
            )
            if (status != BluetoothGatt.GATT_SUCCESS) {
                connectionFailHint(status)?.let { appendLog("  ℹ $it") }
            }
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                pendingConnectionResult?.let {
                    pendingConnectionResult = null
                    it.resume(gatt)
                }
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED || status != BluetoothGatt.GATT_SUCCESS) {
                val msg = "GATT disconnected / error (status=$status – ${gattStatusName(status)}, " +
                    "newState=${deviceStateName(newState)})"
                if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    linkLost = true
                }
                pendingConnectionResult?.let {
                    pendingConnectionResult = null
                    it.cancel(IllegalStateException(msg))
                }
                pendingMtuResult?.completeExceptionally(IllegalStateException(msg))
                pendingServiceDiscovery?.completeExceptionally(IllegalStateException(msg))
                pendingDescriptorWrite?.completeExceptionally(IllegalStateException(msg))
                pendingDescriptorRead?.completeExceptionally(IllegalStateException(msg))
                pendingWriteResult?.completeExceptionally(IllegalStateException(msg))
            }
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            if (!isCurrentGatt(gatt)) return
            appendLog("GATT onMtuChanged: mtu=$mtu status=$status (${gattStatusName(status)})")
            if (status == BluetoothGatt.GATT_SUCCESS) {
                negotiatedMtu = mtu
                _state.update { it.copy(negotiatedMtu = mtu) }
            }
            pendingMtuResult?.complete(if (status == BluetoothGatt.GATT_SUCCESS) mtu else 23)
            pendingMtuResult = null
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (!isCurrentGatt(gatt)) return
            appendLog("GATT onServicesDiscovered: status=$status (${gatt.services.size} services)")
            pendingServiceDiscovery?.complete(status)
            pendingServiceDiscovery = null
        }

        override fun onDescriptorWrite(
            gatt: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int
        ) {
            if (!isCurrentGatt(gatt)) return
            appendLog(
                "GATT onDescriptorWrite: ${descriptor.uuid.shortLabel()} status=$status " +
                    "(${gattStatusName(status)})"
            )
            pendingDescriptorWrite?.complete(status)
            pendingDescriptorWrite = null
        }

        override fun onDescriptorRead(
            gatt: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int,
            value: ByteArray
        ) {
            if (!isCurrentGatt(gatt)) return
            appendLog(
                "GATT onDescriptorRead: ${descriptor.uuid.shortLabel()} status=$status " +
                    "(${gattStatusName(status)})"
            )
            if (status == BluetoothGatt.GATT_SUCCESS) {
                logHex("RX←CCCD", descriptor.uuid.shortLabel(), value)
            }
            pendingDescriptorRead?.complete(status to value.copyOf())
            pendingDescriptorRead = null
        }

        override fun onCharacteristicWrite(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            if (!isCurrentGatt(gatt)) return
            appendLog(
                "GATT onCharacteristicWrite: ${characteristic.uuid.shortLabel()} status=$status " +
                    "(${gattStatusName(status)})"
            )
            pendingWriteResult?.complete(status)
            pendingWriteResult = null
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            if (!isCurrentGatt(gatt)) return
            logIncomingIndication(characteristic.uuid, value)
            indicationChannel.trySend(IndicationFragment(characteristic.uuid, value.copyOf()))
        }

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic
        ) {
            if (!isCurrentGatt(gatt)) return
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                @Suppress("DEPRECATION")
                val value = characteristic.value ?: return
                logIncomingIndication(characteristic.uuid, value)
                indicationChannel.trySend(IndicationFragment(characteristic.uuid, value.copyOf()))
            }
        }
    }

    private fun isCurrentGatt(callbackGatt: BluetoothGatt): Boolean {
        val activeGatt = gatt
        if (activeGatt == null || activeGatt === callbackGatt) return true
        appendLog("ℹ Ignored late callback from stale GATT object")
        return false
    }

    private fun updatePhase(phase: EnrollmentPhase, message: String) {
        _state.update { it.copy(phase = phase, statusMessage = message) }
        appendLog("▶ [$phase] $message")
    }

    fun destroy() {
        cancel()
        scope.cancel()
    }

    // ────────────────────────── Helpers & NIST P-224 ─────────────────────────────────

    companion object {
        fun parseHexString(hex: String): ByteArray {
            val cleaned = hex.replace(Regex("[\\s,:-]+"), "")
            require(cleaned.isNotEmpty()) { "Hex string is empty" }
            require(cleaned.length % 2 == 0) { "Invalid hex length (${cleaned.length} characters)" }
            require(cleaned.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
                "Invalid characters in hex string"
            }
            return ByteArray(cleaned.length / 2) { i ->
                cleaned.substring(i * 2, i * 2 + 2).toInt(16).toByte()
            }
        }
    }
}

private fun ByteArray.toHexSpaced(): String = joinToString(" ") { "%02X".format(it) }

private fun redactBytes(data: ByteArray): String = "${data.size} B (redacted)"

private fun redactBluetoothAddress(address: String): String {
    val parts = address.split(':')
    return if (parts.size == 6) {
        "…:${parts.takeLast(2).joinToString(":")}"
    } else {
        "<address redacted>"
    }
}

private fun UUID.shortLabel(): String = toString().substringBefore("-")

/**
 * Detects `GATT_INSUFFICIENT_AUTHORIZATION` (8) in an exception message.
 *
 * This error means the connection is bonded, but not **authorized** — the AirPods require
 * an authenticated bond (MITM), while our LE bond is Just Works (`key_type 0x33`, without `LENC`).
 */
private fun isAuthorizationFailure(e: Throwable): Boolean {
    val message = e.message ?: return false
    return message.contains("status=8 ") ||
        message.contains("GATT_INSUFFICIENT_AUTHORIZATION")
}

/**
 * Maps a 0xFD44 characteristic to its AirPods component.
 *
 * The four characteristics are not redundant: each represents a distinct component with its
 * own enrollment state. The init response (`01 0C 01 03 …`) carries three separate identifier
 * fields for this, and the attestation ends with a component tag (`41 00 02 "Case"`).
 *
 * Mapping `4f860002`/`4f860004` to left/right cannot be verified from the capture –
 * both are therefore named neutrally.
 */
private fun componentLabel(uuid: UUID?): String = when (uuid) {
    CHAR_01_UUID -> "Case"
    CHAR_02_UUID -> "Component 2"
    CHAR_04_UUID -> "Component 3"
    CHAR_06_UUID -> "Component 4"
    else -> "unknown"
}

/** Human-readable name for a GATT/ATT status code. */
private fun gattStatusName(status: Int): String = when (status) {
    0 -> "GATT_SUCCESS"
    1 -> "GATT_INVALID_HANDLE"
    2 -> "GATT_READ_NOT_PERMITTED"
    3 -> "GATT_WRITE_NOT_PERMITTED"
    4 -> "GATT_INVALID_PDU"
    5 -> "GATT_INSUFFICIENT_AUTHENTICATION"
    6 -> "GATT_REQUEST_NOT_SUPPORTED"
    7 -> "GATT_INVALID_OFFSET"
    8 -> "GATT_INSUFFICIENT_AUTHORIZATION"
    9 -> "GATT_PREPARE_QUEUE_FULL"
    10 -> "GATT_ATTRIBUTE_NOT_FOUND"
    11 -> "GATT_ATTRIBUTE_NOT_LONG"
    12 -> "GATT_INSUFFICIENT_ENCRYPTION_KEY_SIZE"
    13 -> "GATT_INVALID_ATTRIBUTE_VALUE_LENGTH"
    14 -> "GATT_UNLIKELY_ERROR (ATT_ERR_UNLIKELY)"
    15 -> "GATT_INSUFFICIENT_ENCRYPTION"
    19 -> "GATT_CONN_TERMINATE_PEER_USER (19)"
    22 -> "GATT_CONN_TERMINATE_LOCAL_HOST (22)"
    34 -> "GATT_CONN_TIMEOUT (34)"
    62 -> "GATT_CONN_FAIL_ESTABLISH (62)"
    0x101 -> "GATT_CONNECTION_CONGESTED (257)"
    0x102 -> "GATT_FAILURE (258)"
    133 -> "GATT_ERROR (133 / link lost or missing encryption)"
    147 -> "GATT_CONNECTION_TIMEOUT (147 / peer not responding – HCI_ERR_HOST_TIMEOUT)"
    else -> "STATUS_$status"
}

/** Additional hint for common connection errors. */
private fun connectionFailHint(status: Int): String? = when (status) {
    147, 34, 133 -> "AirPods are not responding to the LE connect. Check: case lid open, " +
        "AirPods out of case, not connected to an iPhone/other device, within range."
    19 -> "Peer terminated the connection (AirPods rejected the connect)."
    8, 5 -> "Missing encryption/bonding or mismatched LE link key (CTKD from Classic bond)."
    22 -> "Local host terminated the connection."
    62 -> "Connection establishment failed (HCI connect failed)."
    else -> null
}

/** Human-readable name for BluetoothDevice.bondState. */
private fun bondStateName(bondState: Int): String = when (bondState) {
    BluetoothDevice.BOND_NONE -> "BOND_NONE"
    BluetoothDevice.BOND_BONDING -> "BOND_BONDING"
    BluetoothDevice.BOND_BONDED -> "BOND_BONDED"
    else -> "BOND_UNKNOWN($bondState)"
}

/** Human-readable name for BluetoothDevice.type. */
private fun deviceTypeName(type: Int): String = when (type) {
    BluetoothDevice.DEVICE_TYPE_CLASSIC -> "CLASSIC"
    BluetoothDevice.DEVICE_TYPE_LE -> "LE"
    BluetoothDevice.DEVICE_TYPE_DUAL -> "DUAL"
    else -> "UNKNOWN($type)"
}

/** Human-readable name for the connect transport. */
private fun transportName(transport: Int): String = when (transport) {
    BluetoothDevice.TRANSPORT_AUTO -> "TRANSPORT_AUTO"
    BluetoothDevice.TRANSPORT_BREDR -> "TRANSPORT_BREDR"
    BluetoothDevice.TRANSPORT_LE -> "TRANSPORT_LE"
    else -> "TRANSPORT_$transport"
}

/**
 * Checks whether an active Classic link (A2DP or HFP) exists to [macAddress].
 * While active, AirPods only broadcast a non-connectable Proximity advertisement –
 * an LE connect cannot succeed then.
 */
private fun isClassicLinkActive(context: Context, macAddress: String): Boolean {
    val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        ?: return false
    return listOf(BluetoothProfile.A2DP, BluetoothProfile.HEADSET).any { profile ->
        try {
            btManager.getConnectedDevices(profile).any {
                it.address.equals(macAddress, ignoreCase = true)
            }
        } catch (_: Exception) {
            false
        }
    }
}

/** Human-readable name for the BluetoothProfile link state. */
private fun deviceStateName(state: Int): String = when (state) {
    BluetoothProfile.STATE_DISCONNECTED -> "DISCONNECTED"
    BluetoothProfile.STATE_CONNECTING -> "CONNECTING"
    BluetoothProfile.STATE_CONNECTED -> "CONNECTED"
    BluetoothProfile.STATE_DISCONNECTING -> "DISCONNECTING"
    else -> "STATE_$state"
}

private fun containsBytes(haystack: ByteArray, needle: ByteArray): Boolean {
    if (needle.isEmpty() || haystack.size < needle.size) return false
    outer@ for (i in 0..(haystack.size - needle.size)) {
        for (j in needle.indices) {
            if (haystack[i + j] != needle[j]) continue@outer
        }
        return true
    }
    return false
}

/**
 * Pure BigInteger NIST P-224 (secp224r1 / FIPS 186-4) EC KeyPair generator.
 */
private object NistP224 {
    private val P = BigInteger("FFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFF000000000000000000000001", 16)
    private val A = P.subtract(BigInteger.valueOf(3))
    private val GX = BigInteger("B70E0CBD6BB4BF7F321390B94A03C1D356C21122343280D6115C1D21", 16)
    private val GY = BigInteger("BD376388B5F723FB4C22DFE6CD4375A05A07476444D5819985007E34", 16)
    private val N = BigInteger("FFFFFFFFFFFFFFFFFFFFFFFFFFFF16A2E0B8F03E13DD29455C5C2A3D", 16)
    private val TWO = BigInteger.valueOf(2)
    private val THREE = BigInteger.valueOf(3)

    private data class Point(val x: BigInteger?, val y: BigInteger?) {
        val isInfinity: Boolean get() = x == null || y == null
    }

    data class KeyPair(
        val privateD: ByteArray,
        val publicXY: ByteArray,
        val publicUncompressed: ByteArray
    )

    fun generateKeyPair(): KeyPair {
        val rng = SecureRandom()
        var d: BigInteger
        do {
            d = BigInteger(224, rng)
        } while (d <= BigInteger.ZERO || d >= N)

        val q = scalarMultiply(Point(GX, GY), d)
        val xBytes = q.x!!.toFixedBytes(28)
        val yBytes = q.y!!.toFixedBytes(28)
        val dBytes = d.toFixedBytes(28)
        val xy = xBytes + yBytes
        val uncompressed = byteArrayOf(0x04) + xy
        return KeyPair(dBytes, xy, uncompressed)
    }

    private fun pointDouble(p: Point): Point {
        if (p.isInfinity || p.y == BigInteger.ZERO) return Point(null, null)
        val x = p.x!!
        val y = p.y!!
        val num = THREE.multiply(x.pow(2)).add(A).mod(P)
        val den = TWO.multiply(y).modInverse(P)
        val lambda = num.multiply(den).mod(P)
        val rx = lambda.pow(2).subtract(TWO.multiply(x)).mod(P)
        val ry = lambda.multiply(x.subtract(rx)).subtract(y).mod(P)
        return Point(rx, ry)
    }

    private fun pointAdd(p: Point, q: Point): Point {
        if (p.isInfinity) return q
        if (q.isInfinity) return p
        if (p.x == q.x) {
            return if (p.y == q.y) pointDouble(p) else Point(null, null)
        }
        val num = q.y!!.subtract(p.y!!).mod(P)
        val den = q.x!!.subtract(p.x!!).modInverse(P)
        val lambda = num.multiply(den).mod(P)
        val rx = lambda.pow(2).subtract(p.x).subtract(q.x).mod(P)
        val ry = lambda.multiply(p.x.subtract(rx)).subtract(p.y).mod(P)
        return Point(rx, ry)
    }

    private fun scalarMultiply(g: Point, k: BigInteger): Point {
        var result = Point(null, null)
        var addend = g
        for (bit in 0 until k.bitLength()) {
            if (k.testBit(bit)) {
                result = pointAdd(result, addend)
            }
            addend = pointDouble(addend)
        }
        return result
    }

    private fun BigInteger.toFixedBytes(length: Int): ByteArray {
        val raw = toByteArray()
        return when {
            raw.size == length -> raw
            raw.size > length -> raw.copyOfRange(raw.size - length, raw.size)
            else -> ByteArray(length - raw.size) + raw
        }
    }
}
