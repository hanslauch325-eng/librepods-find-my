package me.kavishdevar.librepods.core.bluetooth.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import me.kavishdevar.librepods.core.bluetooth.MacAddress
import me.kavishdevar.librepods.core.bluetooth.verifyRPA
import me.kavishdevar.librepods.core.data.apple.AccessoryState
import me.kavishdevar.librepods.core.data.apple.DeviceColor
import me.kavishdevar.librepods.core.devices.AppleDevice
import me.kavishdevar.librepods.core.devices.Battery
import me.kavishdevar.librepods.core.devices.BatteryComponent
import me.kavishdevar.librepods.core.devices.BatterySource
import me.kavishdevar.librepods.core.devices.BatteryStatus
import me.kavishdevar.librepods.core.devices.ComponentStatus
import me.kavishdevar.librepods.core.devices.ConnectionState
import me.kavishdevar.librepods.core.devices.Device
import me.kavishdevar.librepods.core.devices.DeviceComponent
import me.kavishdevar.librepods.core.devices.DeviceComponentState
import me.kavishdevar.librepods.core.devices.format
import me.kavishdevar.librepods.core.devices.hasSameState
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@SuppressLint("MissingPermission")
class BLEManager(
    private val context: Context,
    private val scope: CoroutineScope,

    private var scanMode: Int,
    private var reportDelay: Long,

    private val getDevices: () -> Map<MacAddress, Device<*, *, *>>,

    private var irkMap: Map<MacAddress, ByteArray>,
    private var encKeyMap: Map<MacAddress, ByteArray>,
    private val findMyBud: (String) -> AppleDevice? = { null },
) {
    companion object {
        private const val TAG = "BLEManager"

        /**
         * Cooldown between two emissions for the same unpaired address.
         *
         * 2 s: short enough that the card reappears immediately after closing, long enough
         * to prevent flickering with 500 ms scan batches.
         */
        private const val UNPAIRED_EMIT_COOLDOWN_MS = 2_000L

        /**
         * After this duration without a new advertisement, the discovery is considered stale.
         *
         * When the user closes the case, the AirPods stop advertising. Without this timeout,
         * the proximity card would remain displayed indefinitely ("frozen").
         */
        private const val UNPAIRED_STALE_MS = 8_000L

        /**
         * Minimum RSSI required to trigger the pairing card.
         *
         * -30 dBm roughly corresponds to 5–10 cm distance — the case practically next to the phone.
         * Without this threshold, nearby AirPods belonging to others would also trigger the card,
         * since the advertisement is received by every device in range.
         *
         * Rough guidelines (strongly device-dependent): -20 ≈ 2 cm, -30 ≈ 10 cm, -40 ≈ 30 cm.
         */
        private const val UNPAIRED_MIN_RSSI = -30

        /** "RSSI unavailable" value reported by the controller. */
        private const val RSSI_UNAVAILABLE = 127

        /**
         * After this duration without an advertisement, the lid is considered closed.
         *
         * When closing the lid, AirPods generally do not send a final packet; they go to sleep
         * immediately. Without this reset, `caseLidOpen` stayed `true` indefinitely; because the
         * service and UI only react to the `false -> true` transition, the state change was missed
         * on the next open and the card did not appear.
         *
         * 5.5 s: in crowded BLE environments (many nearby phones/wearables), AirPods advertisements
         * can experience 3–4 s gaps even while the lid remains open. Waiting 5.5 s prevents false
         * open -> closed -> open flickers that otherwise cause bottom-popup loops.
         */
        private const val CASE_LID_STALE_MS = 5_500L

        /** Minimum interval between two scan restarts triggered by the watchdog. */
        private const val SCAN_RESTART_MIN_INTERVAL_MS = 10_000L

        /** Delay before downgrading (prevents flickering on brief screen-off/on toggles). */
        private const val ADAPTIVE_DOWNGRADE_DELAY_MS = 3_500L

        /** Android limits scan starts to 5 per 30 s — stay safely below it (max 4 / 28 s). */
        private const val RATE_LIMIT_WINDOW_MS = 28_000L
        private const val RATE_LIMIT_MAX_STARTS = 4

        /** Hardware batching window during screen-off standby (without active CPU flush). */
        private const val SCREEN_OFF_BATCH_DELAY_MS = 5_000L

        /** Short TTL caches to avoid unnecessary Binder IPCs and AES checks in crowded spaces. */
        private const val BONDED_CACHE_TTL_MS = 10_000L
        private const val RPA_MISS_CACHE_TTL_MS = 6_000L

        private val aesCipherLocal = ThreadLocal.withInitial {
            Cipher.getInstance("AES/ECB/NoPadding")
        }

        private val caseAdvListeners = java.util.concurrent.CopyOnWriteArraySet<CaseAdvListener>()



        fun addCaseAdvListener(listener: CaseAdvListener) {
            caseAdvListeners.add(listener)
        }

        fun removeCaseAdvListener(listener: CaseAdvListener) {
            caseAdvListeners.remove(listener)
        }

    }

    fun interface CaseAdvListener {
        fun onCaseAdv(macUpper: String, rssi: Int, plaintext: ByteArray)
    }

    /**
     * An AirPods advertisement that does not belong to any known device.
     *
     * Foundation for the proximity card during initial pairing: there is no `AppleDevice`
     * yet because Classic pairing has not happened.
     *
     * @param modelId two bytes from the proximity payload (`mfr[3] << 8 | mfr[4]`).
     *   Located **before** the encrypted 16-byte block and readable without `ENC_KEY`.
     *   Measured: `0x2720` on AirPods Pro 3.
     * @param pairedFlag `mfr[2]`. `1` = already belongs to a device, `0`/other = unpaired.
     */
    data class UnpairedAirPods(
        val address: String,
        val modelId: Int,
        val pairedFlag: Int,
        val rssi: Int,
        val seenAt: Long
    )

    private val _unpairedAirPods = MutableStateFlow<UnpairedAirPods?>(null)

    /** Most recently seen **unpaired** AirPods, or `null` if none are in range. */
    val unpairedAirPods: StateFlow<UnpairedAirPods?> = _unpairedAirPods.asStateFlow()

    private val bluetoothAdapter: BluetoothAdapter? by lazy {
        context.getSystemService(BluetoothManager::class.java)?.adapter
    }

    private val rpasByPublicMac = mutableMapOf<MacAddress, MutableSet<MacAddress>>()

    /** Timestamp when unpaired AirPods were last reported per address (cooldown). */
    private val unpairedLastEmit = mutableMapOf<MacAddress, Long>()

    /** Signature (flag/model/status) per address to detect changes. */
    private val lastUnpairedSignature = mutableMapOf<MacAddress, Int>()

    /** Mode only (flag + model) per address — bypasses the cooldown. */
    private val lastUnpairedMode = mutableMapOf<MacAddress, Int>()
    private val caseAddressByPublicMac = mutableMapOf<MacAddress, MutableSet<MacAddress>>()

    private val bondedCache = java.util.concurrent.ConcurrentHashMap<MacAddress, Pair<Boolean, Long>>()
    private val rpaMissCache = java.util.concurrent.ConcurrentHashMap<MacAddress, Long>()

    private var flushJob: Job? = null
    private var adaptiveTransitionJob: Job? = null

    /** Adaptive power-saving state (default behavior: 0 ms latency with screen on). */
    @Volatile
    private var screenInteractive = true
    @Volatile
    private var l2capConnected = false


    /** Currently active hardware scan state. */
    @Volatile
    private var activeScanMode: Int = Int.MIN_VALUE
    @Volatile
    private var activeReportDelay: Long = Long.MIN_VALUE

    /** Timestamps of recent scan starts to stay safely within Android's 5/30s limit. */
    private val recentStartTimestamps = ArrayDeque<Long>()

    /** Whether the scan is currently running; the watchdog restarts it otherwise. */
    @Volatile
    private var scanRunning = false

    /** `true` between [stop] and the next [start]. */
    @Volatile
    private var stopped = false

    /** Timestamp of the last start attempt, used to throttle the watchdog. */
    private var lastScanStartAt = 0L

    private val lastSeenMap = java.util.concurrent.ConcurrentHashMap<MacAddress, Long>()
    private var connectionTimeoutJob: Job? = null

    init {

        startTimeoutChecker()
        startUnpairedStalenessChecker()
        startCaseLidStalenessChecker()
        startScanWatchdog()
    }

    /**
     * Resets [unpairedAirPods] to `null` once no advertisement has arrived for a while.
     *
     * This dismisses the proximity card as soon as the case is closed — previously it stayed
     * visible indefinitely because the absence of packets was not an event.
     */
    private fun startUnpairedStalenessChecker() {
        scope.launch {
            while (isActive) {
                delay(1.seconds)
                val current = _unpairedAirPods.value ?: continue
                if (SystemClock.elapsedRealtime() - current.seenAt > UNPAIRED_STALE_MS) {
                    Log.i(TAG, "unpaired AirPods no longer in range — resetting state")
                    _unpairedAirPods.value = null
                }
            }
        }
    }

    /**
     * Resets [AppleState.caseLidOpen] once advertisements stop arriving.
     *
     * This is the counterpart to opening: the lid state is derived solely from advertisements,
     * and the absence of packets was not previously handled as an event. As a result, the last
     * observed state (usually "open", since closing generates no packet) remained stuck and the
     * next lid transition was not detected.
     */
    private fun startCaseLidStalenessChecker() {
        scope.launch {
            while (isActive) {
                delay(500L)
                val now = SystemClock.elapsedRealtime()

                getDevices().values.forEach { device ->
                    val appleDevice = device as? AppleDevice ?: return@forEach
                    if (!appleDevice.state.value.caseLidOpen) return@forEach

                    if (!scanRunning) return@forEach
                    val lastSeen = lastSeenMap[appleDevice.macAddress] ?: 0L
                    // A connected bud can remain IN_CASE long after the last open packet.
                    val staleThreshold = if (activeScanMode == ScanSettings.SCAN_MODE_LOW_POWER) {
                        maxOf(6_000L, availabilityTimeoutMs())
                    } else CASE_LID_STALE_MS
                    if (lastSeen == 0L || now - maxOf(lastSeen, lastScanStartAt) <= staleThreshold) return@forEach

                    Log.i(
                        TAG,
                        "no more advertisements — treating lid as closed " +
                            "(${appleDevice.macAddress.toRedactedString()})"
                    )
                    appleDevice.updateState { state ->
                        if (lastSeenMap[appleDevice.macAddress] == lastSeen) state.copy(caseLidOpen = false)
                        else state
                    }
                    reconcileScanState(immediate = false)
                }
            }
        }
    }

    /**
     * Restarts the scan if it should be running (not paused/stopped).
     */
    private fun startScanWatchdog() {
        scope.launch {
            while (isActive) {
                delay(8.seconds)

                if (scanRunning || stopped) continue
                if (!shouldBeScanning()) continue
                if (bluetoothAdapter?.isEnabled != true) continue
                if (SystemClock.elapsedRealtime() - lastScanStartAt < SCAN_RESTART_MIN_INTERVAL_MS) {
                    continue
                }

                Log.i(TAG, "BLE scan not running — restarting")
                reconcileScanState(immediate = true)
            }
        }
    }

    private val timeoutDuration = 5.seconds
    private fun availabilityTimeoutMs() =
        scanFreshnessMs(activeReportDelay)

    private fun startTimeoutChecker() {
        connectionTimeoutJob = scope.launch {
            while (isActive) {
                delay(timeoutDuration / 2)
                val currentTime = SystemClock.elapsedRealtime()

                val availTimeout = maxOf(availabilityTimeoutMs(), 8_000L)
                getDevices().values.forEach { device ->
                    val lastSeen = lastSeenMap[device.macAddress] ?: 0L
                    if (lastSeen > 0 && currentTime - lastSeen > availTimeout) {
                        when (device) {
                            is AppleDevice -> {
                                if (device.connectionState.value == ConnectionState.AVAILABLE) {
                                    Log.i(
                                        TAG,
                                        "Device ${device.macAddress.toRedactedString()} timed out (no packets received). setting to DISCONNECTED"
                                    )
                                    device.changeAvailability(ConnectionState.AVAILABLE, ConnectionState.DISCONNECTED)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private var scanCallback: ScanCallback = newScanCallback()

    private fun newScanCallback() = object : ScanCallback() {
        override fun onScanFailed(errorCode: Int) {
            if (scanCallback !== this || stopped) return
            activeScanMode = Int.MIN_VALUE
            activeReportDelay = Long.MIN_VALUE
            Log.w(TAG, "BLE scan failed ($errorCode), scheduling restart")
            scanRunning = false
            adaptiveTransitionJob?.cancel()
            adaptiveTransitionJob = scope.launch {
                delay(SCAN_RESTART_MIN_INTERVAL_MS)
                if (!stopped) reconcileScanState(immediate = true)
            }
        }

        override fun onScanResult(callbackType: Int, result: ScanResult) {
            if (scanCallback === this && scanRunning) processScanResult(result)
        }

        override fun onBatchScanResults(results: List<ScanResult?>?) {
            if (scanCallback !== this || !scanRunning) return
            results?.filterNotNull()?.forEach { processScanResult(it) }
        }
    }

    private data class TargetScanProfile(
        val shouldScan: Boolean,
        val mode: Int,
        val reportDelayMs: Long
    )

    private fun shouldBeScanning(): Boolean {
        if (stopped) return false
        // Screen off + L2CAP active: all live data flows over L2CAP, popup is off -> 0% BLE power
        if (!screenInteractive && l2capConnected) return false
        return true
    }

    // Keep one interactive scan profile across link and lid transitions.

    private fun computeTargetProfile(): TargetScanProfile {
        if (!shouldBeScanning()) {
            return TargetScanProfile(shouldScan = false, mode = ScanSettings.SCAN_MODE_LOW_POWER, reportDelayMs = 0L)
        }
        return when {
            // The first open packet must be caught before a lid transition is known.
            screenInteractive -> TargetScanProfile(
                shouldScan = true,
                mode = if (scanMode == ScanSettings.SCAN_MODE_LOW_POWER) {
                    ScanSettings.SCAN_MODE_LOW_POWER
                } else {
                    ScanSettings.SCAN_MODE_LOW_LATENCY
                },
                reportDelayMs = 0L
            )
            // Keep hardware batching while the screen is off.
            else -> TargetScanProfile(
                shouldScan = true,
                mode = ScanSettings.SCAN_MODE_LOW_POWER,
                reportDelayMs = SCREEN_OFF_BATCH_DELAY_MS
            )
        }
    }

    fun setScreenInteractive(interactive: Boolean) {
        if (screenInteractive == interactive) return
        screenInteractive = interactive
        // Upgrade immediately on screen-on (0 ms); debounce downgrade on screen-off
        reconcileScanState(immediate = interactive)
    }

    fun setL2capConnected(connected: Boolean) {
        if (l2capConnected == connected) return
        l2capConnected = connected
        // Upgrade immediately on disconnect (if screen is on); smoothly downgrade on connect
        reconcileScanState(immediate = !connected && screenInteractive)
    }


    private fun reconcileScanState(immediate: Boolean) {
        adaptiveTransitionJob?.cancel()
        adaptiveTransitionJob = null
        if (stopped) return

        val target = computeTargetProfile()
        if (!target.shouldScan) {
            if (!scanRunning) return
            if (immediate) {
                pauseScanOnly()
            } else {
                adaptiveTransitionJob = scope.launch {
                    delay(ADAPTIVE_DOWNGRADE_DELAY_MS)
                    if (!computeTargetProfile().shouldScan) pauseScanOnly()
                }
            }
            return
        }

        if (scanRunning && activeScanMode == target.mode && activeReportDelay == target.reportDelayMs) {
            return
        }

        val isUpgrade = !scanRunning || target.mode > activeScanMode || target.reportDelayMs < activeReportDelay
        val waitMs = when {
            immediate || isUpgrade -> rateLimitDelayMs()
            else -> maxOf(ADAPTIVE_DOWNGRADE_DELAY_MS, rateLimitDelayMs())
        }

        if (waitMs <= 0L) {
            applyScanProfile(target)
        } else {
            adaptiveTransitionJob = scope.launch {
                delay(waitMs)
                if (stopped) return@launch
                val fresh = computeTargetProfile()
                if (!fresh.shouldScan) {
                    pauseScanOnly()
                } else if (!scanRunning || activeScanMode != fresh.mode || activeReportDelay != fresh.reportDelayMs) {
                    applyScanProfile(fresh)
                }
            }
        }
    }

    @Synchronized
    private fun rateLimitDelayMs(): Long {
        val now = SystemClock.elapsedRealtime()
        while (recentStartTimestamps.isNotEmpty() && now - recentStartTimestamps.first() > RATE_LIMIT_WINDOW_MS) {
            recentStartTimestamps.removeFirst()
        }
        if (recentStartTimestamps.size < RATE_LIMIT_MAX_STARTS) return 0L
        return (RATE_LIMIT_WINDOW_MS - (now - recentStartTimestamps.first()) + 250L).coerceAtLeast(250L)
    }

    @Synchronized
    private fun recordScanStartTimestamp() {
        val now = SystemClock.elapsedRealtime()
        while (recentStartTimestamps.isNotEmpty() && now - recentStartTimestamps.first() > RATE_LIMIT_WINDOW_MS) {
            recentStartTimestamps.removeFirst()
        }
        recentStartTimestamps.addLast(now)
    }

    fun start() {
        stopped = false
        reconcileScanState(immediate = true)
    }

    private fun pauseScanOnly() {
        flushJob?.cancel()
        flushJob = null
        if (!scanRunning) return
        scanRunning = false
        activeScanMode = Int.MIN_VALUE
        activeReportDelay = Long.MIN_VALUE
        val bleScanner = bluetoothAdapter?.bluetoothLeScanner ?: return
        try {
            bleScanner.stopScan(scanCallback)
            Log.i(TAG, "paused BLE scan (screen=$screenInteractive, l2cap=$l2capConnected)")
        } catch (e: Exception) {
            Log.e(TAG, "error pausing BLE scan", e)
        }
    }

    private fun applyScanProfile(profile: TargetScanProfile) {
        if (!profile.shouldScan) {
            pauseScanOnly()
            return
        }
        val bleScanner = bluetoothAdapter?.bluetoothLeScanner
        if (bleScanner == null) {
            scanRunning = false
            Log.w(TAG, "error starting BLE scanner: not available")
            return
        }

        val wait = ScanBudget.reserve()
        if (wait > 0L) {
            adaptiveTransitionJob = scope.launch {
                delay(wait)
                reconcileScanState(immediate = true)
            }
            return
        }
        if (scanRunning) pauseScanOnly()
        scanCallback = newScanCallback()

        lastScanStartAt = SystemClock.elapsedRealtime()
        recordScanStartTimestamp()

        val scanSettings = ScanSettings.Builder()
            .setScanMode(profile.mode)
            .setMatchMode(ScanSettings.MATCH_MODE_AGGRESSIVE)
            .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
            .setNumOfMatches(ScanSettings.MATCH_NUM_MAX_ADVERTISEMENT)
            .setReportDelay(profile.reportDelayMs)
            .build()

        // Continuity can put a different message before Proximity Pairing.
        val appleProximityFilter = ScanFilter.Builder()
            .setManufacturerData(0x004C, byteArrayOf())
            .build()
        val dult = android.os.ParcelUuid.fromString("0000fcb2-0000-1000-8000-00805f9b34fb")
        val dultData = ScanFilter.Builder().setServiceData(dult, byteArrayOf()).build()
        val dultUuid = ScanFilter.Builder().setServiceUuid(dult).build()
        try {
            scanRunning = true
            activeScanMode = profile.mode
            activeReportDelay = profile.reportDelayMs
            bleScanner.startScan(
                listOf(appleProximityFilter, dultData, dultUuid),
                scanSettings,
                scanCallback
            )

            Log.i(
                TAG,
                "started adaptive BLE scan: mode=${profile.mode}, delay=${profile.reportDelayMs}ms " +
                    "(screen=$screenInteractive, l2cap=$l2capConnected)"
            )
        } catch (e: Exception) {
            scanRunning = false
            activeScanMode = Int.MIN_VALUE
            activeReportDelay = Long.MIN_VALUE
            if (e.message?.contains("too frequently") == true) {
                adaptiveTransitionJob?.cancel()
                adaptiveTransitionJob = scope.launch {
                    delay(6.seconds)
                    if (!stopped) reconcileScanState(immediate = true)
                }
            } else {
                Log.e(TAG, "error starting BLE scan", e)
            }
        }
    }

    fun stop() {
        stopped = true
        adaptiveTransitionJob?.cancel()
        adaptiveTransitionJob = null
        pauseScanOnly()
    }

    fun shutdown() {
        stop()
        connectionTimeoutJob?.cancel()
        connectionTimeoutJob = null

    }

    fun updateIrkMap(irkMap: Map<MacAddress, ByteArray>) {
        this.irkMap = irkMap

        rpaMissCache.clear()
    }

    fun updateEncKeyMap(encKeyMap: Map<MacAddress, ByteArray>) {
        this.encKeyMap = encKeyMap

        rpaMissCache.clear()
    }

    fun updateScanMode(scanMode: Int) {
        this.scanMode = scanMode
        if (!stopped) reconcileScanState(immediate = true)
    }

    fun updateReportDelay(reportDelay: Long) {
        this.reportDelay = reportDelay
        // Adaptive mode uses event-driven 0 ms on screen-on and 5000 ms hardware batching on screen-off.
        if (!stopped) reconcileScanState(immediate = false)
    }

    private fun processScanResult(result: ScanResult) {
        val macAddress = MacAddress(result.device.address)
        val observed = result.timestampNanos / 1_000_000L
        if (SystemClock.elapsedRealtime() - observed !in 0L..availabilityTimeoutMs()) return
        val appleData = result.scanRecord?.getManufacturerSpecificData(0x004C)
        if (appleData == null || appleData.firstOrNull()?.toInt() == 0x12) {
            findMyBud(macAddress.value.uppercase())?.reportBudSignal(observed)
            return
        }
        val manufacturerData = proximityFrame(appleData)
        if (manufacturerData == null) {
            if (!handleAppleCaseAdvertisement(macAddress, appleData, result.rssi) &&
                appleData.size in 5..26 && appleData[0].toInt() == 7 && appleData[2].toInt() == 0 &&
                resolveDeviceMac(macAddress) == null) reportUnpairedAirPods(macAddress, appleData, result.rssi)
            return
        }
        // resolveDeviceMac already has a time-limited negative cache.
        val deviceMac = resolveDeviceMac(macAddress)
        if (deviceMac != null) {
            if (observed < (lastSeenMap[deviceMac] ?: 0L)) return
            handleResolvedAppleBudsAdvertisement(deviceMac, manufacturerData, observed)
            if (isBonded(deviceMac)) (getDevices()[deviceMac] as? AppleDevice)?.reportBudSignal(observed)

            // Known does not mean bonded: after an unpair, LibrePods keeps the AirPods
            // in cache (IRK/ENC_KEY) while Android has forgotten them.
            if (!isBonded(deviceMac)) {
                reportUnpairedAirPods(deviceMac, manufacturerData, result.rssi)
            }
            return
        }

        if (manufacturerData.size >= 3 && (manufacturerData[0].toInt() and 0xFF) == 0x07) {
            Log.d(
                TAG,
                "unresolved 0x07 adv: mac=${macAddress.toRedactedString()} len=${manufacturerData.size} " +
                    "b1=0x${(manufacturerData[1].toInt() and 0xFF).toString(16)} " +
                    "b2=0x${(manufacturerData[2].toInt() and 0xFF).toString(16)} rssi=${result.rssi} " +
                    "irks=${irkMap.size}"
            )
        }

        // Not a known device.
        //
        // Deliberately does **not** filter on `mfr[2]`: a device unpaired in Android often
        // still considers itself paired and continues advertising `0x01` there. Filtering
        // strictly by that flag would never detect such AirPods.
        //
        // Instead of a permanent blocklist, a cooldown is used so the card can reappear
        // after being dismissed.
        if (reportUnpairedAirPods(macAddress, manufacturerData, result.rssi)) {
            return
        }


    }

    /** Whether the device is currently bonded in Android (10s TTL cache to avoid Binder IPC spam). */
    private fun isBonded(mac: MacAddress): Boolean {
        val now = SystemClock.elapsedRealtime()
        bondedCache[mac]?.let { (cached, ts) ->
            if (now - ts < BONDED_CACHE_TTL_MS) return cached
        }
        val result = try {
            bluetoothAdapter?.getRemoteDevice(mac.value)?.bondState ==
                android.bluetooth.BluetoothDevice.BOND_BONDED
        } catch (_: Exception) {
            false
        }
        if (bondedCache.size > 128) bondedCache.clear()
        bondedCache[mac] = result to now
        return result
    }

    /**
     * Reports a proximity advertisement that does not belong to any bonded device.
     *
     * Only the unencrypted header of the payload is inspected; the trailing 16-byte AES block
     * is left untouched because decrypting it requires `ENC_KEY` from the AACP magic keys,
     * which is unavailable for an unpaired device.
     *
     * Instead of a permanent blocklist, a per-address **cooldown** is used so the card can
     * reappear after being dismissed.
     *
     * @return `true` if the advertisement was handled as unpaired AirPods.
     */
    private fun reportUnpairedAirPods(mac: MacAddress, data: ByteArray, rssi: Int): Boolean {
        if (data.size < 5) return false
        if ((data[0].toInt() and 0xFF) != 0x07) return false

        val pairedFlag = data[2].toInt() and 0xFF
        // Exclude standalone charging-case advertisements — already handled by
        // [handleAppleCaseAdvertisement].
        if (pairedFlag == 0x06) return false

        // Check proximity **before** applying the cooldown: this ensures the card only triggers
        // when the device is genuinely close and weak sightings do not consume the cooldown.

        if (rssi == RSSI_UNAVAILABLE) return true
        if (rssi < UNPAIRED_MIN_RSSI) return true

        // Never report already-bonded devices as pairing candidates — even if the
        // advertisement arrives via an RPA and IRK resolution fails.
        if (isBonded(mac)) return true
        // Model ID 0 is not a real device.
        val modelId = ((data[3].toInt() and 0xFF) shl 8) or (data[4].toInt() and 0xFF)
        if (modelId == 0) return false

        // Diagnostic aid: log changes to address, flag, model, or status so we can see
        // what a double-tap changes in the advertisement.
        val status = if (data.size > 5) data[5].toInt() and 0xFF else -1
        val signature = (pairedFlag shl 16) or (modelId shl 8) or (status and 0xFF)
        if (lastUnpairedSignature.put(mac, signature) != signature) {
            Log.i(
                TAG,
                "Proximity ad changed: addr=${mac.value} flag=0x${pairedFlag.toString(16)} " +
                    "model=0x${modelId.toString(16)} status=0x${status.toString(16)}"
            )
        }

        val now = SystemClock.elapsedRealtime()

        // Pairing-mode transitions must bypass the cooldown.
        // Observed: `flag` jumps from 0x1 to 0x7 and back for ~15 ms. If that falls
        // within the cooldown window, the only usable moment is dropped.
        // Only mode and model count — the status byte toggles continuously (lid bit).
        val modeSignature = (pairedFlag shl 8) or modelId
        val modeChanged = lastUnpairedMode.put(mac, modeSignature) != modeSignature

        val last = unpairedLastEmit[mac] ?: 0L
        if (!modeChanged && now - last < UNPAIRED_EMIT_COOLDOWN_MS) return true
        unpairedLastEmit[mac] = now

        val discovery = UnpairedAirPods(
            address = mac.value,
            modelId = modelId,
            pairedFlag = pairedFlag,
            rssi = rssi,
            seenAt = now
        )
        Log.i(
            TAG,
            "unpaired AirPods: modelId=0x${modelId.toString(16)} " +
                "pairedFlag=0x${pairedFlag.toString(16)} rssi=$rssi"
        )
        _unpairedAirPods.value = discovery
        return true
    }

    private fun resolveDeviceMac(bleMac: MacAddress): MacAddress? {
        val devices = getDevices()
        var deviceMac: MacAddress? = devices[bleMac]?.macAddress

        if (deviceMac == null) {
            rpasByPublicMac.forEach { (address, addresses) ->
                if (addresses.contains(bleMac)) deviceMac = address
            }
        }

        if (deviceMac == null) {
            val now = SystemClock.elapsedRealtime()
            val lastMiss = rpaMissCache[bleMac]
            if (lastMiss == null || now - lastMiss >= RPA_MISS_CACHE_TTL_MS) {
                irkMap.forEach { (macAddress, irk) ->
                    if (verifyRPA(bleMac.value, irk)) {
                        Log.i(TAG, "new RPA verified for device ${macAddress.toRedactedString()}")
                        deviceMac = macAddress
                        rpasByPublicMac.getOrPut(macAddress) { mutableSetOf() }.add(bleMac)
                        rpaMissCache.remove(bleMac)
                    }
                }
                if (deviceMac == null) {
                    if (rpaMissCache.size >= 1024) {
                        rpaMissCache.entries.removeIf { (_, ts) -> now - ts >= RPA_MISS_CACHE_TTL_MS }
                        if (rpaMissCache.size >= 1024) rpaMissCache.clear()
                    }
                    rpaMissCache[bleMac] = now
                }
            }
        }

        return devices[deviceMac]?.macAddress
    }

    @Suppress("unused", "UnusedVariable")
    private fun handleResolvedAppleBudsAdvertisement(
        publicMac: MacAddress,
        data: ByteArray,
        observed: Long
    ) {
        val encrypted = data.copyOfRange(data.size - 16, data.size)

        val plaintext = try {
            val key = encKeyMap[publicMac] ?: return
            val cipher = aesCipherLocal.get() ?: Cipher.getInstance("AES/ECB/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"))
            cipher.doFinal(encrypted)
        } catch (_: Exception) {
            Log.e(TAG, "error decrypting data for device ${publicMac.toRedactedString()}")
            return
        }

        if (plaintext == null) {
            Log.e(TAG, "decrypted data is null for device ${publicMac.toRedactedString()}")
        }

        lastSeenMap[publicMac] = observed
        val paired = data[2].toInt() == 1
        val modelId = ((data[3].toInt() and 0xFF) shl 8) or (data[4].toInt() and 0xFF)

        val status = data[5].toInt() and 0xFF
        val lid = data[8].toInt() and 0xFF
        val color = DeviceColor.fromProximity(data[9])
        val state = AccessoryState.fromProximity(data[10])

        val primaryLeft = ((status shr 5) and 0x01) == 1
        val thisInCase = ((status shr 6) and 0x01) == 1
        val xorFactor = primaryLeft xor thisInCase

        val isLeftInEar = if (xorFactor) (status and 0x08) != 0 else (status and 0x02) != 0
        val isRightInEar = if (xorFactor) (status and 0x02) != 0 else (status and 0x08) != 0

        val isFlipped = !primaryLeft

        val leftByteIndex = if (isFlipped) 2 else 1
        val rightByteIndex = if (isFlipped) 1 else 2

        val batteries = buildSet {
            for ((component, index) in listOf(
                BatteryComponent.CASE to 3,
                BatteryComponent.LEFT to leftByteIndex,
                BatteryComponent.RIGHT to rightByteIndex
            )) {
                val raw = plaintext[index].toInt() and 0xFF
                if (raw == 0xFF) continue
                val charging = raw and 0x80 != 0
                add(
                    Battery(
                        component = component,
                        level = raw and 0x7F,
                        status = if (charging) BatteryStatus.CHARGING else BatteryStatus.NOT_CHARGING,
                        source = BatterySource.BUDS_ADVERT,
                        timestamp = System.currentTimeMillis()
                    )
                )
            }
        }

        // The lid bit in the advertisement is the primary source. Previously a component
        // also had to report "charging" (caseCanBeOpen) — if the case was empty or the buds
        // were full, the flag stayed false and the card never appeared even with the lid open.
        // Checking that at least one bud is not in ear is sufficient: then the lid is truly
        // open and the advertisements are coming from the case.
        val lidBitOpen = ((lid shr 3) and 0x01) == 0
        val lidOpen = lidBitOpen && (thisInCase || !isLeftInEar || !isRightInEar)

        val device = (getDevices()[publicMac] as? AppleDevice)

        if (device != null) {
            val previousState = device.state.value

            val updates = batteries.associateBy { it.component }
            val merged = (previousState.battery.filterNot { it.component in updates } + updates.values).toSet()

            val chargingBuds = batteries.filter {
                it.status == BatteryStatus.CHARGING || it.status == BatteryStatus.OPTIMIZED_CHARGING
            }.map { it.component }
            val leftCharging = BatteryComponent.LEFT in chargingBuds
            val rightCharging = BatteryComponent.RIGHT in chargingBuds
            val isConnected = device.connectionState.value == ConnectionState.CONNECTED
            val bleComponents =
                setOf(
                    DeviceComponentState(
                        component = DeviceComponent.LEFT,
                        status = if (leftCharging) ComponentStatus.IN_CASE else if (isLeftInEar) ComponentStatus.IN_EAR else ComponentStatus.OUT_OF_EAR
                    ),
                    DeviceComponentState(
                        component = DeviceComponent.RIGHT,
                        status = if (rightCharging) ComponentStatus.IN_CASE else if (isRightInEar) ComponentStatus.IN_EAR else ComponentStatus.OUT_OF_EAR
                    )
                )

            // Atomic state update: battery, componentState, and caseLidOpen in ONE emission step,
            // so the bottom popup trigger never sees caseLidOpen=true with stale IN_EAR or empty
            // battery!
            device.updateState { cur ->
                cur.copy(
                    battery = (cur.battery.filterNot { it.component in updates } + updates.values).toSet(),
                    primaryComponent = if (isConnected || leftCharging || rightCharging) cur.primaryComponent
                        else if (primaryLeft) DeviceComponent.LEFT else DeviceComponent.RIGHT,
                    state = state,
                    caseLidOpen = lidOpen,
                    componentState = if (isConnected && cur.componentState.isNotEmpty() &&
                        !(lidOpen && leftCharging && rightCharging)) cur.componentState else bleComponents
                )
            }

            if (!previousState.battery.hasSameState(merged)) {
                Log.d(
                    TAG,
                    "battery changed for ${device.macAddress.toRedactedString()}: ${device.state.value.battery.format()}"
                )
            }

            val nextPrimary = device.state.value.primaryComponent
            if (previousState.primaryComponent != nextPrimary) {
                Log.d(TAG, "primary component changed for ${device.macAddress.toRedactedString()}: $nextPrimary")
            }

            if (previousState.state != state) {
                Log.d(TAG, "state changed for ${device.macAddress.toRedactedString()}: $state")
            }

            if (previousState.caseLidOpen != lidOpen) {
                Log.d(TAG, "case lid open changed for ${device.macAddress.toRedactedString()}: $lidOpen")
                // Lid changes no longer require a scanner restart.
            }

            if (device.metadata.value.color != color) {
                device.updateMetadata {
                    it.copy(
                        color = color
                    )
                }
            }

            if (device.connectionState.value == ConnectionState.DISCONNECTED) {
                device.changeAvailability(ConnectionState.DISCONNECTED, ConnectionState.AVAILABLE)
            }
        } else {
            Log.w(
                TAG,
                "that's weird! (device is not apple but has magic keys?)"
            )
            Log.d(
                TAG,
                "received advertisement from ${publicMac.toRedactedString()}: " +
                    "lidOpen=$lidOpen, state=${if (state == AccessoryState.Unknown) data[10].toHexString() else state}, " +
                    "isLeftInEar=$isLeftInEar, isRightInEar=$isRightInEar" + ", batteries=$batteries"
            )
        }
    }

    private fun handleAppleCaseAdvertisement(caseMac: MacAddress, data: ByteArray, rssi: Int): Boolean {
        var offset = 0
        while (offset + 2 <= data.size) {
            val kind = data[offset].toInt() and 0xFF
            val rawLength = data[offset + 1].toInt() and 0xFF
            val length = rawLength and 0x1F
            val payloadStart = offset + 2
            val payloadEnd = payloadStart + length

            if (payloadEnd > data.size) break

            if (kind == 0x07 && length >= 17 && data[payloadStart] == 0x06.toByte()) {
                val encrypted = data.copyOfRange(payloadStart + 1, payloadStart + 17)

                for ((publicMac, key) in encKeyMap.toMap()) {
                    val plaintext = try {
                        val cipher = aesCipherLocal.get() ?: Cipher.getInstance("AES/ECB/NoPadding")
                        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"))
                        cipher.doFinal(encrypted)
                    } catch (_: Exception) {
                        continue
                    }

                    if (!isValidCasePlaintext(plaintext)) continue

                    if (rssi != RSSI_UNAVAILABLE && caseAdvListeners.isNotEmpty()) {
                        val macUpper = caseMac.value.uppercase(java.util.Locale.US)
                        caseAdvListeners.forEach { listener ->
                            runCatching { listener.onCaseAdv(macUpper, rssi, plaintext) }
                        }
                    }

                    val oldCaseMac = caseAddressByPublicMac[publicMac]?.firstOrNull()
                    if (oldCaseMac != caseMac) {
                        caseAddressByPublicMac[publicMac] = mutableSetOf(caseMac)
                        if (oldCaseMac != null) {
                            caseAddressByPublicMac[publicMac]?.add(oldCaseMac)
                        }
                    }



                    val batteries = buildSet {
                        for ((component, index) in listOf(
                            BatteryComponent.CASE to 3,
                            BatteryComponent.LEFT to 4,
                            BatteryComponent.RIGHT to 5
                        )) {
                            val raw = plaintext[index].toInt() and 0xFF
                            if (raw == 0xFF) continue
                            val charging = raw and 0x80 != 0
                            add(
                                Battery(
                                    component,
                                    raw and 0x7F,
                                    if (charging) BatteryStatus.CHARGING else BatteryStatus.NOT_CHARGING,
                                    BatterySource.CASE_ADVERT,
                                    System.currentTimeMillis()
                                )
                            )
                        }
                    }

                    if (batteries.isNotEmpty()) {
                        val device = (getDevices()[publicMac] as? AppleDevice) ?: continue
                        val previousState = device.state.value

                        val updates = batteries.associateBy { it.component }
                    val merged = (previousState.battery.filterNot { it.component in updates } + updates.values).toSet()
                    device.updateState { state ->
                        state.copy(battery = (state.battery.filterNot { it.component in updates } + updates.values).toSet())
                    }

                        if (!previousState.battery.hasSameState(merged)) {
                            Log.d(
                                TAG,
                                "battery changed for ${device.macAddress.toRedactedString()} from case: ${device.state.value.battery.format()}"
                            )
                        }
                    }

                    return true
                }
            }
            offset = payloadEnd
        }
        return false
    }

    private fun isValidCasePlaintext(pt: ByteArray): Boolean {
        if (pt.size != 16) return false
        if (pt[1] != 0x20.toByte() || pt[15] != 0.toByte()) return false
        return (3..5).all { index ->
            val battery = pt[index].toInt() and 0xFF
            battery == 0xFF || (battery and 0x7F) <= 100
        }
    }

    fun getCandidateDevicesForProxConnect(): List<Pair<AppleDevice, AccessoryState>> {
        val now = SystemClock.elapsedRealtime()
        return getDevices().values
            .filterIsInstance<AppleDevice>()
            .mapNotNull { device ->
                val lastSeen = lastSeenMap[device.macAddress] ?: return@mapNotNull null
                val accState = device.state.value.state

                val isFresh = now - lastSeen in 0L..timeoutDuration.inWholeMilliseconds
                val isNotConnectedLocally = device.connectionState.value != ConnectionState.CONNECTED &&
                    device.connectionState.value != ConnectionState.CONNECTING
                val hasBudInEar = device.state.value.componentState.any { it.status == ComponentStatus.IN_EAR }

                if (isFresh && isNotConnectedLocally && hasBudInEar) {
                    device to accState
                } else {
                    null
                }
            }
    }
}
