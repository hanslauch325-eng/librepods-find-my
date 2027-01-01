package me.kavishdevar.librepods.services

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.annotation.SuppressLint
import android.app.ActivityOptions
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.appwidget.AppWidgetManager
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.BatteryManager
import android.graphics.drawable.Icon
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.ParcelUuid
import android.os.ext.SdkExtensions
import android.provider.Settings
import android.telecom.TelecomManager
import android.telecom.VideoProfile
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import android.util.Log
import android.view.View
import android.view.accessibility.AccessibilityManager
import android.widget.RemoteViews
import android.widget.Toast
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.HeartRateRecord
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.seconds
import me.kavishdevar.librepods.LibrePodsApplication
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.audio.EldDecoder
import me.kavishdevar.librepods.audio.WavWriter
import me.kavishdevar.librepods.audio.virtualmic.VirtualMicManager
import me.kavishdevar.librepods.core.privileged.ShizukuHeadTracker
import me.kavishdevar.librepods.core.bluetooth.MacAddress
import me.kavishdevar.librepods.core.bluetooth.aacp.types.AudioSourceType
import me.kavishdevar.librepods.core.bluetooth.aacp.types.ControlCommandIdentifier
import me.kavishdevar.librepods.core.bluetooth.aacp.types.MagicKeyType
import me.kavishdevar.librepods.core.bluetooth.ble.BLEManager
import me.kavishdevar.librepods.core.data.apple.AccessoryState
import me.kavishdevar.librepods.core.data.apple.BuddyState
import me.kavishdevar.librepods.workout.HeartRateZone
import me.kavishdevar.librepods.workout.WorkoutState
import me.kavishdevar.librepods.core.data.heartrate.HeartRateSample
import me.kavishdevar.librepods.core.data.recording.Recording
import me.kavishdevar.librepods.core.devices.AirPodsModel
import me.kavishdevar.librepods.core.devices.AirPodsSpecs
import me.kavishdevar.librepods.core.devices.AppleDevice
import me.kavishdevar.librepods.core.devices.AppleSettings
import me.kavishdevar.librepods.core.devices.AppleState
import me.kavishdevar.librepods.core.devices.BatteryComponent
import me.kavishdevar.librepods.core.devices.BatteryStatus
import me.kavishdevar.librepods.core.devices.ComponentStatus
import me.kavishdevar.librepods.core.devices.ConnectionState
import me.kavishdevar.librepods.core.devices.Device
import me.kavishdevar.librepods.core.devices.DeviceComponent
import me.kavishdevar.librepods.core.devices.DeviceComponentState
import me.kavishdevar.librepods.core.devices.format
import me.kavishdevar.librepods.core.devices.hasSameState
import me.kavishdevar.librepods.core.utils.redactMac
import me.kavishdevar.librepods.data.app.LibrePodsIntents
import me.kavishdevar.librepods.database.app.AppSettingsEntity
import me.kavishdevar.librepods.presentation.activities.MainActivity
import me.kavishdevar.librepods.presentation.overlays.IslandType
import me.kavishdevar.librepods.presentation.overlays.IslandWindow
import me.kavishdevar.librepods.presentation.overlays.ProximityCardWindow
import me.kavishdevar.librepods.presentation.widgets.BatteryWidget
import me.kavishdevar.librepods.presentation.widgets.CouiWidgetRenderer
import me.kavishdevar.librepods.presentation.widgets.NoiseControlWidget
import me.kavishdevar.librepods.utils.MediaController
import me.kavishdevar.librepods.utils.calculateLevel
import java.time.ZoneOffset
import kotlin.collections.getOrNull
import kotlin.time.Duration
import kotlin.time.toJavaInstant

private const val TAG = "LibrePodsService"

@SuppressLint("MissingPermission")
class LibrePodsService: Service() {
    inner class LocalBinder : Binder() {
        fun getService(): LibrePodsService = this@LibrePodsService
    }

    private val binder = LocalBinder()

    private val _devices = MutableStateFlow<Map<MacAddress, Device<*, *, *>>>(emptyMap())
    val devices = _devices.asStateFlow()

    private val serviceCoroutineScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    val irkMap = mutableMapOf<MacAddress, ByteArray>()
    val encKeyMap = mutableMapOf<MacAddress, ByteArray>()

    private val eldDecoder = EldDecoder()

    private val wavWriters = mutableMapOf<Recording, WavWriter>()

    private val virtualMic = VirtualMicManager(this, serviceCoroutineScope)

    private val appleRepository by lazy {
        (application as LibrePodsApplication).appleRepository
    }

    private val appDataRepository by lazy {
        (application as LibrePodsApplication).appDataRepository
    }

    private val widgetConfigRepository by lazy {
        (application as LibrePodsApplication).widgetConfigRepository
    }

    private val heartRateRepository by lazy {
        (application as LibrePodsApplication).heartRateRepository
    }

    /** Active workout — shared with the workout screen. */
    private val workoutManager by lazy {
        (application as LibrePodsApplication).workoutManager
    }

    /** "Notify When Left Behind" monitor — shared with the standard Find My UI. */
    private val leftBehindMonitor by lazy {
        (application as LibrePodsApplication).leftBehindMonitor
    }

    private val ownerKeepAliveManager by lazy {
        (application as LibrePodsApplication).ownerKeepAliveManager
    }


    @Volatile private var knownBudAddresses: Set<String> = emptySet()

    private fun watchBudAddresses() {
        serviceCoroutineScope.launch {
            while (isActive) {
                knownBudAddresses = runCatching {
                    val table = me.kavishdevar.librepods.findmy.FindMyBeaconMatcher.loadAndDeriveTable(applicationContext)
                    table.byMac.filterValues { hits ->
                        hits.isNotEmpty() && hits.all { it.kind == me.kavishdevar.librepods.findmy.NearbyTargetKind.LEFT_BUD ||
                            it.kind == me.kavishdevar.librepods.findmy.NearbyTargetKind.RIGHT_BUD }
                    }.keys.toSet()
                }.getOrDefault(emptySet())
                delay(60_000L)
            }
        }
    }

    private val bleManager by lazy {
        BLEManager(
            context = this,
            scope = serviceCoroutineScope,

            scanMode = ScanSettings.SCAN_MODE_BALANCED,
            reportDelay = 0L,

            getDevices = { devices.value },

            irkMap = irkMap,
            encKeyMap = encKeyMap,
            findMyBud = { address ->
                if (address in knownBudAddresses) devices.value.values.filterIsInstance<AppleDevice>().singleOrNull()
                else null
            }
        )
    }

    @Suppress("unused")
    private val recordingRepository by lazy {
        (application as LibrePodsApplication).recordingRepository
    }

    private val healthConnectClient by lazy {
        (application as LibrePodsApplication).healthConnectClient
    }

    private val islandWindow: IslandWindow by lazy {
        (application as LibrePodsApplication).islandWindow
    }

    private val proximityCardWindow: ProximityCardWindow by lazy {
        (application as LibrePodsApplication).proximityCardWindow
    }

    private val colorOsLiveUpdateManager: ColorOsLiveUpdateManager by lazy {
        ColorOsLiveUpdateManager(applicationContext)
    }

    /** `true` if the currently visible card came from [observeUnpairedAirPods]. */
    private var unpairedCardShown = false

    /** Timestamp when the card was last shown via the unpaired path. */
    private var unpairedCardShownAt = 0L

    /** Delayed closing of the card after closing the lid. */
    private var lidCloseJob: Job? = null

    // The pending close and battery updates belong to this device only.
    private var lastBottomPopupShownMac: String? = null

    /** MAC addresses for which the current low-case-battery warning was already shown. */
    private val lowBatteryCaseWarningsShown = mutableSetOf<String>()

    /**
     * Device for which Conversation Awareness paused media playback.
     *
     * Only if **we** paused playback will it be resumed later — a user-initiated pause
     * (or pausing when removing buds) must not be overridden.
     */
    private var conversationPauseDevice: MacAddress? = null

    /** Ongoing startup attempt for automatic heart-rate monitoring. */
    private var heartRateStartJob: Job? = null

    /** Delayed disconnect when buds were removed from the ear. */
    private var earRemovalJob: Job? = null

    /** Grace period before "not in ear" actually disconnects (guards against false readings). */
    private val earRemovalGraceMs = 5_000L

    /** Avoid immediate reconnect after deliberately disconnecting due to "not wearing". */
    private val autoConnectAfterEarRemovalMs = 120_000L

    /** Minimum interval between two disconnects due to "not wearing". */
    private val earRemovalDisconnectCooldownMs = 5 * 60_000L

    /** Timestamp of the last disconnect due to "not wearing". */
    private var lastEarRemovalDisconnectAt: Long = 0L

    /** Timestamp until which automatic reconnection should be suppressed. */
    private val reconnectBlocks = java.util.concurrent.ConcurrentHashMap<MacAddress, MutableStateFlow<Long>>()
    private fun reconnectBlock(mac: MacAddress) = reconnectBlocks.computeIfAbsent(mac) { MutableStateFlow(0L) }

    /**
     * Devices where BOTH buds have already been detected in-ear (`EarPresence.FULL`) since
     * being taken out of the case. Only then does `disconnectWhenNotWearing` disconnect audio
     * when both buds are removed — and remains armed even if one bud is briefly reinserted
     * and removed again, until the buds are placed back into the case.
     */
    private val armedForEarRemoval = java.util.concurrent.ConcurrentHashMap.newKeySet<MacAddress>()

    /**
     * Devices whose audio was disconnected due to `disconnectWhenNotWearing` while both buds
     * are out of the ears and have NOT yet been returned to the case.
     * While this flag is set, A2DP must not automatically reconnect — only when at least one
     * bud is detected `IN_EAR` again or the buds are placed `IN_CASE`.
     */
    private val outOfEarA2dpBlocked = java.util.concurrent.ConcurrentHashMap.newKeySet<MacAddress>()

    /** Counts heart-rate samples so not every single one is written to the log. */
    private var heartRateLogCounter: Long = 0L

    /** Wait time for the first reading after a start attempt. */
    private val hrmStartTimeoutMs = 10_000L

    /** Number of start retries before giving up. */
    private val hrmStartAttempts = 6

    /** `LISTENING_MODE` value for Transparency (1 = Off, 2 = ANC, 3 = Transparency, 4 = Adaptive). */
    private val listeningModeTransparency = 3.toByte()

    /**
     * Requests bonding as soon as the advertisement reports pairing mode.
     *
     * `mfr[2] == 0x01` means "not ready yet"; once the user performs the gesture,
     * the value changes (observed: `0x07`). The address reported alongside it is the
     * public BD_ADDR — directly usable without discovery.
     */
    private fun maybeStartBond(discovery: BLEManager.UnpairedAirPods) {
        if (!autoPairingEnabled) return
        if (discovery.pairedFlag == 0x01) return
        if (bondRequestedFor == discovery.address) return

        val now = System.currentTimeMillis()
        if (now - lastBondAttemptAt < bondRetryCooldownMs) return
        bondRequestedFor = discovery.address
        lastBondAttemptAt = now
        // Suppress card until bonding completes.
        suppressCardUntil = now + bondTimeoutMs + 5_000L
        // Double tap detected — dismiss the instruction card immediately.
        proximityCardWindow.close()

        // Do not run Binder calls on the main thread: createBond() and bondState can
        // block and triggered an ANR in traces.
        serviceCoroutineScope.launch(Dispatchers.IO) {
            val adapter = getSystemService(BluetoothManager::class.java)?.adapter ?: return@launch
            val device = runCatching { adapter.getRemoteDevice(discovery.address) }.getOrNull()
                ?: return@launch
            if (device.bondState != BluetoothDevice.BOND_NONE) return@launch

            Log.i(
                TAG,
                "Pairing mode detected (flag=0x${discovery.pairedFlag.toString(16)}) — " +
                    "createBond(${discovery.address})"
            )
            LibrePodsAccessibilityService.beginPairing(device.name)
            val started = device.createBond()
            Log.i(TAG, "Pairing: createBond() -> $started")
            if (!started) {
                LibrePodsAccessibilityService.autoConfirmPairing = false
                return@launch
            }

            // Wait for completion.
            //
            // This is the actual fix: without this check, an aborted bond left the stack
            // stuck in BT_BOND_STATE_BONDING. Afterward, `reject_bond_request_during_bonding`
            // rejects every subsequent pairing attempt — even normal ones via Android Settings.
            val deadline = System.currentTimeMillis() + bondTimeoutMs
            while (System.currentTimeMillis() < deadline) {
                delay(500)
                if (device.bondState == BluetoothDevice.BOND_BONDED) {
                    Log.i(TAG, "Pairing: successfully bonded (${discovery.address})")
                    LibrePodsAccessibilityService.autoConfirmPairing = false
                    suppressCardUntil = 0L
                    pairingFlowStartedAt = 0L
                    proximityCardWindow.close()
                    return@launch
                }
            }

            Log.w(TAG, "Pairing: timeout — cancelling bond so the stack is freed")
            LibrePodsAccessibilityService.autoConfirmPairing = false
            runCatching {
                val method = BluetoothDevice::class.java.getMethod("cancelBondProcess")
                method.isAccessible = true
                method.invoke(device)
            }.onFailure {
                Log.w(TAG, "Pairing: cancelBondProcess not available (${it.javaClass.simpleName})")
            }
            // Only allow a new attempt after the cooldown.
            bondRequestedFor = null
            suppressCardUntil = 0L
            pairingFlowStartedAt = 0L
        }
    }

    /**
     * Shows the proximity card for **unpaired** AirPods as well.
     *
     * The existing path in [observeConnectionState] strictly requires an [AppleDevice] —
     * i.e., an existing Classic bond. During first-time pairing that does not exist yet,
     * so no card was ever shown. This collector evaluates [BLEManager.unpairedAirPods] instead.
     */
    private fun observeUnpairedAirPods() {
        serviceCoroutineScope.launch {
            bleManager.unpairedAirPods.collect { discovery ->
                if (discovery == null) {
                    // Case closed or out of range — only close the card if it originated
                    // from this path (otherwise a card for a paired device would be closed too).
                    //
                    // Do NOT close while a pairing search is active: Classic discovery stops
                    // LE scanning on many controllers, causing advertisements to drop out and
                    // the card to flicker closed and open every second.
                    if (unpairedCardShown && pairingDiscoveryReceiver == null) {
                        unpairedCardShown = false
                        Log.i(TAG, "Unpaired AirPods no longer visible — closing card")
                        proximityCardWindow.close()
                    }
                    bondRequestedFor = null
                    pairingFlowStartedAt = 0L
                    return@collect
                }

                // ── Link guard ─────────────────────────────────────────────────
                //
                // Do not show the card while an AACP/L2CAP link is active — and only after the
                // grace period following the last one. Otherwise it pops up every second because
                // AirPods repeat the lid status in every advertisement and the app reconnects
                // immediately after every drop.
                if (!proximityCardAllowed()) return@collect
                // If the card has been stuck for over a minute, the isVisible guard blocks any
                // further display. Force-close it.
                if (proximityCardWindow.isVisible && unpairedCardShown &&
                    System.currentTimeMillis() - unpairedCardShownAt > 60_000L
                ) {
                    Log.i(TAG, "Proximity card stuck for >60 s — closing")
                    unpairedCardShown = false
                    proximityCardWindow.close()
                    return@collect
                }
                // Check bond request even when the card is already visible — otherwise the
                // transition to flag=0x07 after the double tap would never be observed.
                maybeStartBond(discovery)

                // Do not show the card during dialog confirmation — it would cover the system
                // dialog that the accessibility service is about to interact with.
                if (LibrePodsAccessibilityService.autoConfirmPairing) return@collect
                if (System.currentTimeMillis() < suppressCardUntil) return@collect

                // Pairing flow in progress: do not show the card again. It was already shown
                // with the instruction and would otherwise cover the system dialog.
                if (pairingFlowStartedAt > 0L) {
                    if (System.currentTimeMillis() - pairingFlowStartedAt < pairingFlowMaxMs) {
                        return@collect
                    }
                    pairingFlowStartedAt = 0L
                }

                // An already known device takes precedence; suppress popup in landscape orientation.
                if (proximityCardWindow.isVisible) return@collect
                if (me.kavishdevar.librepods.xposed.coloros.isDisplayLandscape(this@LibrePodsService)) {
                    return@collect
                }

                val model = AirPodsModel.fromProximityModelId(discovery.modelId)
                val spec = AirPodsSpecs.getSpec(model)
                Log.i(
                    TAG,
                    "Unpaired AirPods detected: modelId=0x${discovery.modelId.toString(16)} " +
                        "→ $model (rssi=${discovery.rssi})"
                )
                unpairedCardShown = true
                unpairedCardShownAt = System.currentTimeMillis()
                proximityCardWindow.show(
                    name = spec.name,
                    batteries = emptySet(),
                    spec = spec,
                    onConnect = { showPairingInstruction(discovery, model) },
                    airPodsConnected = false,
                    // Explicitly reset: otherwise `show()` retains the last instruction text
                    // and the card would start directly in the "Double tap" state.
                    instructionText = null
                )
            }
        }
    }

    /**
     * Replaces the "Connect" button with the model-specific pairing instruction.
     *
     * Starting with AirPods Pro 3 / AirPods 4 (ANC) / AirPods 5, a double tap on the case
     * suffices; older models require holding the button on the back until the LED flashes white.
     */
    private fun showPairingInstruction(
        discovery: BLEManager.UnpairedAirPods,
        model: AirPodsModel
    ) {
        val instruction = if (AirPodsModel.usesDoubleTapToPair(model)) {
            getString(me.kavishdevar.librepods.R.string.double_tap_case_to_connect)
        } else {
            getString(me.kavishdevar.librepods.R.string.hold_button_until_led_flashes)
        }
        Log.i(TAG, "Pairing instruction for $model: $instruction")
        pairingFlowStartedAt = System.currentTimeMillis()

        val spec = AirPodsSpecs.getSpec(model)
        proximityCardWindow.show(
            name = spec.name,
            batteries = emptySet(),
            spec = spec,
            onConnect = {},
            airPodsConnected = false,
            instructionText = instruction
        )

        // No startPairingSearch() anymore: Classic inquiry pauses LE scanning, and the
        // BD_ADDR is already provided by the pairing-mode advertisement (flag != 0x01).
    }

    /**
     * Automatic pairing as soon as the advertisement reports pairing mode.
     *
     * Observed on device: after double-tapping, `mfr[2]` changes from `0x01` to `0x07`,
     * and the AirPods advertise using their **public** BD_ADDR (`30:0E:43:4E:6A:48`).
     * Neither Classic inquiry nor address resolution is needed.
     */
    private val autoPairingEnabled = true

    /** Address for which a bond has already been requested (prevents duplicates). */
    private var bondRequestedFor: String? = null

    /** Timestamp of the last bond attempt — prevents hammering the stack. */
    private var lastBondAttemptAt = 0L

    /**
     * Suppress proximity card until this timestamp.
     *
     * Necessary because `LibrePodsAccessibilityService.autoConfirmPairing` flips back to
     * `false` immediately after clicking — without this, the next advertisement would place
     * the card back over the system dialog. The card may only return once bonding succeeds
     * or times out.
     */
    private var suppressCardUntil = 0L

    /**
     * Start of the pairing flow (tapping "Connect"), `0` = no flow active.
     *
     * While set, the card is **not** shown again — even if another path (known device, new
     * advertisement) tries to display it. The flow ends upon successful pairing or after
     * [pairingFlowMaxMs].
     */
    private var pairingFlowStartedAt = 0L

    /** After this duration the pairing flow is considered aborted. */
    private val pairingFlowMaxMs = 60_000L

    /**
     * Duration after which an existing connection is considered "real" rather than flapping.
     *
     * Rule for the lid-open card: it appears **every time**, unless an L2CAP/Bluetooth link
     * had already been up longer than this — in that case the device is already connected
     * and there is nothing to show.
     */
    private val linkStableMs = 5_000L

    /**
     * Cooldown after such a "real" connection ends.
     *
     * The card may only reappear once this grace period has elapsed after the last stable link.
     */
    private val linkReleaseGraceMs = 1_500L

    /** Start time of the currently active connection per device. */
    private val linkStartedAt = java.util.concurrent.ConcurrentHashMap<MacAddress, Long>()

    /** End time of the last connection that lasted longer than [linkStableMs] — per device. */
    private val lastStableLinkEndAt = java.util.concurrent.ConcurrentHashMap<MacAddress, Long>()

    /**
     * `true` when the card must **not** appear right now.
     *
     * 1. A connection is active and has already lasted longer than [linkStableMs].
     * 2. Such a connection ended less than [linkReleaseGraceMs] ago.
     *
     * A **fresh** connection intentionally does not block: that is the exact moment the user
     * opens the lid and the app connects along with it.
     */
    private fun proximityCardBlockedByLink(): Boolean {
        val now = System.currentTimeMillis()
        devices.value.values.filterIsInstance<AppleDevice>().forEach { device ->
            val mac = device.macAddress
            if (device.connectionState.value == ConnectionState.CONNECTED) {
                // No entry = unknown duration (e.g., right after service start).
                // Block conservatively; otherwise the card pops up once after every app restart
                // even though the AirPods have long been connected.
                val began = linkStartedAt[mac] ?: return true
                if (now - began >= linkStableMs) return true
            } else {
                val ended = lastStableLinkEndAt[mac]
                if (ended != null && now - ended < linkReleaseGraceMs) return true
            }
        }
        return false
    }

    /** Convenience helper for readability at call sites. */
    private fun proximityCardAllowed(): Boolean = !proximityCardBlockedByLink()

    /**
     * Tracks the start and end of connections per device.
     *
     * Necessary because the card paths only run on events: without this polling loop, the
     * guard would know neither how long a connection has been up nor when it ended.
     */
    private fun observeLinkPresence() {
        serviceCoroutineScope.launch {
            var firstPoll = true
            while (true) {
                val now = System.currentTimeMillis()
                val connected = devices.value.values
                    .filterIsInstance<AppleDevice>()
                    .filter { it.connectionState.value == ConnectionState.CONNECTED }
                    .map { it.macAddress }
                    .toSet()

                connected.forEach { mac ->
                    if (linkStartedAt.containsKey(mac)) return@forEach
                    // At service start the actual link duration is unknown: record as
                    // "already up for a long time" (0) so the card does not pop up
                    // immediately just because the service restarted.
                    linkStartedAt[mac] = if (firstPoll) 0L else now
                }

                linkStartedAt.keys.filter { it !in connected }.forEach { mac ->
                    val began = linkStartedAt.remove(mac) ?: return@forEach
                    if (began > 0L && now - began >= linkStableMs) {
                        lastStableLinkEndAt[mac] = now
                    }
                }

                firstPoll = false
                delay(500)
            }
        }
    }

    /** How long to wait for `BOND_BONDED` before cancelling. */
    private val bondTimeoutMs = 30_000L

    /** Minimum interval between two bond attempts. */
    private val bondRetryCooldownMs = 60_000L

    // ────────────────────────── Pairing ──────────────────────────

    private var pairingDiscoveryReceiver: BroadcastReceiver? = null
    private var pairingSearchTimeout: Job? = null

    /**
     * Starts Classic discovery to find the AirPods' **BD_ADDR**.
     *
     * Over BLE we only see an RPA that cannot be connected to. In pairing mode, AirPods
     * also advertise over Classic with their readable name — we obtain the address for
     * [BluetoothDevice.createBond] from that.
     *
     * The system dialog is not suppressed, but confirmed by the accessibility service
     * ([LibrePodsAccessibilityService.autoConfirmPairing]).
     */
    private fun startPairingSearch() {
        val adapter = getSystemService(BluetoothManager::class.java)?.adapter ?: return
        if (adapter.isDiscovering) adapter.cancelDiscovery()

        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action != BluetoothDevice.ACTION_FOUND) return
                @Suppress("DEPRECATION")
                val device = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE)
                    ?: return
                if (device.bondState != BluetoothDevice.BOND_NONE) return
                val name = device.name ?: return
                if (!looksLikeAppleHeadphones(name)) return

                Log.i(TAG, "Pairing: candidate '$name' (${device.address})")
                stopPairingSearch()
                LibrePodsAccessibilityService.beginPairing(device.name)
                val started = device.createBond()
                Log.i(TAG, "Pairing: createBond() -> $started")
                if (started) {
                    // The system dialog takes over from here; the card has served its purpose.
                    unpairedCardShown = false
                    proximityCardWindow.close()
                    serviceCoroutineScope.launch {
                        delay(20.seconds)
                        if (LibrePodsAccessibilityService.autoConfirmPairing) {
                            Log.i(TAG, "Pairing: no dialog appeared — disabling auto-confirmation")
                            LibrePodsAccessibilityService.autoConfirmPairing = false
                        }
                    }
                } else {
                    LibrePodsAccessibilityService.autoConfirmPairing = false
                }
            }
        }
        pairingDiscoveryReceiver = receiver
        registerReceiver(receiver, IntentFilter(BluetoothDevice.ACTION_FOUND))

        val started = try {
            adapter.startDiscovery()
        } catch (e: Exception) {
            Log.w(TAG, "Pairing: startDiscovery failed", e)
            false
        }
        Log.i(TAG, "Pairing: discovery started -> $started")

        pairingSearchTimeout = serviceCoroutineScope.launch {
            delay(30.seconds)
            if (pairingDiscoveryReceiver != null) {
                Log.i(TAG, "Pairing: discovery timeout — no AirPods found")
                LibrePodsAccessibilityService.autoConfirmPairing = false
                stopPairingSearch()
            }
        }
    }

    private fun stopPairingSearch() {
        pairingSearchTimeout?.cancel()
        pairingSearchTimeout = null
        pairingDiscoveryReceiver?.let { runCatching { unregisterReceiver(it) } }
        pairingDiscoveryReceiver = null
        runCatching {
            getSystemService(BluetoothManager::class.java)?.adapter?.cancelDiscovery()
        }
    }

    /** AirPods and Beats advertise with these names in pairing mode. */
    private fun looksLikeAppleHeadphones(name: String): Boolean {
        val n = name.lowercase()
        return n.contains("airpods") || n.contains("beats") || n.contains("powerbeats")
    }

    private var cameraOffDebounceJob: Job? = null

    private fun observeCameraState() {
        serviceCoroutineScope.launch(Dispatchers.IO) {
            LibrePodsAccessibilityService.isCameraOpen.collect { isCamera ->
                cameraOffDebounceJob?.cancel()
                if (isCamera) {
                    Log.d(TAG, "Camera is open")
                    devices.value.values.filterIsInstance<AppleDevice>().forEach { dev ->
                        runCatching { dev.updateCameraRawGestures(true) }
                            .onFailure { Log.w(TAG, "Failed to enable camera raw gestures", it) }
                    }
                } else {
                    // Brief debounce on close so transient camera UI sheets/overlays don't drop raw gestures.
                    cameraOffDebounceJob = serviceCoroutineScope.launch(Dispatchers.IO) {
                        delay(350L)
                        if (LibrePodsAccessibilityService.isCameraOpen.value) return@launch
                        Log.d(TAG, "Camera is closed")
                        devices.value.values.filterIsInstance<AppleDevice>().forEach { dev ->
                            runCatching { dev.updateCameraRawGestures(false) }
                                .onFailure { Log.w(TAG, "Failed to disable camera raw gestures", it) }
                        }
                    }
                }
            }
        }
    }

    private fun observeAppleEvents(device: AppleDevice) {
        serviceCoroutineScope.launch(Dispatchers.IO) {
            device.events.collect { event ->
                if (event is me.kavishdevar.librepods.core.bluetooth.aacp.types.AppleEvent.StemPress) {
                    val cameraOpen = LibrePodsAccessibilityService.isCameraOpen.value ||
                        (LibrePodsAccessibilityService.instance.value?.isForegroundCameraActive() == true)
                    val cameraAction = device.settings.value.cameraAction
                    Log.d(TAG, "StemPress: ${event.pressType} on ${event.bud} (cameraOpen=$cameraOpen, cameraAction=$cameraAction)")
                    if (cameraOpen && cameraAction != null && event.pressType == cameraAction) {
                        triggerCameraShutter()
                    }
                }
            }
        }
    }

    private fun triggerCameraShutter() {
        serviceCoroutineScope.launch(Dispatchers.IO) {
            // 1) Try direct Accessibility shutter button click first (<15ms, works across ColorOS/OPPO/
            //    OnePlus/Google/Samsung cameras for both photo & video without altering system volume).
            val acc = LibrePodsAccessibilityService.instance.value
            val clicked = runCatching { acc?.triggerCameraShutterFallback() == true }.getOrDefault(false)
            if (clicked) {
                Log.i(TAG, "Camera shutter triggered via AccessibilityService shutter button")
                return@launch
            }
            // 2) Fallback via PrivilegedShell keyevent: OPPO/OnePlus/ColorOS cameras ignore KEYCODE_CAMERA (27)
            //    but always capture on KEYCODE_VOLUME_UP (24); use KEYCODE_CAMERA on other cameras first.
            val camPkg = runCatching { acc?.currentCameraPackage() }.getOrNull().orEmpty()
            val preferVolumeShutter = camPkg.contains("oplus", ignoreCase = true) ||
                camPkg.contains("oppo", ignoreCase = true) ||
                camPkg.contains("oneplus", ignoreCase = true)
            val keyCode = if (preferVolumeShutter) "24" else "27"
            val shellRes = me.kavishdevar.librepods.core.privileged.PrivilegedShell.execArgs(
                arrayOf("input", "keyevent", keyCode),
                timeoutMs = 2_500L
            )
            if (shellRes.isSuccess) {
                Log.i(TAG, "Camera shutter triggered via PrivilegedShell (${shellRes.backend}, keyevent=$keyCode, pkg=$camPkg)")
            } else {
                Log.w(TAG, "Camera shutter failed (backend=${shellRes.backend}, exit=${shellRes.exitCode}, accessibility=false)")
            }
        }
    }

    private var isCallRinging = false

    private val spatialHeadTracking by lazy {
        SpatialHeadTrackingController(this, serviceCoroutineScope, devices)
    }

    private val phoneStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == TelephonyManager.ACTION_PHONE_STATE_CHANGED) {
                val stateStr = intent.getStringExtra(TelephonyManager.EXTRA_STATE)
                val state = when (stateStr) {
                    TelephonyManager.EXTRA_STATE_RINGING -> TelephonyManager.CALL_STATE_RINGING
                    TelephonyManager.EXTRA_STATE_OFFHOOK -> TelephonyManager.CALL_STATE_OFFHOOK
                    else -> TelephonyManager.CALL_STATE_IDLE
                }
                telephonyCallback.onCallStateChanged(state)
            }
        }
    }

    private val telephonyCallback = object: TelephonyCallback(), TelephonyCallback.CallStateListener {
        override fun onCallStateChanged(state: Int) {
            spatialHeadTracking.setInCall(state != TelephonyManager.CALL_STATE_IDLE)
            if (state == TelephonyManager.CALL_STATE_RINGING) {
                isCallRinging = true
                attemptConnect("phone")
                // Intentionally only a **connected** device: the previous fallback to
                // "any known AppleDevice" started the toast and gesture detection even
                // without AirPods connected. Without an AACP link no sensor data arrives,
                // so the gesture could never trigger.
                val connectedDevice = connectedAppleDevice()

                if (connectedDevice != null) {
                    Log.i(TAG, "Incoming call ringing - starting Head Gestures detection on ${connectedDevice.macAddress}")
                    Toast.makeText(
                        this@LibrePodsService,
                        "Head Gestures active: Nod to answer, Shake to reject",
                        Toast.LENGTH_SHORT
                    ).show()

                    connectedDevice.detectHeadGestures { accept ->
                        if (!isCallRinging) return@detectHeadGestures

                        try {
                            val telecomManager = getSystemService(TelecomManager::class.java)

                            @Suppress("DEPRECATION")
                            if (accept) {
                                try {
                                    telecomManager?.acceptRingingCall(VideoProfile.STATE_AUDIO_ONLY)
                                } catch (_: Exception) {}
                                dispatchCallKeyevent(android.view.KeyEvent.KEYCODE_CALL)
                                Toast.makeText(
                                    this@LibrePodsService,
                                    getString(R.string.call_accepted),
                                    Toast.LENGTH_SHORT
                                ).show()
                            } else {
                                try {
                                    telecomManager?.endCall()
                                } catch (_: Exception) {}
                                dispatchCallKeyevent(android.view.KeyEvent.KEYCODE_ENDCALL)
                                Toast.makeText(
                                    this@LibrePodsService,
                                    getString(R.string.call_rejected),
                                    Toast.LENGTH_SHORT
                                ).show()
                            }

                            isCallRinging = false
                            connectedDevice.stopHeadTracking()

                        } catch (e: Exception) {
                            Log.e(TAG, "Error accepting call", e)
                        }
                    }
                } else {
                    Log.i(TAG, "Incoming call ringing, but no AirPods connected — skipping head gestures")
                }
            } else {
                if (isCallRinging) {
                    isCallRinging = false
                    val connectedDevice = (_devices.value.values.firstOrNull { device ->
                        device is AppleDevice && device.connectionState.value == ConnectionState.CONNECTED
                    } ?: _devices.value.values.firstOrNull { it is AppleDevice }) as? AppleDevice

                    connectedDevice?.stopHeadTracking()
                }
            }
        }
    }

    /**
     * The currently **connected** Apple device, or `null` if none is connected.
     *
     * Head gestures (toast, detection) must only be enabled when an AACP link is active —
     * otherwise the toast promises something technically impossible and detection runs on a
     * device with no data source.
     */
    private fun connectedAppleDevice(): AppleDevice? =
        _devices.value.values
            .filterIsInstance<AppleDevice>()
            .firstOrNull { it.connectionState.value == ConnectionState.CONNECTED }

    private fun attemptConnect(trigger: String) {
        val candidates = bleManager.getCandidateDevicesForProxConnect()
        if (candidates.isEmpty()) {
            Log.d(TAG, "No valid BLE candidates found for $trigger takeover")
            return
        }

        for ((device, accessoryState) in candidates) {
            if (outOfEarA2dpBlocked.contains(device.macAddress)) {
                Log.d(TAG, "Skipping $trigger connect for ${device.macAddress.toRedactedString()}: buds out-of-ear (A2DP blocked until in-ear or in-case)")
                continue
            }
            val settings = device.settings.value

            val shouldConnect = when (trigger) {
                "phone" -> when (accessoryState) {
                    AccessoryState.Disconnected -> settings.connectOnPhoneWhenAccessoryDisconnected
                    AccessoryState.Idle -> settings.connectOnPhoneWhenAccessoryIdle
                    AccessoryState.Music -> settings.connectOnPhoneWhenAccessoryMusic
                    else -> false
                }
                "media" -> when (accessoryState) {
                    AccessoryState.Disconnected -> settings.connectOnMediaWhenAccessoryDisconnected
                    AccessoryState.Idle -> settings.connectOnMediaWhenAccessoryIdle
                    AccessoryState.Music -> settings.connectOnMediaWhenAccessoryMusic
                    else -> false
                } else -> false
            }

            if (shouldConnect) {
                Log.i(
                    TAG,
                    "Connecting to ${device.macAddress.toRedactedString()} (state state: $accessoryState) for $trigger"
                )
                device.connect()
                break
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        colorOsLiveUpdateManager.cancelConnected()
        instance = this
        observeCameraState()

        observeAppSettings()

        observeWorkout()

        registerBluetoothReceivers()

        loadDevices()
        updateWidgets()
        serviceCoroutineScope.launch {
            ownerKeepAliveManager.state.collect {
                updateWidgets()
            }
        }

        val initialConnectedApple = devices.value.values
            .filterIsInstance<AppleDevice>()
            .firstOrNull { it.connectionState.value == ConnectionState.CONNECTED }
        leftBehindMonitor.onServiceStarted(initialConnectedApple)
        ownerKeepAliveManager.onServiceStarted()

        me.kavishdevar.librepods.xposed.coloros.publishAirPodsAddresses(
            this, serviceCoroutineScope, devices
        )
        colorOsControlReceiver = me.kavishdevar.librepods.xposed.coloros.registerColorOsControlReceiver(
            this, devices, serviceCoroutineScope
        )
        findHubBridge = me.kavishdevar.librepods.xposed.findhub.FindHubServiceBridge(
            this, serviceCoroutineScope, devices
        ).also { it.start() }

        spatialHeadTracking.start()

        val powerMgr = getSystemService(android.os.PowerManager::class.java)
        bleManager.setScreenInteractive(powerMgr?.isInteractive != false)
        bleManager.setL2capConnected(initialConnectedApple != null)
        runCatching {
            registerReceiver(
                screenStateReceiver,
                IntentFilter().apply {
                    addAction(Intent.ACTION_SCREEN_ON)
                    addAction(Intent.ACTION_SCREEN_OFF)
                }
            )
        }
        bleManager.start()
        watchBudAddresses()

        observeUnpairedAirPods()
        observeLinkPresence()

        // A disabled listener is a user decision. Never write secure settings to restore it.
        retireLegacyWatchdog()

        MediaController.initialize(
            audioManager = getSystemService(AudioManager::class.java),
            sharedPreferences = getSharedPreferences("settings", MODE_PRIVATE),
            localMac = null, // TODO: smart routing. MAC_ADDRESS message gives host mac?,
            musicPlayed = {
                attemptConnect("media")
            }
        )

        if (
            checkSelfPermission(Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED &&
            checkSelfPermission(Manifest.permission.ANSWER_PHONE_CALLS) == PackageManager.PERMISSION_GRANTED
        ) {
            val telephonyManager = getSystemService(TelephonyManager::class.java)

            telephonyManager.registerTelephonyCallback(
                mainExecutor,
                telephonyCallback
            )
        }

        try {
            registerReceiver(
                phoneStateReceiver,
                IntentFilter(TelephonyManager.ACTION_PHONE_STATE_CHANGED)
            )
        } catch (e: Exception) {
            Log.w(TAG, "Failed to register phoneStateReceiver", e)
        }

        startForegroundNotification()

        serviceCoroutineScope.launch {
            me.kavishdevar.librepods.xposed.coloros.ColorOsIntegrationPrefs
                .enabledFlow(this@LibrePodsService)
                .collect {
                    devices.value.values.forEach { device ->
                        updateDeviceNotification(device)
                    }
                }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent != null) {
            when (intent.action) {
                ACTION_WORKOUT_START -> workoutManager.start()
                ACTION_WORKOUT_PAUSE -> workoutManager.pause()
                ACTION_WORKOUT_RESUME -> workoutManager.resume()
                ACTION_WORKOUT_END -> workoutManager.stop()

                LibrePodsIntents.ACTION_CONNECT -> {
                    val macAddress = intent.getStringExtra(LibrePodsIntents.Extras.MAC_ADDRESS)?.let { raw ->
                        if (!android.bluetooth.BluetoothAdapter.checkBluetoothAddress(raw.uppercase())) return START_NOT_STICKY
                        MacAddress(raw.uppercase())
                    }
                    handleConnectFromWidget(macAddress)
                }
                LibrePodsIntents.ACTION_SET_ANC_MODE -> {
                    val appWidgetId = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, -1)
                    val macAddress = intent.getStringExtra(LibrePodsIntents.Extras.MAC_ADDRESS)?.let { raw ->
                        if (!android.bluetooth.BluetoothAdapter.checkBluetoothAddress(raw.uppercase())) return START_NOT_STICKY
                        MacAddress(raw.uppercase())
                    }
                    val ancMode = intent.getIntExtra(LibrePodsIntents.Extras.ANC_MODE, -1)
                    handleSetAncModeFromWidget(appWidgetId, ancMode, macAddress)
                }
                LibrePodsIntents.ACTION_CYCLE_ANC_MODE -> {
                    val macAddress = intent.getStringExtra(LibrePodsIntents.Extras.MAC_ADDRESS)?.let { raw ->
                        if (!android.bluetooth.BluetoothAdapter.checkBluetoothAddress(raw.uppercase())) return START_NOT_STICKY
                        MacAddress(raw.uppercase())
                    }
                    handleCycleAncOrConnectFromWidget(macAddress)
                }
            }
        }

        return super.onStartCommand(intent, flags, startId)
    }

    private var colorOsControlReceiver: BroadcastReceiver? = null
    private var findHubBridge: me.kavishdevar.librepods.xposed.findhub.FindHubServiceBridge? = null

    private val screenStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_ON -> bleManager.setScreenInteractive(true)
                Intent.ACTION_SCREEN_OFF -> bleManager.setScreenInteractive(false)
            }
        }
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        updateWidgets()
    }

    override fun onDestroy() {
        a2dpSuspendRecoveryJob?.cancel()
        a2dpSuspendRecoveryJob = null
        LibrePodsAccessibilityService.autoConfirmPairing = false
        leftBehindMonitor.onServiceDestroyed()
        ownerKeepAliveManager.onServiceDestroyed()
        colorOsControlReceiver?.let { runCatching { unregisterReceiver(it) } }
        colorOsControlReceiver = null
        findHubBridge?.stop()
        findHubBridge = null
        runCatching { unregisterReceiver(screenStateReceiver) }
        virtualMic.shutdown()
        spatialHeadTracking.stop()
        unregisterBluetoothReceivers()
        bleManager.shutdown()
        serviceCoroutineScope.cancel("Service stopped")
        colorOsLiveUpdateManager.cancelConnected()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder = binder


    private fun onDeviceConnected(bluetoothDevice: BluetoothDevice) {
        if (devices.value[MacAddress(bluetoothDevice.address)]?.connectionState?.value == ConnectionState.CONNECTED) {
            Log.d(TAG, "Device already connected: ${bluetoothDevice.address}")
            return
        }

        val device = devices.value[MacAddress(bluetoothDevice.address)] ?: createDevice(bluetoothDevice)

        if (device == null) {
            Log.d(TAG, "Unsupported device connected: ${bluetoothDevice.address}")
            return
        }

        device.setHfpEnabled(true)
        serviceCoroutineScope.launch(Dispatchers.IO) {
            if (!PrivilegedServiceHolder.setConnectionPolicy(
                    this@LibrePodsService, device.macAddress.value, android.bluetooth.BluetoothProfile.HEADSET, 100
                )) Log.w(TAG, "HFP policy not confirmed")
        }

        // createDevice restores the cache once. Reloading it on ACL connect
        // would overwrite live battery, lid and disconnect state received over BLE.
        device.connect()
        if (device is AppleDevice) {
            // onDeviceConnected restores the Android HFP policy before reconnecting. Tell the
            // virtual-mic manager to reapply the call profile state after this ACL reconnect.
            virtualMic.onBluetoothReconnected(device)
        }

        Log.i(
            TAG,
            "Device connected: ${device.macAddress.toRedactedString()} (${device.javaClass.simpleName})"
        )

        _devices.update { it + (device.macAddress to device) }
    }

    private fun onDeviceDisconnected(mac: MacAddress) {
        Log.i(TAG, "Device disconnected: $mac")
        // An open CA pause must not "wait" for a later reconnect.
        if (conversationPauseDevice == mac) conversationPauseDevice = null
        // Any ongoing HRM start attempt is obsolete for this connection.
        heartRateStartJob?.cancel()
        a2dpSuspendRecoveryJob?.cancel()
        a2dpSuspendRecoveryJob = null
        val device = devices.value[mac]?: return
        if (device is AppleDevice) device.onClassicLinkLost() else device.disconnect()
        updateDeviceNotification(device = device)
    }

    private fun loadDevices() {
        val bluetoothAdapter = getSystemService(BluetoothManager::class.java).adapter
        val bondedDevices = bluetoothAdapter.bondedDevices

        bondedDevices.forEach { bluetoothDevice ->
            val device = createDevice(bluetoothDevice)
            if (device != null) {
                val notificationManager = getSystemService(NotificationManager::class.java)
                val channel = NotificationChannel(
                    "device_${device.macAddress}",
                    "Device ${device.metadata.value.name}",
                    NotificationManager.IMPORTANCE_LOW
                )
                notificationManager.createNotificationChannel(channel)

                _devices.update { it + (device.macAddress to device) }
            }
        }
    }

    private val bluetoothReceiver = object : BroadcastReceiver() {
        @SuppressLint("MissingPermission")
        override fun onReceive(context: Context?, intent: Intent) {
            // Intentionally do **not** run on the main thread.
            //
            // onDeviceConnected() calls Shizuku Binder (setConnectionPolicy), the database,
            // and device.connect(). In traces this receiver took up to 36 s as a result —
            // blocking the main thread and freezing the proximity card
            // ("dynamic_receiver cost time = 22064" + dumpMsgWhenAnr).
            serviceCoroutineScope.launch(Dispatchers.IO) {
                handleBluetoothBroadcast(intent)
            }
        }
    }

    private fun handleBluetoothBroadcast(intent: Intent) {
        val bluetoothDevice = intent.getParcelableExtra(
            "android.bluetooth.device.extra.DEVICE",
            BluetoothDevice::class.java
        )
        val action = intent.action

        if (bluetoothDevice != null) {
            if (action == BluetoothDevice.ACTION_ACL_CONNECTED ||
                action == BluetoothDevice.ACTION_ACL_DISCONNECTED
            ) {
                // A Find My / GATT session can end while classic audio is still live.
                if (intent.getIntExtra(BluetoothDevice.EXTRA_TRANSPORT, BluetoothDevice.TRANSPORT_AUTO)
                    == BluetoothDevice.TRANSPORT_LE) return
                if (action == BluetoothDevice.ACTION_ACL_DISCONNECTED &&
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.CINNAMON_BUN &&
                    runCatching { bluetoothDevice.isConnected(BluetoothDevice.TRANSPORT_BREDR) }.getOrDefault(false)
                ) {
                    Log.i(TAG, "Ignoring stale ACL disconnect after classic reconnect")
                    return
                }
            }
            when (action) {
                BluetoothDevice.ACTION_ACL_CONNECTED -> {

                    if (bluetoothDevice.uuids == null) {
                        bluetoothDevice.fetchUuidsWithSdp()
                    } else {
                        onDeviceConnected(bluetoothDevice)
                    }
                }

                BluetoothDevice.ACTION_ACL_DISCONNECTED -> onDeviceDisconnected(
                    MacAddress(
                        bluetoothDevice.address
                    )
                )

                BluetoothDevice.ACTION_UUID -> onDeviceConnected(bluetoothDevice)

                BluetoothA2dp.ACTION_PLAYING_STATE_CHANGED -> {
                    val newState = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1)
                    val prevState = intent.getIntExtra(BluetoothProfile.EXTRA_PREVIOUS_STATE, -1)
                    if (newState == BluetoothA2dp.STATE_PLAYING) {
                        lastMediaActiveAt = System.currentTimeMillis()
                    } else if (newState == BluetoothA2dp.STATE_NOT_PLAYING &&
                        prevState == BluetoothA2dp.STATE_PLAYING
                    ) {
                        lastMediaActiveAt = System.currentTimeMillis()
                        val apple = devices.value[MacAddress(bluetoothDevice.address)] as? AppleDevice
                        if (apple != null && apple.connectionState.value == ConnectionState.CONNECTED) {
                            scheduleA2dpSuspendRecovery(apple, "a2dp_not_playing")
                        }
                    }
                }
            }
        }
    }

    fun registerBluetoothReceivers() {
        val intentFilter = IntentFilter().apply {
            addAction("android.bluetooth.device.action.ACL_CONNECTED")
            addAction("android.bluetooth.device.action.ACL_DISCONNECTED")
            addAction("android.bluetooth.device.action.UUID")
            addAction(BluetoothA2dp.ACTION_PLAYING_STATE_CHANGED)
        }

        registerReceiver(bluetoothReceiver, intentFilter, RECEIVER_EXPORTED)
    }

    private var a2dpSuspendRecoveryJob: Job? = null
    @Volatile
    private var lastA2dpSuspendRecoveryAt: Long = 0L
    @Volatile
    private var lastMediaActiveAt: Long = 0L

    private fun hasActiveMediaPlayback(audioManager: AudioManager): Boolean {
        if (audioManager.isMusicActive) {
            lastMediaActiveAt = System.currentTimeMillis()
            return true
        }
        val active = runCatching {
            audioManager.activePlaybackConfigurations.any { cfg ->
                val usage = cfg.audioAttributes.usage
                usage == android.media.AudioAttributes.USAGE_MEDIA ||
                    usage == android.media.AudioAttributes.USAGE_GAME
            }
        }.getOrDefault(false)
        if (active) lastMediaActiveAt = System.currentTimeMillis()
        return active
    }

    /**
     * Recovers from AirPods multipoint transient hijacks (e.g. clearing notifications or closing
     * all apps on a second connected device): AirPods briefly hand OWNS_CONNECTION=0 to the other
     * device, send AVRCP KEYCODE_MEDIA_PAUSE (pausing players like Spotify) and/or AVDTP_SUSPEND
     * (leaving Android's A2DP offload session stuck in REMOTE_SUSPEND).
     *
     * Genuine user pauses keep OWNS_CONNECTION=true, so `owns_lost` cleanly distinguishes a
     * multipoint hijack from a manual pause.
     */
    private fun scheduleA2dpSuspendRecovery(device: AppleDevice, reason: String) {
        if (outOfEarA2dpBlocked.contains(device.macAddress)) {
            Log.d(TAG, "A2DP suspend recovery skipped ($reason): out-of-ear A2DP block active")
            return
        }
        val audioManager = getSystemService(AudioManager::class.java) ?: return
        val mediaActive = hasActiveMediaPlayback(audioManager)
        val now = System.currentTimeMillis()
        val recentlyPlaying = mediaActive || (now - lastMediaActiveAt < 2_500L)
        val initialState = device.state.value
        val ear = earPresenceOf(initialState.componentState)
        Log.i(
            TAG,
            "A2DP suspend trigger ($reason): mediaActive=$mediaActive recentlyPlaying=$recentlyPlaying " +
                "owns=${initialState.owns} source=${initialState.audioSource} bleState=${initialState.state} " +
                "ear=$ear iPaused=${MediaController.iPausedTheMedia} call=${isPhoneCallActive()}"
        )
        // For `a2dp_not_playing` without ownership loss, only recover if media is still active
        // (avoids resuming after a manual pause). For `owns_lost`, also recover if media was
        // just paused by AirPods's AVRCP KEYCODE_MEDIA_PAUSE during the hijack.
        if (reason == "owns_lost") {
            if (!recentlyPlaying) return
        } else {
            if (!mediaActive) return
        }
        if (MediaController.iPausedTheMedia) return
        if (isCallRinging || isVoipCallRinging || isVoipAudioModeActive() || isPhoneCallActive()) return
        if (initialState.recordingState.isRecording) return
        if (ear == EarPresence.NONE) return
        if (now - lastA2dpSuspendRecoveryAt < 5_000L) {
            Log.i(TAG, "A2DP suspend recovery skipped ($reason): cooldown active")
            return
        }

        a2dpSuspendRecoveryJob?.cancel()
        a2dpSuspendRecoveryJob = serviceCoroutineScope.launch(Dispatchers.IO) {
            delay(500L)
            if (device.connectionState.value != ConnectionState.CONNECTED) return@launch
            if (MediaController.iPausedTheMedia) return@launch
            if (isCallRinging || isVoipCallRinging || isVoipAudioModeActive() || isPhoneCallActive()) return@launch
            val state = device.state.value
            if (state.recordingState.isRecording) return@launch
            if (earPresenceOf(state.componentState) == EarPresence.NONE) return@launch

            val stillActive = hasActiveMediaPlayback(audioManager)
            val wasHijackedPause = (reason == "owns_lost" || !state.owns) && !stillActive &&
                (System.currentTimeMillis() - lastMediaActiveAt < 3_500L)
            if (!stillActive && !wasHijackedPause) {
                Log.i(TAG, "A2DP suspend recovery skipped ($reason): media no longer active")
                return@launch
            }

            // Respect genuine call or continuous media playback on the other device.
            if (!state.owns &&
                (state.audioSource.type == AudioSourceType.CALL ||
                    state.state == AccessoryState.Call ||
                    (state.state == AccessoryState.Music && state.audioSource.type == AudioSourceType.MEDIA))
            ) {
                Log.i(
                    TAG,
                    "A2DP suspend recovery skipped ($reason): other device active " +
                        "(source=${state.audioSource}, bleState=${state.state})"
                )
                return@launch
            }

            val a2dpState = device.queryA2dpState()
            Log.i(
                TAG,
                "A2DP suspend check ($reason): a2dpState=$a2dpState stillActive=$stillActive " +
                    "wasHijackedPause=$wasHijackedPause owns=${state.owns} source=${state.audioSource} bleState=${state.state}"
            )
            if (a2dpState == null || !a2dpState.first) return@launch
            if (a2dpState.second && stillActive) return@launch

            lastA2dpSuspendRecoveryAt = System.currentTimeMillis()
            Log.i(
                TAG,
                "Recovering AirPods audio ($reason, owns=${state.owns}, stillActive=$stillActive, wasHijackedPause=$wasHijackedPause)"
            )

            if (!state.owns) {
                runCatching {
                    device.setControlCommand(ControlCommandIdentifier.OWNS_CONNECTION, 1)
                }.onFailure { Log.w(TAG, "Failed to reclaim OWNS_CONNECTION", it) }
                delay(250L)
            }

            if (wasHijackedPause && !hasActiveMediaPlayback(audioManager)) {
                Log.i(TAG, "Resuming media paused by transient multipoint hijack ($reason)")
                MediaController.sendPlay()
                delay(350L)
                val afterPlay = device.queryA2dpState()
                if (afterPlay?.second == true) {
                    Log.i(TAG, "A2DP resumed cleanly after sendPlay")
                    return@launch
                }
            } else {
                val afterReclaim = device.queryA2dpState()
                if (afterReclaim?.second == true) {
                    Log.i(TAG, "A2DP resumed after reclaiming OWNS_CONNECTION")
                    return@launch
                }
            }

            val mac = device.macAddress.value
            val toggledViaShizuku = PrivilegedServiceHolder.setConnectionPolicy(
                this@LibrePodsService, mac, BluetoothProfile.A2DP, 0
            )
            Log.i(TAG, "A2DP suspend recovery cycling A2DP (shizuku=$toggledViaShizuku)")
            if (toggledViaShizuku) {
                delay(450L)
                PrivilegedServiceHolder.setConnectionPolicy(
                    this@LibrePodsService, mac, BluetoothProfile.A2DP, 100
                )
                device.connectA2dp()
            } else {
                device.reconnectA2dp()
            }

            device.waitForA2dpConnection(this@LibrePodsService) {
                runCatching {
                    device.setControlCommand(ControlCommandIdentifier.OWNS_CONNECTION, 1)
                }
                if (!audioManager.isMusicActive && !MediaController.iPausedTheMedia) {
                    Log.i(TAG, "Resuming media playback after A2DP REMOTE_SUSPEND recovery")
                    MediaController.sendPlay()
                }
            }
        }
    }

    fun unregisterBluetoothReceivers() {
        unregisterReceiver(bluetoothReceiver)
    }

    private fun createDevice(
        bluetoothDevice: BluetoothDevice
    ): Device<*, *, *>? {

        val aacpUuid = ParcelUuid.fromString("74ec2172-0bad-4d01-8f77-997b2be0722a")

        val bluetoothManager = getSystemService(BluetoothManager::class.java)
        val bluetoothAdapter = bluetoothManager.adapter

        val isConnectedMethod = BluetoothDevice::class.java.getMethod("isConnected")
        isConnectedMethod.isAccessible = true

        val device = when {
            bluetoothDevice.uuids?.contains(aacpUuid) == true -> {
                Log.i(TAG, "Apple device detected: ${bluetoothDevice.address.redactMac()}")
                AppleDevice(
                    context = this,
                    bluetoothAdapter = bluetoothAdapter,
                    bluetoothDevice = bluetoothDevice,
                    currentState = if (isConnectedMethod.invoke(bluetoothDevice) as Boolean) ConnectionState.AVAILABLE else ConnectionState.DISCONNECTED
                )
            }

            else -> null
        }

        when (device) {
            is AppleDevice -> serviceCoroutineScope.launch {
                Log.i(TAG, "Loading device ${device.macAddress.toRedactedString()} from db")

                appleRepository.load(device.macAddress)?.let { entity ->
                    val cache = entity.cache

                    // load irk at the earliest so we can start parsing
                    val irk = entity.cache.magicKeys[MagicKeyType.IRK]
                    if (irk != null) {
                        irkMap[device.macAddress] = irk
                        bleManager.updateIrkMap(irkMap)
                        Log.d(TAG, "Loaded IRK for device ${device.macAddress.toRedactedString()}")
                    }

                    val encKey = entity.cache.magicKeys[MagicKeyType.ENC_KEY]
                    if (encKey != null) {
                        encKeyMap[device.macAddress] = encKey
                        bleManager.updateEncKeyMap(encKeyMap)
                        Log.d(TAG, "Loaded ENC_KEY for device ${device.macAddress.toRedactedString()}")
                    }

                    Log.i(
                        TAG,
                        "Loaded cached state for device ${device.macAddress.toRedactedString()}: $cache"
                    )
                    val settings = entity.settings
                    Log.i(
                        TAG,
                        "Loaded settings for device ${device.macAddress.toRedactedString()}: $settings"
                    )
                    val metadata = entity.metadata
                    Log.i(
                        TAG,
                        "Loaded metadata for device ${device.macAddress.toRedactedString()}: $metadata"
                    )

                    device.loadInitialState(
                        state = AppleState().copy(
                            capabilities = cache.capabilities,
                            magicKeys = cache.magicKeys,
                            controlStates = cache.controlStates,
                        ),
                        settings = settings,
                        metadata = metadata
                    )
                }

                observeAppleState(device)
                observeAppleEvents(device)
                observeAutoConnect(device)
                observeAppleSettings(device)
                observeAppleMetadata(device)
                observeAppleMicrophoneFrames(device)
                virtualMic.attach(device)
            }
        }

        if (device != null) {
            observeConnectionState(device)
            if (device is AppleDevice) {
                observeAutoHeartRate(device)
                observeLeftBehind(device)
            }
        }

        return device
    }

    private val connectedAlerts = java.util.concurrent.ConcurrentHashMap<MacAddress, Long>()

    private fun showColorOsConnection(device: AppleDevice) {
        serviceCoroutineScope.launch(Dispatchers.Main.immediate) {
            if (device.connectionState.value != ConnectionState.CONNECTED ||
                !device.settings.value.showIslandPopup ||
                device.state.value.componentState.none { it.status == ComponentStatus.IN_EAR }
            ) return@launch
            val now = android.os.SystemClock.elapsedRealtime()
            val last = connectedAlerts[device.macAddress]
            if (last != null && now - last in 0L..7_500L) return@launch
            connectedAlerts[device.macAddress] = now
            showIsland(device, IslandType.CONNECTED)
        }
    }

    fun observeConnectionState(device: Device<*, *, *>) {
        serviceCoroutineScope.launch {
            var previousConnectionState = ConnectionState.DISCONNECTED
            device.connectionState.collect { state ->
                val anyConnected = devices.value.values.any {
                    it.connectionState.value == ConnectionState.CONNECTED
                }
                bleManager.setL2capConnected(anyConnected)
                updateWidgets()
                if (device is AppleDevice && ownsPopup(device) && proximityCardWindow.isVisible) {
                    proximityCardWindow.updateConnectionState(state == ConnectionState.CONNECTED)
                }

                if (device is AppleDevice) {
                    val now = System.currentTimeMillis()
                    if (previousConnectionState != ConnectionState.CONNECTED && state == ConnectionState.CONNECTED) {
                        linkStartedAt.putIfAbsent(device.macAddress, now)
                    lastStableLinkEndAt.remove(device.macAddress)
                    runCatching { device.restoreListeningCycle() }
                        .onFailure { Log.w(TAG, "Could not restore listening cycle", it) }
                    runCatching { device.restoreAutomaticControls() }
                        .onFailure { Log.w(TAG, "Failed to restore automatic controls", it) }
                    runCatching {
                        val camOpen = LibrePodsAccessibilityService.isCameraOpen.value
                        device.updateCameraRawGestures(camOpen, force = true)
                        if (camOpen) {
                            serviceCoroutineScope.launch(Dispatchers.IO) {
                                delay(1_200L)
                                if (device.connectionState.value == ConnectionState.CONNECTED &&
                                    LibrePodsAccessibilityService.isCameraOpen.value
                                ) {
                                    runCatching { device.updateCameraRawGestures(true, force = true) }
                                }
                            }
                        }
                    }.onFailure { Log.w(TAG, "Failed to sync camera raw gestures on connect", it) }
                    } else if (previousConnectionState == ConnectionState.CONNECTED && state != ConnectionState.CONNECTED) {
                        val began = linkStartedAt.remove(device.macAddress)
                        if (began != null && began > 0L && now - began >= linkStableMs) {
                            lastStableLinkEndAt[device.macAddress] = now
                        }
                    }
                }

                if (device is AppleDevice && (
                    (previousConnectionState == ConnectionState.CONNECTED && state != ConnectionState.CONNECTED) ||
                        (state == ConnectionState.DISCONNECTED && !device.state.value.caseLidOpen)
                    )
                ) {

                    connectedAlerts.remove(device.macAddress)
                    serviceCoroutineScope.launch(Dispatchers.Main.immediate) {
                        if (device.connectionState.value != ConnectionState.CONNECTED &&
                            colorOsLiveUpdateManager.isConnectedLiveUpdateActive(device.macAddress.value)) {
                            colorOsLiveUpdateManager.cancelConnected()
                        }
                    }
                }

                previousConnectionState = state
            }
        }
    }

    private fun observeAutoConnect(device: AppleDevice) {
        serviceCoroutineScope.launch {
            val suppressAutoConnectUntil = reconnectBlock(device.macAddress)
            var nextAttemptAt = 0L
            var consecutiveFailures = 0
            var connectJob: Job? = null

            fun launchAutoConnect(allowedAt: Long) {
                if (connectJob?.isActive == true) return
                connectJob = serviceCoroutineScope.launch(Dispatchers.IO) {
                    try {
                        while (isActive) {
                            val waitMs = maxOf(allowedAt, nextAttemptAt) - System.currentTimeMillis()
                            if (waitMs > 0L) delay(waitMs)
                            val now = System.currentTimeMillis()
                            val connState = device.connectionState.value
                            if (!isActive ||
                                !device.settings.value.alwaysConnectWhenAccessoryDisconnected ||
                                outOfEarA2dpBlocked.contains(device.macAddress) ||
                                now < suppressAutoConnectUntil.value ||
                                connState == ConnectionState.CONNECTED
                            ) {
                                if (connState == ConnectionState.CONNECTED) consecutiveFailures = 0
                                return@launch
                            }
                            // Wait briefly if another connect attempt is already in flight instead of cancelling.
                            if (connState == ConnectionState.CONNECTING) {
                                delay(400L)
                                continue
                            }
                            if (connState != ConnectionState.AVAILABLE) {
                                // In crowded BLE environments a brief RF drop can flicker DISCONNECTED;
                                // give it a short grace window before aborting an active retry sequence.
                                if (consecutiveFailures == 0) return@launch
                                delay(600L)
                                if (device.connectionState.value != ConnectionState.AVAILABLE) return@launch
                            }

                            Log.i(TAG, "Auto-connect: available AirPods, requesting AACP + Audio (attempt=${consecutiveFailures + 1})")
                            // On retries (or when Classic ACL isn't up yet), nudge Classic Audio
                            // profiles first so the phone initiates the ACL before L2CAP AACP.
                            if (consecutiveFailures >= 1) {
                                runCatching { device.enableAudio() }
                                    .onFailure { Log.w(TAG, "Auto-connect: pre-enableAudio failed", it) }
                                delay(500L)
                            }
                            val ok = device.connectIfAvailable()
                            if (ok || device.connectionState.value == ConnectionState.CONNECTED) {
                                // Ensure Classic A2DP + HFP audio profiles are also connected so
                                // audio routes cleanly and Android does not drop the idle ACL link.
                                runCatching { device.enableAudio() }
                                    .onFailure { Log.w(TAG, "Auto-connect: enableAudio failed", it) }
                                delay(450L)
                                if (device.queryA2dpState()?.first != true) {
                                    Log.i(TAG, "Auto-connect: A2DP still disconnected after AACP; calling connectA2dp()")
                                    runCatching { device.connectA2dp() }
                                }
                                consecutiveFailures = 0
                                return@launch
                            } else if (consecutiveFailures == 0) {
                                // First AACP attempt failed — wake Classic BT ACL immediately for fast retry.
                                runCatching { device.enableAudio() }
                                    .onFailure { Log.w(TAG, "Auto-connect: fallback enableAudio failed", it) }
                            }

                            consecutiveFailures++
                            val retryDelay = when (consecutiveFailures) {
                                1 -> 1_200L
                                2 -> 2_500L
                                else -> 4_000L
                            }
                            nextAttemptAt = System.currentTimeMillis() + retryDelay
                        }
                    } finally {
                        if (device.connectionState.value == ConnectionState.CONNECTED) {
                            consecutiveFailures = 0
                        }
                    }
                }
            }

            combine(
                device.connectionState,
                device.settings.map { it.alwaysConnectWhenAccessoryDisconnected }.distinctUntilChanged(),
                device.state.map { it.lastDisconnected }.distinctUntilChanged(),
                suppressAutoConnectUntil
            ) { connection, enabled, disconnectedAt, suppressedUntil ->
                Triple(connection, enabled, maxOf(disconnectedAt + device.reconnectDelayMs(disconnectedAt), suppressedUntil))
            }.distinctUntilChanged().collect { (connection, enabled, allowedAt) ->
                if (!enabled || outOfEarA2dpBlocked.contains(device.macAddress)) {
                    connectJob?.cancel()
                    connectJob = null
                    return@collect
                }
                when (connection) {
                    ConnectionState.CONNECTED -> {
                        consecutiveFailures = 0
                    }
                    ConnectionState.AVAILABLE -> {
                        launchAutoConnect(allowedAt)
                    }
                    // Never cancel an in-flight connectJob when connectionState moves AVAILABLE -> CONNECTING!
                    ConnectionState.CONNECTING,
                    ConnectionState.DISCONNECTING,
                    ConnectionState.DISCONNECTED -> Unit
                }
            }
        }
    }

    private fun observeLeftBehind(device: AppleDevice) {
        serviceCoroutineScope.launch {
            var previousConnection: ConnectionState? = null
            combine(
                device.connectionState,
                device.state.map { it.componentState to it.battery }.distinctUntilChanged()
            ) { connection, _ -> connection }
                .collect { connection ->
                    val wasConnected = previousConnection == ConnectionState.CONNECTED
                    val nowConnected = connection == ConnectionState.CONNECTED
                    previousConnection = connection
                    when {
                        !wasConnected && nowConnected -> {
                            leftBehindMonitor.onDeviceConnected(device)
                            ownerKeepAliveManager.onDeviceConnected(device)
                        }
                        wasConnected && !nowConnected -> {
                            leftBehindMonitor.onDeviceDisconnected(device)
                            ownerKeepAliveManager.onDeviceDisconnected(device)
                        }
                        nowConnected -> leftBehindMonitor.onBudStateUpdated(device)
                    }
                    ownerKeepAliveManager.onDeviceStateUpdated(device)
                }
        }
    }

    /**
     * Automatically starts heart-rate monitoring as soon as it is enabled
     * (`hrmAutoStart` or the heart-rate alert) and the AirPods are connected.
     *
     * Intentionally a dedicated collector instead of a check on connect: settings
     * arrive asynchronously from the database and the AACP link comes up at a different
     * time — a single check would miss depending on timing. Triggers only on connection
     * establishment or when the option is turned on, so deliberately stopping measurement
     * does not immediately restart it.
     */
    private fun observeAutoHeartRate(device: AppleDevice) {
        serviceCoroutineScope.launch {
            var previousConnection: ConnectionState? = null
            var previousAutoStart = false

            combine(
                device.settings,
                device.connectionState,
                device.state
            ) { settings, connection, state ->
                Triple(
                    settings.hrmAutoStart || settings.hrmAlertEnabled,
                    connection,
                    state.hrmState
                )
            }
                .distinctUntilChanged()
                .collect { (autoStart, connection, hrmState) ->
                    val becameConnected = previousConnection != ConnectionState.CONNECTED &&
                        connection == ConnectionState.CONNECTED
                    val autoStartJustEnabled = autoStart && !previousAutoStart

                    previousConnection = connection
                    previousAutoStart = autoStart

                    if (autoStart &&
                        connection == ConnectionState.CONNECTED &&
                        hrmState == BuddyState.INACTIVE &&
                        (becameConnected || autoStartJustEnabled)
                    ) {
                        Log.i(
                            TAG,
                            "hrmAutoStart active — starting heart-rate monitoring for " +
                                device.macAddress.toRedactedString()
                        )
                        startHeartRateWithRetries(device)
                    }
                }
        }
    }

    /**
     * Starts heart-rate monitoring and retries if no reading arrives within [hrmStartTimeoutMs].
     *
     * The start command is sent right at connection time — while the AACP session is still
     * initializing (`connectService4`, feature capabilities, Magic Keys) and the sensor buddy
     * may still be busy with head tracking. In that window the command is frequently dropped
     * without AirPods reporting an error, causing measurements to start only "rarely".
     * Therefore, the attempt is repeated up to [hrmStartAttempts] times at 10 s intervals.
     */
    private fun startHeartRateWithRetries(device: AppleDevice) {
        heartRateStartJob?.cancel()
        heartRateStartJob = serviceCoroutineScope.launch {
            repeat(hrmStartAttempts) { attempt ->
                if (device.connectionState.value != ConnectionState.CONNECTED) {
                    Log.i(TAG, "HRM start aborted: device not connected")
                    return@launch
                }
                if (device.state.value.hrmState == BuddyState.ACTIVE) {
                    Log.i(TAG, "HRM already running — no further attempt")
                    return@launch
                }

                // Wait only for **new** readings: a stale sample from an earlier
                // session must not falsely mark the attempt as successful.
                val previousTimestamp = device.state.value.currentHeartRate?.timestamp

                val sent = device.startHr()
                Log.i(
                    TAG,
                    "HRM start attempt ${attempt + 1}/$hrmStartAttempts " +
                        "sent=$sent (${device.macAddress.toRedactedString()})"
                )

                val sample = withTimeoutOrNull(hrmStartTimeoutMs) {
                    device.state
                        .map { it.currentHeartRate }
                        .filterNotNull()
                        .first { it.timestamp != previousTimestamp }
                }

                if (sample != null) {
                    Log.i(TAG, "HRM delivering readings (${sample.bpm} bpm)")
                    return@launch
                }

                Log.w(
                    TAG,
                    "No heart-rate reading after ${hrmStartTimeoutMs / 1000} s — retrying"
                )
            }

            Log.w(TAG, "HRM start abandoned after $hrmStartAttempts attempts")
        }
    }

    fun observeAppSettings(): Job {
        var oldAppSettings: AppSettingsEntity = appDataRepository.settings.value

        return serviceCoroutineScope.launch {
            appDataRepository.settings.collect { settings ->
                if (oldAppSettings.bleReportDelay != settings.bleReportDelay) {
                    bleManager.updateReportDelay(settings.bleReportDelay)
                }
                if (oldAppSettings.bleScanMode != settings.bleScanMode) {
                    bleManager.updateScanMode(settings.bleScanMode)
                }

                islandWindow.updateSettings(settings)
                oldAppSettings = settings
            }
        }
    }

    private val popupSessions =
        java.util.concurrent.ConcurrentHashMap<MacAddress, me.kavishdevar.librepods.core.bluetooth.ble.BudPopupSession>()

    private fun ownsPopup(device: AppleDevice) = !unpairedCardShown &&
        lastBottomPopupShownMac.equals(device.macAddress.value, ignoreCase = true)

    private fun hasValidBudBattery(state: AppleState): Boolean =
        state.battery.any {
            (it.component == BatteryComponent.LEFT ||
                it.component == BatteryComponent.RIGHT ||
                it.component == BatteryComponent.HEADSET) &&
                it.level in 1..100 &&
                it.status != BatteryStatus.DISCONNECTED
        }

    private fun hasBudInCase(device: AppleDevice, state: AppleState): Boolean {
        val spec = AirPodsSpecs.getSpec(device.metadata.value.model)
        if (spec.caseImageRes == null) return true // Over-ear headset (e.g. AirPods Max)
        if (state.componentState.any { it.status == ComponentStatus.IN_CASE }) return true
        // If BLE 0x07 reports either bud as CHARGING / OPTIMIZED_CHARGING, that bud is physically
        // inside the charging case even if cached componentState still reports OUT_OF_EAR.
        if (state.battery.any {
                (it.component == BatteryComponent.LEFT || it.component == BatteryComponent.RIGHT) &&
                    (it.status == BatteryStatus.CHARGING || it.status == BatteryStatus.OPTIMIZED_CHARGING)
            }
        ) return true
        // When disconnected (before AACP reports component placement), BLE 0x07 may only carry
        // caseLidOpen + battery levels without explicit IN_CASE yet. Allow popup unless both buds
        // are explicitly known to be OUT_OF_EAR / IN_EAR.
        val knownBudPlacements = state.componentState.filter {
            it.status == ComponentStatus.OUT_OF_EAR || it.status == ComponentStatus.IN_EAR
        }
        return state.caseLidOpen && knownBudPlacements.isEmpty()
    }

    private fun observePopup(device: AppleDevice) {
        serviceCoroutineScope.launch(Dispatchers.Main.immediate) {
            val session = popupSessions.getOrPut(device.macAddress) {
                me.kavishdevar.librepods.core.bluetooth.ble.BudPopupSession()
            }
            var lastHandled = 0L
            var lastPopupShownAt = 0L
            var closedSinceMs = 0L
            var pendingLidOpenForBattery = false
            var shownInCurrentOpen = false
            var previous = device.state.value.copy(caseLidOpen = false)
            combine(device.state, device.budSignalElapsedMs) { state, seen -> state to seen }
                .collect { (state, seen) ->
                    val old = previous
                    previous = state
                    val opened = state.caseLidOpen && !old.caseLidOpen
                    val closed = old.caseLidOpen && !state.caseLidOpen
                    val inEar = state.componentState.any { it.status == ComponentStatus.IN_EAR }
                    val now = android.os.SystemClock.elapsedRealtime()

                    if (closed) {
                        if (closedSinceMs == 0L) closedSinceMs = now
                    } else if (state.caseLidOpen) {
                        closedSinceMs = 0L
                    }

                    // Only treat BLE as genuinely silent after 7.5s (crowded BLE rooms easily see 3-5s gaps),
                    // or when the lid has remained closed for >= 3.5s. This prevents false open->closed->open
                    // loops from reopening the popup repeatedly!
                    val bleSilentLongEnough = lastHandled > 0L && (now - lastHandled) >= 7_500L
                    val lidClosedLongEnough = !state.caseLidOpen && closedSinceMs > 0L && (now - closedSinceMs) >= 3_500L
                    if (bleSilentLongEnough || lidClosedLongEnough) {
                        shownInCurrentOpen = false
                        pendingLidOpenForBattery = false
                    }

                    val inCase = state.componentState.any { it.status == ComponentStatus.IN_CASE }
                    if (inCase) {
                        outOfEarA2dpBlocked.remove(device.macAddress)
                        armedForEarRemoval.remove(device.macAddress)
                        reconnectBlock(device.macAddress).value = 0L
                    } else if (inEar) {
                        outOfEarA2dpBlocked.remove(device.macAddress)
                        reconnectBlock(device.macAddress).value = 0L
                    } else if (!outOfEarA2dpBlocked.contains(device.macAddress) &&
                        (opened || (seen > lastHandled && bleSilentLongEnough))
                    ) {
                        reconnectBlock(device.macAddress).value = 0L
                    }
                    val ours = ownsPopup(device)
                    if (inEar) {
                        session.inEar(seen)
                        lastHandled = maxOf(lastHandled, seen)
                        lastPopupShownAt = 0L
                        closedSinceMs = 0L
                        pendingLidOpenForBattery = false
                        shownInCurrentOpen = false
                        if (ours && proximityCardWindow.isVisible) {
                            lidCloseJob?.cancel()
                            proximityCardWindow.close()
                            me.kavishdevar.librepods.xposed.coloros.closeColorOsNativePopup()
                        }
                        return@collect
                    }
                    if (ours && proximityCardWindow.isVisible && state.battery != old.battery) {
                        proximityCardWindow.updateBatteries(state.battery)
                    }
                    val canShowPopupData = hasValidBudBattery(state) && hasBudInCase(device, state)
                    val colorOsEnabled =
                        me.kavishdevar.librepods.xposed.coloros.ColorOsIntegrationPrefs.isEnabled(this@LibrePodsService)

                    if (unpairedCardShown) return@collect
                    val budEnteredCase = hasBudInCase(device, state) && !hasBudInCase(device, old)
                    if (!canShowPopupData && !(ours && proximityCardWindow.isVisible)) {
                        if (!shownInCurrentOpen && (opened || (seen > lastHandled && seen > 0L && now - seen < 7_500L))) {
                            pendingLidOpenForBattery = true
                        }
                        // Keep dismissal timer and lastHandled fresh on ongoing packets, but do not
                        // consume a fresh open session before valid bud battery levels and a bud in case.
                        if ((shownInCurrentOpen || session.isDismissed(now)) && seen > lastHandled) {
                            session.receive(seen, now)
                            lastHandled = seen
                        }
                        if (!colorOsEnabled && ours && closed) {
                            scheduleProximityCardClose(device)
                        }
                        return@collect
                    }

                    val freshBle = seen > lastHandled && seen > 0L
                    val newBleSession = if (freshBle) {
                        val isNew = session.receive(seen, now)
                        lastHandled = seen
                        isNew
                    } else false

                    // Hard anti-loop guard: never re-trigger within 10s unless there was genuine BLE silence.
                    val inReopenCooldown = lastPopupShownAt > 0L &&
                        (now - lastPopupShownAt) in 0L until 10_000L &&
                        !bleSilentLongEnough

                    // Trigger ONCE per open-lid session (either via fresh BLE after >7.5s silence, or
                    // via lid-open / bud-placed-in-case / delayed-battery). Works identically and
                    // instantaneously for BOTH ColorOS and non-ColorOS bottom popups!
                    val stateTrigger = (opened || budEnteredCase || pendingLidOpenForBattery) &&
                        !session.isDismissed(now) &&
                        (state.caseLidOpen || (seen > 0L && now - seen < 7_500L))

                    if (!shownInCurrentOpen && !inReopenCooldown && (newBleSession || stateTrigger) && (!proximityCardWindow.isVisible || ours)) {
                        pendingLidOpenForBattery = false
                        shownInCurrentOpen = true
                        lastPopupShownAt = now
                        if (colorOsEnabled) {
                            showProximityCard(device, state)
                        } else {
                            showProximityCardOnLidOpen(device, state)
                        }
                    } else if (!colorOsEnabled && ours && closed) {
                        scheduleProximityCardClose(device)
                    }
                    if (!ownsPopup(device) || !proximityCardWindow.isVisible) return@collect
                    val closeDelay = maxOf(session.remaining(now), 5_500L)
                    lidCloseJob?.cancel()
                    lidCloseJob = serviceCoroutineScope.launch(Dispatchers.Main.immediate) {
                        delay(closeDelay)
                        if (ownsPopup(device) &&
                            device.budSignalElapsedMs.value == seen &&
                            !device.state.value.caseLidOpen
                        ) {
                            Log.i(TAG, "No AirPod BLE signal for ${closeDelay}ms and lid closed, closing popup")
                            shownInCurrentOpen = false
                            proximityCardWindow.close(lidClosed = true)
                        }
                    }
                }
        }
    }

    fun observeAppleState(device: AppleDevice) {
        observePopup(device)
        serviceCoroutineScope.launch {
            var previousState = device.state.value

            device.state.collect { state ->
                val deviceSettings = device.settings.value
                checkCaseLowBatteryNotification(device, state)


                if (state.aacpPackets != previousState.aacpPackets) {
                    if (!appDataRepository.state.value.hasConnectedToAACP) {
                        appDataRepository.updateState { it.copy(hasConnectedToAACP = true) }
                    }
                    if (appDataRepository.state.value.firstSuccessfulConnectionTime == null) {
                        appDataRepository.updateState { it.copy(firstSuccessfulConnectionTime = System.currentTimeMillis()) }
                    }
                }



                // Handle Conversation Awareness BEFORE the `when` chain as well.
                //
                // When speech starts, the CA state **and** listening mode (switch to Transparency)
                // change in the same emission. Inside the chain, the `controlStates` branch won,
                // skipping CA handling and leaving media playing.
                if (state.conversationAwarenessState != previousState.conversationAwarenessState) {
                    Log.i(
                        TAG,
                        "conversation awareness state changed for device ${device.macAddress.toRedactedString()}"
                    )
                    Log.d(
                        TAG,
                        "conversation awareness state: ${state.conversationAwarenessState}"
                    )

                    when (state.conversationAwarenessState) {
                        1 -> {
                            MediaController.startSpeaking()
                            MediaController.setVolume(
                                deviceSettings.conversationAwarenessVolume.toInt()
                            )
                        }

                        2 -> {
                            MediaController.setVolume(
                                deviceSettings.conversationAwarenessReducedVolume.toInt()
                            )
                        }

                        3 -> {
                            MediaController.setVolume(
                                deviceSettings.conversationAwarenessVolume.toInt()
                            )
                        }

                        6, 7, 8, 9 -> {
                            MediaController.stopSpeaking()
                        }
                    }

                    // In addition to volume ducking: pause media playback while the
                    // conversation is ongoing (setting, disabled by default).
                    handleConversationAwarenessMedia(
                        device = device,
                        caState = state.conversationAwarenessState,
                        enabled = deviceSettings.conversationAwarenessPauseMusicEnabled
                    )
                }

                // Second trigger to resume: returning from Transparency mode, which
                // AirPods hold during a conversation (1 = Off, 2 = ANC, 3 = Transparency,
                // 4 = Adaptive). If no end packet arrives, playback still resumes.
                val listeningModeNow =
                    state.controlStates[ControlCommandIdentifier.LISTENING_MODE]?.getOrNull(0)
                val listeningModeBefore =
                    previousState.controlStates[ControlCommandIdentifier.LISTENING_MODE]?.getOrNull(0)
                if (listeningModeNow != null &&
                    listeningModeNow != listeningModeBefore &&
                    listeningModeNow != listeningModeTransparency
                ) {
                    resumeAfterConversationAwareness(device)
                }

                if (previousState.owns && !state.owns) {
                    scheduleA2dpSuspendRecovery(device, "owns_lost")
                }

                // BLE can update the battery, lid and both ears in a single emission.
                if (state.componentState != previousState.componentState) {
                if (deviceSettings.earDetectionEnabled) {
                        processComponentStateChange(
                            device = device,
                            previousComponentState = previousState.componentState,
                            newComponentState = state.componentState,
                            disconnectWhenNotWearing = deviceSettings.disconnectWhenNotWearing
                        )
                    }
                    updateDeviceNotification(device = device)
                }
                when {
                    state.state != previousState.state -> {
                        if (MediaController.getMusicActive()) {
                            attemptConnect("media")
                        }
                    }

                    state.capabilities != previousState.capabilities -> {
                        Log.i(
                            TAG,
                            "capabilities changed for device ${device.macAddress.toRedactedString()}"
                        )
                        Log.d(TAG, "capabilities: ${state.capabilities}")

                        if (state.capabilities.isNotEmpty()) {
                            appleRepository.saveCacheFromState(device.macAddress, state)
                        }
                    }

                    !state.battery.hasSameState(previousState.battery) -> {
                        Log.i(
                            TAG,
                            "battery state changed for device ${device.macAddress.toRedactedString()}"
                        )
                        Log.d(TAG, "battery state: ${state.battery.format()}. prev: ${previousState.battery.format()}")

                        Log.d(TAG, "updating widgets")
                        updateWidgets()

                        if (islandWindow.isVisible) {
                            Log.d(TAG, "updating island window")
                            val leftBattery = state.battery.find { it.component == BatteryComponent.LEFT }
                            val rightBattery = state.battery.find { it.component == BatteryComponent.RIGHT }

                            val leftLevel = leftBattery?.level ?: 0
                            val rightLevel = rightBattery?.level ?: 0

                            val displayBatteryLevel = when {
                                leftLevel > 0 && rightLevel > 0 -> minOf(leftLevel, rightLevel)
                                leftLevel > 0 -> leftLevel
                                rightLevel > 0 -> rightLevel
                                else -> 0
                            }

                            islandWindow.updateBattery(displayBatteryLevel)
                        }

                        updateDeviceNotification(device = device)

                        // TODO:Shizuku
                        /* Log.d(TAG, "updating bluetooth metadata")
                        shizuku.setMetadata(
                            device.macAddress.value,
                            BluetoothMetadata.METADATA_UNTETHERED_CASE_BATTERY,
                            state.battery.find { it.component == BatteryComponent.CASE }?.level.toString()
                                .toByteArray()
                        )
                        shizuku.setMetadata(
                            device.macAddress.value,
                            BluetoothMetadata.METADATA_UNTETHERED_CASE_CHARGING,
                            (if (state.battery.find { it.component == BatteryComponent.CASE }?.status == BatteryStatus.CHARGING
                                || state.battery.find { it.component == BatteryComponent.CASE }?.status == BatteryStatus.OPTIMIZED_CHARGING
                            ) "1" else "0").toByteArray()
                        )
                        shizuku.setMetadata(
                            device.macAddress.value,
                            BluetoothMetadata.METADATA_UNTETHERED_LEFT_BATTERY,
                            state.battery.find { it.component == BatteryComponent.LEFT }?.level.toString()
                                .toByteArray()
                        )
                        shizuku.setMetadata(
                            device.macAddress.value,
                            BluetoothMetadata.METADATA_UNTETHERED_LEFT_CHARGING,
                            (if (state.battery.find { it.component == BatteryComponent.LEFT }?.status == BatteryStatus.CHARGING
                                || state.battery.find { it.component == BatteryComponent.LEFT }?.status == BatteryStatus.OPTIMIZED_CHARGING
                            ) "1" else "0").toByteArray()
                        )
                        shizuku.setMetadata(
                            device.macAddress.value,
                            BluetoothMetadata.METADATA_UNTETHERED_RIGHT_BATTERY,
                            state.battery.find { it.component == BatteryComponent.RIGHT }?.level.toString()
                                .toByteArray()
                        )
                        shizuku.setMetadata(
                            device.macAddress.value,
                            BluetoothMetadata.METADATA_UNTETHERED_RIGHT_CHARGING,
                            (if (state.battery.find { it.component == BatteryComponent.RIGHT }?.status == BatteryStatus.CHARGING
                                || state.battery.find { it.component == BatteryComponent.RIGHT }?.status == BatteryStatus.OPTIMIZED_CHARGING
                            ) "1" else "0").toByteArray()
                        ) */
                    }



                    state.controlStates != previousState.controlStates -> {
                        Log.i(
                            TAG,
                            "control states changed for device ${device.macAddress.toRedactedString()}"
                        )
                        Log.d(TAG, "control states: ${state.controlStates}")

                        if (state.controlStates.isNotEmpty()) {
                            appleRepository.saveCacheFromState(device.macAddress, state)
                        }

                        Log.d(TAG, "updating notification and widgets")
                        updateDeviceNotification(device = device)
                        updateWidgets()
                    }

                    state.currentHeartRate?.timestamp != previousState.currentHeartRate?.timestamp -> {
                        state.currentHeartRate?.let { heartRateSample ->
                            // Log only every 20th sample: heart rate arrives once per second
                            // and otherwise exhausts the process log quota (LOG_FLOWCTRL),
                            // causing real events like disconnects to be dropped.
                            if (heartRateLogCounter++ % 20L == 0L) {
                                Log.d(
                                    TAG,
                                    "current heart rate: ${heartRateSample.bpm} bpm, " +
                                        "timestamp: ${heartRateSample.timestamp.toJavaInstant()}"
                                )
                            }

                            processHeartRateSample(
                                heartRateSample = heartRateSample,
                                interval = state.heartRateInterval,
                                alertThreshold = deviceSettings.hrmAlertThreshold
                            )

                            // Record into workout if one is running. State is a StateFlow —
                            // the collector below updates the notification and UI.
                            workoutManager.record(heartRateSample)
                        }
                    }

                    state.recordingState != previousState.recordingState -> {
                        Log.i(
                            TAG,
                            "recording state changed for device ${device.macAddress.toRedactedString()}"
                        )
                        Log.d(TAG, "recording state: ${state.recordingState}")
                        if (previousState.recordingState.isRecording && !state.recordingState.isRecording) {
                            previousState.recordingState.recording?.let { recording ->
                                wavWriters[recording]?.close()
                            }
                        } else if (!previousState.recordingState.isRecording && state.recordingState.isRecording) {
                            state.recordingState.recording?.let { recording ->
                                try {
                                    val wavWriter = WavWriter(recording.file)
                                    wavWriters[recording] = wavWriter
                                } catch (e: Exception) {
                                    Log.e(TAG, "Failed to create WavWriter for recording: ${recording.file}", e)
                                }
                            }
                        } else {
                            Log.w(TAG, "Recording state changed but no action taken. previous: ${previousState.recordingState}, current: ${state.recordingState}")
                        }
                    }
                }
                previousState = state
            }
        }
    }

    /**
     * Shows the proximity card on lid open.
     *
     * The "both buds in case" check (`requireBothBudsInCase` setting) previously relied on
     * charging state (`status == CHARGING`/`IN_CASE`). When the buds are full and not
     * charging, both drop away and the card stayed hidden even with the lid open. Now only
     * clear counter-evidence blocks it: a bud reported as "in ear".
     */
    private fun showProximityCardOnLidOpen(
        device: AppleDevice,
        state: AppleState
    ) {
        if (me.kavishdevar.librepods.xposed.coloros.isDisplayLandscape(this)) {
            Log.i(
                TAG,
                "Device in landscape — bottom popup suppressed (${device.macAddress.toRedactedString()})"
            )
            return
        }

        // A bud in the case corroborates a fresh lid event even on an established link.
        val colorOsUiEnabled =
            me.kavishdevar.librepods.xposed.coloros.ColorOsIntegrationPrefs.isEnabled(this)
        if (!colorOsUiEnabled &&
            state.componentState.none { it.status == ComponentStatus.IN_CASE } &&
            !proximityCardAllowed()
        ) {
            Log.i(
                TAG,
                "Lid open, but connection is/was active (>3 s or ended <3 s ago) " +
                    "— no card (${device.macAddress.toRedactedString()})"
            )
            return
        }

        if (state.componentState.any { it.status == ComponentStatus.IN_EAR }) {
            Log.i(
                TAG,
                "Lid open, but a bud is in ear — no card " +
                    "(${device.macAddress.toRedactedString()})"
            )
            return
        }
        // The card supports unknown levels and receives battery updates in place.
        showProximityCard(device, state)
    }

    private fun showProximityCard(device: AppleDevice, state: AppleState) {
        if (me.kavishdevar.librepods.xposed.coloros.isDisplayLandscape(this)) {
            Log.i(
                TAG,
                "Device in landscape — bottom popup suppressed (${device.macAddress.toRedactedString()})"
            )
            return
        }
        if (!hasValidBudBattery(state) || !hasBudInCase(device, state)) {
            Log.d(
                TAG,
                "Bottom popup suppressed: bud batteries or bud in case missing (${device.macAddress.toRedactedString()})"
            )
            return
        }
        val mac = device.macAddress.value.uppercase()
        if (proximityCardWindow.isVisible && ownsPopup(device)) {
            proximityCardWindow.updateBatteries(state.battery)
            proximityCardWindow.updateConnectionState(device.connectionState.value == ConnectionState.CONNECTED)
            return
        }
        // Both event sources run through this main-thread method. An attached popup
        // is updated in place above, so a lid event and BLE signal cannot add it twice.
        lidCloseJob?.cancel()
        lastBottomPopupShownMac = mac

        Log.i(
            TAG,
            "AirPods detected – showing proximity card (${device.macAddress.toRedactedString()})"
        )
        // The reconstructed ColorOS 17 popup is the primary bottom-popup UI. Do not route
        // this path through the native ColorOS activity: that activity is OEM/version
        // dependent and could suppress the reliable in-app recreation entirely.
        proximityCardWindow.show(
            name = device.metadata.value.name,
            batteries = state.battery,
            spec = AirPodsSpecs.getSpec(device.metadata.value.model),
            onConnect = {
                serviceCoroutineScope.launch { device.connect() }
            },
            airPodsConnected = device.connectionState.value == ConnectionState.CONNECTED,
            onUserDismiss = {
                lidCloseJob?.cancel()
                popupSessions[device.macAddress]?.dismiss()
                Log.i(TAG, "Bottom popup manually dismissed for ${device.macAddress.toRedactedString()}; suppressing until lid closed (>3s) or in-ear")
            }
        )
    }

    /** Warn once when the charging case reaches 20% or below. */
    private fun checkCaseLowBatteryNotification(device: AppleDevice, state: AppleState) {
        val caseBattery = state.battery.firstOrNull { it.component == BatteryComponent.CASE }
        val level = caseBattery?.level ?: return
        val mac = device.macAddress.value.uppercase()
        // 0 is used by some incomplete/unknown packets; only warn on a real percentage.
        if (level !in 1..100 || caseBattery.status == BatteryStatus.DISCONNECTED) return

        if (level > LOW_CASE_BATTERY_THRESHOLD) {
            lowBatteryCaseWarningsShown.remove(mac)
            return
        }
        if (!lowBatteryCaseWarningsShown.add(mac)) return

        val manager = getSystemService(NotificationManager::class.java)
        val openAppIntent = PendingIntent.getActivity(
            this,
            LOW_CASE_BATTERY_NOTIFICATION_ID,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val name = device.metadata.value.name
        val text = getString(R.string.case_low_battery_text, name, level)
        val notification = NotificationCompat.Builder(this, LOW_CASE_BATTERY_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_airpods)
            .setContentTitle(getString(R.string.case_low_battery_title))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(openAppIntent)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .build()

        runCatching { manager.notify(LOW_CASE_BATTERY_NOTIFICATION_ID, notification) }
            .onFailure { Log.w(TAG, "Case low-battery notification could not be shown", it) }
        Log.i(TAG, "Case low-battery warning shown at $level% for ${device.macAddress.toRedactedString()}")
    }

    /**
     * Closes the card after lid close — briefly delayed so a single "lid closed" packet
     * doesn't dismiss the card mid-open.
     */
    private fun scheduleProximityCardClose(device: AppleDevice) {
        if (!ownsPopup(device)) return
        lidCloseJob?.cancel()
        lidCloseJob = serviceCoroutineScope.launch(Dispatchers.Main.immediate) {
            delay(350L)
            if (!device.state.value.caseLidOpen && ownsPopup(device)) {
                proximityCardWindow.close(lidClosed = true)
                me.kavishdevar.librepods.xposed.coloros.closeColorOsNativePopup(lidClosed = true)
            }
        }
    }

    fun observeAppleSettings(device: AppleDevice) {
        serviceCoroutineScope.launch {
            var previousSettings = device.settings.value

            device.settings.collect { settings ->
                if (settings != previousSettings) {
                    Log.i(TAG, "settings changed for device ${device.macAddress.toRedactedString()}")
                    Log.d(TAG, "settings: $settings")

                    appleRepository.saveSettings(device.macAddress, settings)
                    if (settings.cameraAction != previousSettings.cameraAction) {
                        runCatching {
                            device.updateCameraRawGestures(LibrePodsAccessibilityService.isCameraOpen.value)
                        }.onFailure { Log.w(TAG, "Failed to update camera raw gestures on settings change", it) }
                    }
                }
                previousSettings = settings
            }
        }
    }

    fun observeAppleMetadata(device: AppleDevice) {
        serviceCoroutineScope.launch {
            var previousMetadata = device.metadata.value

            device.metadata.collect { metadata ->
                if (metadata != previousMetadata) {
                    Log.i(TAG, "metadata changed for device ${device.macAddress.toRedactedString()}")
                    Log.d(TAG, "metadata: $metadata")

                    appleRepository.saveMetadata(device.macAddress, metadata)

                    setAppleBluetoothMetadata(device)

                    val notificationManager = getSystemService(NotificationManager::class.java)
                    val channel =
                        notificationManager.getNotificationChannel("device_${device.macAddress}")
                    channel?.name = "Device ${metadata.name}"
                    notificationManager.createNotificationChannel(channel)
                }
                previousMetadata = metadata
            }
        }
    }

    fun observeAppleMicrophoneFrames(device: AppleDevice) {
        serviceCoroutineScope.launch {
            device.microphoneFrames.collect { frame ->
                val state = device.state.value

                val recording = state.recordingState.isRecording
                val virtual = virtualMic.isStreaming

                // one decoder, two possible consumers: the WAV recorder and the virtual microphone
                if (recording || virtual) {
                    eldDecoder.decode(
                        accessUnit = frame.accessUnit
                    ) { pcm ->
                        val sampleRate = eldDecoder.sampleRate
                        val channels = eldDecoder.channelCount

                        if (recording) {
                            wavWriters[state.recordingState.recording]?.let { writer ->
                                writer.sampleRate = sampleRate
                                writer.write(pcm)
                            }
                        }

                        if (virtual) {
                            virtualMic.write(pcm, sampleRate, channels)
                        }

                        device.updateMicrophoneState {
                            it.copy(
                                isActive = true,
                                packetsReceived = it.packetsReceived + 1,
                                durationMs = it.durationMs +
                                    pcm.size * 1000L / (sampleRate * 2L * channels),
                                level = calculateLevel(pcm)
                            )
                        }
                    }
                }
            }
        }
    }

    fun showIsland(
        device: Device<*, *, *>,
        type: IslandType = IslandType.CONNECTED,
        reversed: Boolean = false,
        otherDeviceName: String? = null
    ) {
        Log.d(TAG, "Showing island window")

        val state = device.state.value
        val settings = device.settings.value

        when (state) {
            is AppleState -> {
                val device = device as AppleDevice
                val state = device.state.value
                val settings = settings as AppleSettings
                val metadata = device.metadata.value

                if (state.componentState.isEmpty() && type != IslandType.CONNECTED) return

                if (settings.showIslandPopup) {
                    val colorOsUiEnabled = me.kavishdevar.librepods.xposed.coloros.ColorOsIntegrationPrefs.isEnabled(this)
                    val colorOsNativeHooks = me.kavishdevar.librepods.xposed.coloros.ColorOsIntegrationPrefs.isNativeHooksEnabled(this)
                    if (colorOsNativeHooks && me.kavishdevar.librepods.utils.XposedServiceHolder.bindings.value != null) {
                        if (type == IslandType.CONNECTED) {
                            serviceCoroutineScope.launch(Dispatchers.IO) {
                                me.kavishdevar.librepods.xposed.coloros.triggerColorOsConnectedCapsule(this@LibrePodsService, device)
                            }
                        }
                        Log.i(TAG, "ColorOS native hooks enabled – triggered native Fluid Cloud capsule")
                        return
                    }
                    if (colorOsUiEnabled && type == IslandType.CONNECTED) {
                        val posted = runCatching { colorOsLiveUpdateManager.showConnected(device) }
                            .onFailure { Log.w(TAG, "Connected notification unavailable", it) }
                            .getOrDefault(false)
                        if (posted) return
                        colorOsLiveUpdateManager.cancelConnected()
                    }
                    if (state.componentState.isEmpty()) return
                    if (!Settings.canDrawOverlays(this)) {
                        Log.w(TAG, "No permission for SYSTEM_ALERT_WINDOW")
                        return
                    }

                    Log.i(TAG, "Showing island for device ${device.macAddress.toRedactedString()}")

                    val leftBattery = state.battery.find { it.component == BatteryComponent.LEFT }?.level ?: 0
                    val rightBattery = state.battery.find { it.component == BatteryComponent.RIGHT }?.level ?: 0
                    val batteryPercentage = leftBattery.coerceAtMost(rightBattery)

                    islandWindow.show(
                        name = metadata.name,
                        batteryLevel = batteryPercentage,
                        type = type,
                        reversed = reversed,
                        otherDeviceName = otherDeviceName,

                        openApp = {
                            val intent = Intent(
                                this,
                                MainActivity::class.java,
                            ).apply {
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                            startActivity(intent)
                        },

                        showOffListeningMode = state.controlStates[ControlCommandIdentifier.ALLOW_OFF_OPTION]?.getOrNull(0)?.toInt() == 1,
                        noiseControlModeValue = state.controlStates[ControlCommandIdentifier.LISTENING_MODE]?.getOrNull(0)?.toInt() ?: 3,
                        onNoiseControlModeChanged = {
                            device.setControlCommand(
                                ControlCommandIdentifier.LISTENING_MODE, it
                            )
                        },
                        adaptiveStrength = state.controlStates[ControlCommandIdentifier.AUTO_ANC_STRENGTH]?.getOrNull(0)?.toInt() ?: 50,
                        onAdaptiveStrengthChanged = {
                            device.setControlCommand(
                                ControlCommandIdentifier.AUTO_ANC_STRENGTH, it
                            )
                        }
                    )
                }
            }

            else -> {
                Log.d(
                    TAG,
                    "Unsupported device state: ${device.state.value.javaClass.simpleName}, not showing island"
                )
                return
            }
        }
    }

    fun updateDeviceNotification(
        device: Device<*, *, *>
    ) {
        val notificationManager = getSystemService(NotificationManager::class.java)

        val notificationIntent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            notificationIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notificationId = device.macAddress.toNotificationId()

        if (me.kavishdevar.librepods.xposed.coloros.ColorOsIntegrationPrefs.isEnabled(this)) {
            notificationManager.cancel(notificationId)
            return
        }

        if (device.connectionState.value == ConnectionState.CONNECTED || device.connectionState.value == ConnectionState.AVAILABLE) {
            when (device) {
                is AppleDevice -> {
                    Log.d(
                        TAG,
                        "Updating notification for Apple device ${device.macAddress.toRedactedString()}"
                    )

                    val updatedNotificationBuilder =
                        NotificationCompat.Builder(this, "device_${device.macAddress}")
                            .setSmallIcon(R.drawable.ic_airpods)
                            .setContentTitle(device.metadata.value.name)
                            .setContentText(device.state.value.battery.joinToString(" ") { "${it.component.name[0]}: ${it.level}%" })
                            .setContentIntent(pendingIntent)
                            .setCategory(Notification.CATEGORY_STATUS)
                            .setPriority(NotificationCompat.PRIORITY_LOW)
                            .setOngoing(true)
                    if (device.connectionState.value == ConnectionState.CONNECTED) {
                        if (device.state.value.controlStates[ControlCommandIdentifier.ALLOW_OFF_OPTION]?.getOrNull(0) == 0x01.toByte()) {
                            updatedNotificationBuilder.addAction(
                                R.drawable.ic_noise_cancellation,
                                getString(R.string.off),
                                PendingIntent.getService(
                                    this,
                                    notificationId + 1,
                                    Intent(this, LibrePodsService::class.java).apply {
                                        action = LibrePodsIntents.ACTION_SET_ANC_MODE
                                        putExtra(LibrePodsIntents.Extras.MAC_ADDRESS, device.macAddress.toString())
                                        putExtra(LibrePodsIntents.Extras.ANC_MODE, 1)
                                    },
                                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                                ),
                            )
                        }
                        updatedNotificationBuilder
                            .addAction(
                                R.drawable.ic_transparency, // icon never shows up?? (tested on AOSP ROMs)
                                getString(R.string.transparency),
                                PendingIntent.getService(
                                    this,
                                    notificationId + 3,
                                    Intent(this, LibrePodsService::class.java).apply {
                                        action = LibrePodsIntents.ACTION_SET_ANC_MODE
                                        putExtra(LibrePodsIntents.Extras.MAC_ADDRESS, device.macAddress.toString())
                                        putExtra(LibrePodsIntents.Extras.ANC_MODE, 3)
                                    },
                                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                                ),
                            )
                            .addAction(
                                R.drawable.ic_adaptive,
                                getString(R.string.adaptive),
                                PendingIntent.getService(
                                    this,
                                    notificationId + 4,
                                    Intent(this, LibrePodsService::class.java).apply {
                                        action = LibrePodsIntents.ACTION_SET_ANC_MODE
                                        putExtra(LibrePodsIntents.Extras.MAC_ADDRESS, device.macAddress.toString())
                                        putExtra(LibrePodsIntents.Extras.ANC_MODE, 4)
                                    },
                                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                                ),
                            )
                            .addAction(
                                R.drawable.ic_noise_cancellation,
                                getString(R.string.noise_cancellation),
                                PendingIntent.getService(
                                    this,
                                    notificationId + 2,
                                    Intent(this, LibrePodsService::class.java).apply {
                                        action = LibrePodsIntents.ACTION_SET_ANC_MODE
                                        putExtra(LibrePodsIntents.Extras.MAC_ADDRESS, device.macAddress.toString())
                                        putExtra(LibrePodsIntents.Extras.ANC_MODE, 2)
                                    },
                                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                                ),
                            )
                    } else {
                        updatedNotificationBuilder.addAction(
                            R.drawable.ic_power,
                            getString(R.string.connect),
                            PendingIntent.getService(
                                this,
                                notificationId + 5,
                                Intent(this, LibrePodsService::class.java).apply {
                                    action = LibrePodsIntents.ACTION_CONNECT
                                    putExtra(LibrePodsIntents.Extras.MAC_ADDRESS, device.macAddress.toString())
                                },
                                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                            )
                        )
                    }

                    val updatedNotification = updatedNotificationBuilder.build()

                    notificationManager.notify(notificationId, updatedNotification)
                }
            }

        } else {
            notificationManager.cancel(notificationId)
        }
    }

    /**
     * Keeps the live workout notification up to date and ensures heart-rate monitoring
     * is running whenever a workout is active.
     */
    private fun observeWorkout() {
        serviceCoroutineScope.launch {
            workoutManager.state.collect { state ->
                if (state.active) ensureHeartRateMonitoring()
                updateWorkoutNotification(state)
            }
        }
    }

    private fun ensureHeartRateMonitoring() {
        _devices.value.values.forEach { device ->
            if (device is AppleDevice && device.state.value.hrmState == BuddyState.INACTIVE) {
                Log.i(TAG, "workout active – starting heart rate monitoring")
                device.startHr()
            }
        }
    }

    private fun ensureWorkoutChannel() {
        val notificationManager = getSystemService(NotificationManager::class.java)
        if (notificationManager.getNotificationChannel(WORKOUT_CHANNEL_ID) == null) {
            // IMPORTANCE_HIGH is required so the notification can be promoted as a "Live Update"
            // (status bar pill); sound and vibration remain off so per-second updates don't disturb.
            notificationManager.createNotificationChannel(
                NotificationChannel(
                    WORKOUT_CHANNEL_ID,
                    getString(R.string.workout),
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = getString(R.string.workout_notification_channel_description)
                    setShowBadge(false)
                    setSound(null, null)
                    enableVibration(false)
                }
            )
        }
    }

    fun updateWorkoutNotification(state: WorkoutState = workoutManager.state.value) {
        val colorOsNative = me.kavishdevar.librepods.xposed.coloros.ColorOsIntegrationPrefs.isNativeHooksEnabled(this)
        val liveDeviceBpm = _devices.value.values
            .filterIsInstance<AppleDevice>()
            .firstNotNullOfOrNull { it.state.value.currentHeartRate?.bpm?.takeIf { b -> b > 0 } }

        // Sync workout telemetry to ColorOS 17 native Xposed Fluid Cloud ONLY when native hooks are active
        val publishedToFluidCloud = if (colorOsNative) {
            runCatching {
                val rawSamples = state.samples
                val maxPoints = 120
                val compactSamples = if (rawSamples.size <= maxPoints) {
                    IntArray(rawSamples.size) { rawSamples[it].bpm }
                } else {
                    IntArray(maxPoints) { i ->
                        val idx = ((i.toFloat() / (maxPoints - 1)) * (rawSamples.size - 1)).toInt()
                            .coerceIn(0, rawSamples.lastIndex)
                        rawSamples[idx].bpm
                    }
                }
                val fluidState = me.kavishdevar.librepods.xposed.coloros.WorkoutFluidState(
                    active = state.active,
                    paused = state.paused,
                    bpm = state.latestBpm ?: liveDeviceBpm ?: -1,
                    elapsedSeconds = state.measuredSeconds,
                    minBpm = state.minBpm ?: -1,
                    avgBpm = state.averageBpm ?: -1,
                    maxBpm = state.maxBpm ?: -1,
                    samples = compactSamples,
                    zoneCounts = IntArray(5) { state.zoneCounts.getOrElse(it) { 0 } },
                    time = System.currentTimeMillis()
                )
                me.kavishdevar.librepods.xposed.coloros.publishColorOsWorkoutState(fluidState)
            }.onFailure { Log.w(TAG, "Failed to sync workout state to ColorOS Fluid Cloud", it) }.getOrDefault(false)
        } else {
            false
        }

        if (!state.active || (colorOsNative && publishedToFluidCloud)) {
            colorOsLiveUpdateManager.cancelWorkout()
            return
        }

        colorOsLiveUpdateManager.showWorkout(
            state = state,
            liveFallbackBpm = liveDeviceBpm,
            pauseAction = workoutAction(
                if (state.paused) ACTION_WORKOUT_RESUME else ACTION_WORKOUT_PAUSE,
                21
            ),
            endAction = workoutAction(ACTION_WORKOUT_END, 22)
        )
    }

    private fun workoutAction(action: String, requestCode: Int): PendingIntent =
        PendingIntent.getService(
            this,
            requestCode,
            Intent(this, LibrePodsService::class.java).setAction(action),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    private fun buildWorkoutNotification(state: WorkoutState): Notification {
        val bpm = state.latestBpm
        val elapsed = formatWorkoutDuration(state.measuredSeconds)

        val openAppIntent = PendingIntent.getActivity(
            this,
            20,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = Notification.Builder(this, WORKOUT_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_airpods)
            .setContentTitle(getString(R.string.workout))
            .setContentText(
                when {
                    state.paused -> getString(R.string.workout_paused_elapsed, elapsed)
                    bpm != null -> getString(R.string.workout_notification_text, bpm, elapsed)
                    else -> getString(R.string.workout_waiting)
                }
            )
            .setContentIntent(openAppIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(Notification.CATEGORY_WORKOUT)

        builder.addAction(
            Notification.Action.Builder(
                android.graphics.drawable.Icon.createWithResource(this, android.R.drawable.ic_media_pause),
                getString(if (state.paused) R.string.workout_resume else R.string.workout_pause),
                workoutAction(
                    if (state.paused) ACTION_WORKOUT_RESUME else ACTION_WORKOUT_PAUSE,
                    21
                )
            ).build()
        )

        builder.addAction(
            Notification.Action.Builder(
                android.graphics.drawable.Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel),
                getString(R.string.workout_finish),
                workoutAction(ACTION_WORKOUT_END, 22)
            ).build()
        )

        // Android 16+ ("rich ongoing notification"): ProgressStyle renders heart-rate zones
        // as colored segments in the expanded card. The status bar pill shows current bpm
        // via shortCriticalText.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) {
            builder.setRequestPromotedOngoing(true)
            if (bpm != null) builder.setShortCriticalText(bpm.toString())
            builder.setStyle(buildWorkoutProgressStyle(state))

            Log.d(
                TAG,
                "workout notification: promoted=${getSystemService(NotificationManager::class.java).canPostPromotedNotifications()} " +
                    "promotable=${builder.build().hasPromotableCharacteristics()} bpm=$bpm"
            )
        }

        return builder.build()
    }

    @RequiresApi(Build.VERSION_CODES.BAKLAVA)
    private fun buildWorkoutProgressStyle(state: WorkoutState): Notification.ProgressStyle {
        val style = Notification.ProgressStyle()
        // false: the status bar pill displays shortCriticalText (bpm) instead of
        // percentage progress. The bar itself is kept.
        style.setStyledByProgress(false)
        style.setProgressIndeterminate(false)
        style.setProgressTrackerIcon(Icon.createWithResource(this, R.drawable.ic_airpods))

        // Segments = share of each zone in total workout time (sums to 100).
        val filled = HeartRateZone.entries.filter { state.zoneCount(it) > 0 }
        var remaining = 100
        val segments = filled.mapIndexedNotNull { index, zone ->
            val length = if (index == filled.lastIndex) {
                remaining
            } else {
                ((state.zoneCount(zone) * 100) / state.measuredSeconds.coerceAtLeast(1))
                    .coerceAtMost(remaining)
            }
            remaining -= length

            if (length <= 0) null
            else Notification.ProgressStyle.Segment(length).setColor(zone.argb)
        }

        if (segments.isNotEmpty()) style.setProgressSegments(segments)

        // Marker (AirPods) moves along the bar with the current heart rate.
        state.latestBpm?.let { bpm ->
            style.setProgress(((bpm.coerceIn(30, 200) - 30) * 100) / 170)
        }

        return style
    }
    private fun renderWorkoutGraphBitmap(state: WorkoutState, widthPx: Int, heightPx: Int): android.graphics.Bitmap {
        val samples = state.samples
        val bitmap = android.graphics.Bitmap.createBitmap(widthPx, heightPx, android.graphics.Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(bitmap)

        val minBpm = samples.minOfOrNull { it.bpm } ?: 0
        val maxBpm = samples.maxOfOrNull { it.bpm } ?: 0

        val dataLow = (minBpm / 10) * 10
        val dataHigh = ((maxBpm + 9) / 10) * 10

        var axisLow = 50
        var axisHigh = 100

        if (dataHigh - dataLow <= 50) {
            when {
                dataHigh > axisHigh -> {
                    axisHigh = dataHigh
                    axisLow = dataHigh - 50
                }

                dataLow < axisLow -> {
                    axisLow = dataLow
                    axisHigh = dataLow + 50
                }
            }
        } else {
            axisLow = dataLow
            axisHigh = dataHigh
        }

        axisLow = axisLow.coerceAtLeast(30)
        axisHigh = axisHigh.coerceAtMost(200)

        // Background
        val bgPaint = android.graphics.Paint().apply {
            color = 0xFF232529.toInt()
            style = android.graphics.Paint.Style.FILL
        }
        val bgRect = android.graphics.RectF(0f, 0f, widthPx.toFloat(), heightPx.toFloat())
        canvas.drawRoundRect(bgRect, 28f, 28f, bgPaint)

        val gutter = 56f
        val chartWidth = widthPx - gutter - 16f
        val chartHeight = heightPx - 32f
        val topY = 16f
        val bottomY = topY + chartHeight
        val span = (axisHigh - axisLow).toFloat()
        val total = (samples.size - 1).toFloat()

        fun xOf(index: Int): Float = gutter + chartWidth * (index / total)
        fun yOf(bpm: Int): Float = bottomY - chartHeight * ((bpm - axisLow) / span)

        // Grid lines
        val gridPaint = android.graphics.Paint().apply {
            color = 0x26FFFFFF.toInt()
            strokeWidth = 2f
            style = android.graphics.Paint.Style.STROKE
        }
        val textPaint = android.graphics.Paint().apply {
            color = 0x8CFFFFFF.toInt()
            textSize = 22f
            isAntiAlias = true
        }

        for (value in axisLow..axisHigh step 10) {
            val y = yOf(value)
            canvas.drawLine(gutter, y, widthPx - 16f, y, gridPaint)
            canvas.drawText(value.toString(), 8f, y + 7f, textPaint)
        }

        // Area under the curve
        val fillPath = android.graphics.Path()
        val linePath = android.graphics.Path()

        samples.forEachIndexed { index, sample ->
            val x = xOf(index)
            val y = yOf(sample.bpm)

            if (index == 0) {
                linePath.moveTo(x, y)
                fillPath.moveTo(x, bottomY)
                fillPath.lineTo(x, y)
            } else {
                linePath.lineTo(x, y)
                fillPath.lineTo(x, y)
            }
        }

        val lastX = xOf(samples.lastIndex)
        val lastY = yOf(samples.last().bpm)

        fillPath.lineTo(lastX, bottomY)
        fillPath.close()

        val fillPaint = android.graphics.Paint().apply {
            color = 0x33007AFF.toInt()
            style = android.graphics.Paint.Style.FILL
            isAntiAlias = true
        }
        canvas.drawPath(fillPath, fillPaint)

        val linePaint = android.graphics.Paint().apply {
            color = 0xFF007AFF.toInt()
            strokeWidth = 4f
            style = android.graphics.Paint.Style.STROKE
            strokeCap = android.graphics.Paint.Cap.ROUND
            strokeJoin = android.graphics.Paint.Join.ROUND
            isAntiAlias = true
        }
        canvas.drawPath(linePath, linePaint)

        val pointPaint = android.graphics.Paint().apply {
            color = 0xFFFFFFFF.toInt()
            style = android.graphics.Paint.Style.FILL
            isAntiAlias = true
        }
        canvas.drawCircle(lastX, lastY, 6f, pointPaint)

        return bitmap
    }



    private fun formatWorkoutDuration(seconds: Int): String =
        "%d:%02d".format(seconds / 60, seconds % 60)

    fun startForegroundNotification() {
        val disconnectedNotificationChannel = NotificationChannel(
            "foreground_service_status",
            getString(R.string.foreground_service_status),
            NotificationManager.IMPORTANCE_NONE
        )

        val hrmAlertChannel = NotificationChannel(
            "hrm_alert",
            getString(R.string.heart_rate_alert),
            NotificationManager.IMPORTANCE_HIGH
        )
        val lowCaseBatteryChannel = NotificationChannel(
            LOW_CASE_BATTERY_CHANNEL_ID,
            getString(R.string.case_low_battery_channel),
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = getString(R.string.case_low_battery_channel_description)
            setShowBadge(true)
        }

        val notificationManager = getSystemService(NotificationManager::class.java)
        notificationManager.createNotificationChannel(disconnectedNotificationChannel)
        notificationManager.createNotificationChannel(hrmAlertChannel)
        notificationManager.createNotificationChannel(lowCaseBatteryChannel)

        val notificationSettingsIntent = Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS).apply {
            putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
            putExtra(Settings.EXTRA_CHANNEL_ID, "foreground_service_status")
        }

        val pendingIntentNotifDisable = PendingIntent.getActivity(
            this,
            0,
            notificationSettingsIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(this, "foreground_service_status")
            .setSmallIcon(R.drawable.ic_airpods).setContentTitle(getString(R.string.service_running))
            .setContentText(getString(R.string.foreground_notification_description))
            .setContentIntent(pendingIntentNotifDisable).setCategory(Notification.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW).setOngoing(true).build()

        try {
            startForeground(1, notification)
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    fun handleSetAncModeFromWidget(appWidgetId: Int, ancMode: Int, explicitMac: MacAddress? = null) {
        val device =
            widgetConfigRepository.widgetConfigs.value.find { it.appWidgetId == appWidgetId }
                ?.let { config -> devices.value[config.macAddress] }
                ?: explicitMac?.let { devices.value[it] }
                ?: devices.value.values.firstOrNull { it.connectionState.value == ConnectionState.CONNECTED }
                ?: devices.value.values.filterIsInstance<AppleDevice>().firstOrNull()

        if (device is AppleDevice && ancMode in 1..4) {
            Log.i(TAG, "Widget setting ANC mode to $ancMode for ${device.macAddress.toRedactedString()}")
            device.setControlCommand(ControlCommandIdentifier.LISTENING_MODE, ancMode)
            updateWidgets()
        } else {
            Log.w(TAG, "Widget ANC command ignored: device=$device ancMode=$ancMode")
        }
    }

    fun handleConnectFromWidget(explicitMac: MacAddress? = null) {
        val device = explicitMac?.let { devices.value[it] }
            ?: devices.value.values.filterIsInstance<AppleDevice>().firstOrNull()
        if (device != null) {
            Log.i(TAG, "Widget connecting device ${device.macAddress.toRedactedString()}")
            device.connect()
            updateWidgets()
        } else {
            Log.w(TAG, "Widget connect ignored: no device available")
        }
    }

    fun handleCycleAncOrConnectFromWidget(explicitMac: MacAddress? = null) {
        val device = explicitMac?.let { devices.value[it] as? AppleDevice }
            ?: devices.value.values.filterIsInstance<AppleDevice>().firstOrNull {
                it.connectionState.value == ConnectionState.CONNECTED
            }
            ?: devices.value.values.filterIsInstance<AppleDevice>().firstOrNull()

        if (device == null) {
            Log.w(TAG, "Widget cycle ANC ignored: no AppleDevice available")
            return
        }
        if (device.connectionState.value != ConnectionState.CONNECTED) {
            Log.i(TAG, "Compact widget tapped while disconnected -> connecting ${device.macAddress.toRedactedString()}")
            device.connect()
            updateWidgets()
            return
        }

        val current = device.state.value
            .controlStates[ControlCommandIdentifier.LISTENING_MODE]
            ?.getOrNull(0)?.toInt()?.and(0xFF) ?: 2
        val allowOff = device.state.value
            .controlStates[ControlCommandIdentifier.ALLOW_OFF_OPTION]
            ?.getOrNull(0) == 0x01.toByte()
        val cycleOrder = if (allowOff) listOf(2, 4, 3, 1) else listOf(2, 4, 3)
        val nextIndex = (cycleOrder.indexOf(current) + 1) % cycleOrder.size
        val nextMode = cycleOrder[nextIndex]
        Log.i(TAG, "Compact widget cycling ANC $current -> $nextMode for ${device.macAddress.toRedactedString()}")
        device.setControlCommand(ControlCommandIdentifier.LISTENING_MODE, nextMode)
        updateWidgets()
    }

    fun updateWidgets() {
        CouiWidgetRenderer.updateAllWidgets(this, widgetConfigRepository.widgetConfigs.value)
        runCatching {
            android.service.quicksettings.TileService.requestListeningState(
                this,
                ComponentName(this, AirPodsQSService::class.java)
            )
        }
    }

    private fun processComponentStateChange(
        device: Device<*, *, *>,
        previousComponentState: Set<DeviceComponentState>,
        newComponentState: Set<DeviceComponentState>,
        disconnectWhenNotWearing: Boolean
    ) {
        val old = earPresenceOf(previousComponentState)
        val new = earPresenceOf(newComponentState)

        // When at least one bud is placed back into the case, cleanly clear the out-of-ear A2DP block
        // and the "both in ear" armed state (even if EarPresence stays NONE -> NONE!).
        val anyInCase = newComponentState.any { it.status == ComponentStatus.IN_CASE }
        if (anyInCase) {
            if (outOfEarA2dpBlocked.remove(device.macAddress)) {
                Log.d(TAG, "Bud placed in case -> clearing out-of-ear A2DP block for ${device.macAddress.toRedactedString()}")
            }
            armedForEarRemoval.remove(device.macAddress)
            if (reconnectBlock(device.macAddress).value == Long.MAX_VALUE) {
                reconnectBlock(device.macAddress).value = 0L
            }
        }

        // Once both buds have been detected in-ear simultaneously, auto-disconnect on removal
        // is armed (and stays armed even after reinserting a single bud until IN_CASE).
        if (new == EarPresence.FULL) {
            armedForEarRemoval.add(device.macAddress)
        }

        if (old == new) return

        Log.d(TAG, "earPresence: $old -> $new (armed=${armedForEarRemoval.contains(device.macAddress)})")



        // new != NONE because old!=new
        if (old == EarPresence.NONE) {
            outOfEarA2dpBlocked.remove(device.macAddress)
            reconnectBlock(device.macAddress).value = 0L
            lastEarRemovalDisconnectAt = 0L
            me.kavishdevar.librepods.xposed.coloros.closeColorOsNativePopup()
                if (device is AppleDevice &&
                    me.kavishdevar.librepods.xposed.coloros.ColorOsIntegrationPrefs.isEnabled(this)) {
                    showColorOsConnection(device)
                } else {
                    showIsland(device, IslandType.CONNECTED)
                }
            Log.i(TAG, "User put in at least one component, showing island.")
        }

        if (new == EarPresence.NONE && appDataRepository.settings.value.islandSettings.keepCompactVisible) {
            islandWindow.close()
        }

        var justEnabledA2dp = false

        when {
            old == EarPresence.NONE -> {
                // Buds are back in ear — cancel any pending "disconnect when not wearing"
                // timer and reconnect audio (A2DP).
                earRemovalJob?.cancel()
                Log.d(
                    TAG,
                    "User put in at least one component, enabling audio for device ${device.macAddress.toRedactedString()}"
                )
                device.enableAudio()
                device.connectA2dp()
                justEnabledA2dp = true

                device.waitForA2dpConnection(this) {
                    MediaController.sendPlay()
                    MediaController.iPausedTheMedia = false
                }

                if (MediaController.getMusicActive()) {
                    MediaController.userPlayedTheMedia = true
                }
                if (new == EarPresence.PARTIAL) {
                    MediaController.sendPlay()
                    MediaController.iPausedTheMedia = false
                }
            }

            new == EarPresence.NONE -> {
                MediaController.sendPause(force = true)
                if (disconnectWhenNotWearing && armedForEarRemoval.contains(device.macAddress)) {
                    // Do not disconnect immediately: short grace period against false readings when adjusting.
                    earRemovalJob?.cancel()
                    earRemovalJob = serviceCoroutineScope.launch {
                        delay(earRemovalGraceMs)
                        val currentComponents = (device as? AppleDevice)
                            ?.state?.value?.componentState
                            ?: newComponentState
                        if (earPresenceOf(currentComponents) != EarPresence.NONE) {
                            Log.d(TAG, "Buds back in ear — disconnect cancelled")
                            return@launch
                        }

                        val now = System.currentTimeMillis()
                        if (now - lastEarRemovalDisconnectAt < earRemovalDisconnectCooldownMs) {
                            Log.d(
                                TAG,
                                "Disconnect due to 'not wearing' skipped (cooldown active)"
                            )
                            return@launch
                        }
                        lastEarRemovalDisconnectAt = now

                        val stillOutOfCase = currentComponents.none { it.status == ComponentStatus.IN_CASE }
                        Log.d(
                            TAG,
                            "Disconnecting audio for device ${device.macAddress.toRedactedString()} " +
                                "because user took out all components (disconnectWhenNotWearing=true, outOfCase=$stillOutOfCase)"
                        )
                        if (stillOutOfCase) {
                            // As long as both buds are out of ear and have not been returned to the case,
                            // A2DP must not automatically reconnect to them.
                            outOfEarA2dpBlocked.add(device.macAddress)
                            reconnectBlock(device.macAddress).value = Long.MAX_VALUE
                        } else {
                            reconnectBlock(device.macAddress).value = System.currentTimeMillis() + autoConnectAfterEarRemovalMs
                        }
                        device.disableAudio()
                        device.disconnectAudio()
                    }
                }
            }
        }

        when {
            new == EarPresence.FULL -> {
                Log.d("AirPodsParser", "User put in all components.")
                MediaController.userPlayedTheMedia = false
                if (!justEnabledA2dp) {
                    MediaController.sendPlay()
                    MediaController.iPausedTheMedia = false
                }
            }

            old == EarPresence.FULL -> {
                Log.d("AirPodsParser", "User took one out.")
                MediaController.userPlayedTheMedia = false
                if (new == EarPresence.PARTIAL) {
                    MediaController.sendPause()
                }
            }
        }
    }

    /**
     * Pauses media playback while Conversation Awareness detects speech,
     * and resumes only once the conversation ends.
     *
     * AirPods state values:
     *  - **1** speech detected, **2/3** intermediate volume steps **during**
     *    speech, **6..9** speech ended.
     *
     * Previously resuming on "anything other than 1" restarted playback right after
     * pausing because AirPods send 2/3 repeatedly during a conversation. Therefore
     * playback only resumes on 6..9.
     */
    private fun handleConversationAwarenessMedia(
        device: AppleDevice,
        caState: Int,
        enabled: Boolean
    ) {
        if (caState in 1..3) {
            if (!enabled) return
            if (conversationPauseDevice == device.macAddress) return
            if (!MediaController.getMusicActive()) return

            Log.i(
                TAG,
                "Conversation awareness started – pausing media " +
                    "(${device.macAddress.toRedactedString()})"
            )
            MediaController.sendPause(force = true)
            conversationPauseDevice = device.macAddress
        } else if (caState in 6..9) {
            resumeAfterConversationAwareness(device)
        } else {
            Log.d(TAG, "Conversation awareness state $caState — no action")
        }
    }

    /**
     * Resumes playback if **we** paused it for Conversation Awareness.
     *
     * Second trigger alongside the end packet: AirPods switch back to ANC/Adaptive
     * when speech ends. If no end packet arrives, playback still resumes.
     */
    private fun resumeAfterConversationAwareness(device: AppleDevice) {
        if (conversationPauseDevice != device.macAddress) return

        conversationPauseDevice = null
        Log.i(
            TAG,
            "Conversation awareness ended – resuming media " +
                "(${device.macAddress.toRedactedString()})"
        )
        MediaController.sendPlay()
    }

    private fun processHeartRateSample(heartRateSample: HeartRateSample, interval: Duration, alertThreshold: Int) {
        CoroutineScope(Dispatchers.IO).launch {
            heartRateRepository.insert(heartRateSample)
        }

        CoroutineScope(Dispatchers.Default).launch {
            val notificationManager = getSystemService(NotificationManager::class.java)

            if (heartRateSample.bpm > alertThreshold) {
                val notification = NotificationCompat.Builder(this@LibrePodsService, "hrm_alert")
                    .setSmallIcon(R.drawable.ic_pulse_alert)
                    .setContentTitle(getString(R.string.high_heart_rate))
                    .setContentText(
                        getString(
                            R.string.high_heart_rate_notification_text,
                            heartRateSample.bpm
                        )
                    )
                    .setPriority(NotificationCompat.PRIORITY_MAX)
                    .setOngoing(true)
                    .build()

                notificationManager.notify(999, notification)
            } else {
                if (notificationManager.activeNotifications.any { it.id == 999 }) {
                    notificationManager.cancel(999)
                }
            }
        }

        CoroutineScope(Dispatchers.IO).launch {
            if (SdkExtensions.getExtensionVersion(Build.VERSION_CODES.UPSIDE_DOWN_CAKE) >= 7) {
                if (checkSelfPermission(HealthPermission.getWritePermission(HeartRateRecord::class)) != PackageManager.PERMISSION_GRANTED) return@launch
                val healthConnectHeartRateSample = HeartRateRecord.Sample(
                    time = heartRateSample.timestamp.toJavaInstant(),
                    beatsPerMinute = heartRateSample.bpm.toLong()
                )

                val zoneOffset =
                    ZoneOffset.systemDefault().rules.getOffset(heartRateSample.timestamp.toJavaInstant())

                val heartRateRecord = HeartRateRecord(
                    startTime = (heartRateSample.timestamp - interval).toJavaInstant(),
                    endTime = heartRateSample.timestamp.toJavaInstant(),
                    startZoneOffset = zoneOffset,
                    endZoneOffset = zoneOffset,
                    samples = listOf(healthConnectHeartRateSample),
                    metadata = androidx.health.connect.client.records.metadata.Metadata.autoRecorded(
                        device = androidx.health.connect.client.records.metadata.Device(type = androidx.health.connect.client.records.metadata.Device.TYPE_HEARABLE)
                    )
                )

                if (healthConnectClient != null) {
                    CoroutineScope(Dispatchers.IO).launch {
                        try {
                            healthConnectClient!!.insertRecords(listOf(heartRateRecord))
                        } catch (e: Exception) {
                            Log.e(TAG, "Error inserting heart rate record", e)
                        }
                    }
                } else {
                    Log.w(TAG, "Health Connect client not available")
                }
            } else {
                Log.d(TAG, "U SDK Extension <7")
            }
        }
    }

    // TODO: Shizuku
    private fun setAppleBluetoothMetadata(
        @Suppress("unused") device: AppleDevice
    ) {
        /* val macAddress = device.macAddress.value
        val metadata = device.metadata.value
        val spec = AirPodsSpecs.getSpec(metadata.model)

        shizuku.setMetadata(
            macAddress,
            BluetoothMetadata.METADATA_MAIN_ICON,
            resToUri(spec.primaryImageRes).toString().toByteArray()
        )
        shizuku.setMetadata(
            macAddress, BluetoothMetadata.METADATA_MODEL_NAME, metadata.modelNumber.toByteArray()
        )
        shizuku.setMetadata(
            macAddress,
            BluetoothMetadata.METADATA_DEVICE_TYPE,
            BluetoothMetadata.DEVICE_TYPE_UNTETHERED_HEADSET.toByteArray()
        )
        spec.caseImageRes?.let {
            shizuku.setMetadata(
                macAddress,
                BluetoothMetadata.METADATA_UNTETHERED_CASE_ICON,
                resToUri(it).toString().toByteArray()
            )
        }
//        shizuku.setMetadata(
//            macAddress,
//            BluetoothMetadata.METADATA_UNTETHERED_RIGHT_ICON,
//            resToUri(spec.components.find { it.type == DeviceComponent.RIGHT }.imageRes).toString().toByteArray()
//        )
//        shizuku.setMetadata(
//            macAddress,
//            BluetoothMetadata.METADATA_UNTETHERED_LEFT_ICON,
//            resToUri(spec.components.find { it.type == DeviceComponent.LEFT }.imageRes).toString().toByteArray()
//        )
        shizuku.setMetadata(
            macAddress,
            BluetoothMetadata.METADATA_MANUFACTURER_NAME,
            metadata.manufacturer.toByteArray()
        )
        shizuku.setMetadata(
            macAddress, BluetoothMetadata.METADATA_COMPANION_APP, "me.kavishdevar.librepods".toByteArray()
        )
        shizuku.setMetadata(
            macAddress,
            BluetoothMetadata.METADATA_UNTETHERED_CASE_LOW_BATTERY_THRESHOLD,
            "20".toByteArray()
        )
        shizuku.setMetadata(
            macAddress,
            BluetoothMetadata.METADATA_UNTETHERED_LEFT_LOW_BATTERY_THRESHOLD,
            "20".toByteArray()
        )
        shizuku.setMetadata(
            macAddress,
            BluetoothMetadata.METADATA_UNTETHERED_RIGHT_LOW_BATTERY_THRESHOLD,
            "20".toByteArray()
        )
        Log.d(TAG, "Metadata set for apple device ${device.macAddress.toRedactedString()}")
     */
    }

    private var isVoipCallRinging = false
    private var activeVoipInfo: LibrePodsNotificationListenerService.VoipCallInfo? = null
    private var pendingVoipEndJob: Job? = null
    private var voipGestureActivationJob: Job? = null

    private var accessibilityDisconnectedSince = 0L
    private var lastAccessibilityRestartAt = 0L

    private fun handleVoipCallRinging(info: LibrePodsNotificationListenerService.VoipCallInfo) {
        if (isVoipCallRinging) return
        voipGestureActivationJob?.cancel()
        voipGestureActivationJob = null
        pendingVoipEndJob?.cancel()
        pendingVoipEndJob = null
        isVoipCallRinging = true
        activeVoipInfo = info

        // Only with connected AirPods: without an AACP connection there is no sensor data,
        // the gesture could never trigger — and the toast would simply be misleading.
        val connectedDevice = connectedAppleDevice()

        if (connectedDevice != null) {
            Log.i(TAG, "VoIP call ringing (${info.packageName}) - starting Head Gestures detection")
            mainExecutor.execute {
                Toast.makeText(
                    this,
                    "VoIP Call (${info.packageName}): Nod to answer, Shake to reject",
                    Toast.LENGTH_LONG
                ).show()
            }

            connectedDevice.detectHeadGestures { accept ->
                if (!isVoipCallRinging) return@detectHeadGestures
                voipGestureActivationJob?.cancel()
                voipGestureActivationJob = null
                isVoipCallRinging = false
                LibrePodsNotificationListenerService.instance?.markKeyHandled(info.notificationKey)

                try {
                    if (accept) {
                        Log.i(TAG, "VoIP Call accepted via nod")
                        val clicked = LibrePodsAccessibilityService.instance.value?.clickNotificationAction(listOf("annehmen", "accept", "answer")) ?: false
                        if (!clicked) {
                            sendVoipPendingIntent(info.acceptIntent)
                        }
                        mainExecutor.execute {
                            Toast.makeText(this, "VoIP Call accepted", Toast.LENGTH_SHORT).show()
                        }
                    } else {
                        Log.i(TAG, "VoIP Call rejected via shake")
                        val clicked = LibrePodsAccessibilityService.instance.value?.clickNotificationAction(listOf("ablehnen", "decline", "reject")) ?: false
                        if (!clicked) {
                            sendVoipPendingIntent(info.declineIntent)
                        }
                        mainExecutor.execute {
                            Toast.makeText(this, "VoIP Call rejected", Toast.LENGTH_SHORT).show()
                        }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error performing VoIP call intent action", e)
                } finally {
                    connectedDevice.stopHeadTracking()
                    activeVoipInfo = null
                }
            }
        } else {
            Log.i(
                TAG,
                "VoIP call ringing (${info.packageName}), but no AirPods connected — skipping head gestures"
            )
        }
    }

    private fun sendVoipPendingIntent(pendingIntent: PendingIntent?) {
        if (pendingIntent == null) return

        try {
            val options = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                ActivityOptions.makeBasic().apply {
                    pendingIntentBackgroundActivityStartMode = ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED
                }.toBundle()
            } else {
                null
            }
            pendingIntent.send(this, 0, null, null, null, null, options)
            Log.i(TAG, "Sent VoIP PendingIntent via standard send with BAL options")
        } catch (e: Exception) {
            Log.e(TAG, "Standard send of VoIP PendingIntent failed", e)
        }

        val privilegedShell = me.kavishdevar.librepods.core.privileged.PrivilegedShell
        if (privilegedShell.hasShizukuPermission() || privilegedShell.isRootAvailable()) {
            try {
                val intentMethod = PendingIntent::class.java.getDeclaredMethod("getIntent")
                val intent = intentMethod.invoke(pendingIntent) as? Intent
                if (intent != null) {
                    val action = intent.action ?: ""
                    val component = intent.component?.flattenToString() ?: ""
                    val isBroadcast = pendingIntent.isBroadcast
                    val isService = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) pendingIntent.isForegroundService else false

                    Log.i(TAG, "Privileged fallback (Shizuku-first) for VoIP intent: action=$action, component=$component, isBroadcast=$isBroadcast, isService=$isService")

                    if (component.isNotEmpty()) {
                        if (isBroadcast) {
                            privilegedShell.execArgs(arrayOf("am", "broadcast", "-a", action, "-n", component))
                        } else if (isService) {
                            privilegedShell.execArgs(arrayOf("am", "start-foreground-service", "-a", action, "-n", component))
                        } else {
                            privilegedShell.execArgs(arrayOf("am", "start", "-W", "--display", "0", "-a", action, "-n", component, "--flag", "0x10000000"))
                            privilegedShell.execArgs(arrayOf("am", "start", "-a", action, "-n", component))
                        }
                    } else if (action.isNotEmpty()) {
                        privilegedShell.execArgs(arrayOf("am", "start", "-a", action))
                    }
                }
            } catch (t: Throwable) {
                Log.w(
                    TAG,
                    "Privileged fallback for VoIP PendingIntent not possible: " +
                        "${t.javaClass.simpleName}: ${t.message}"
                )
            }
        }
    }

    private fun dispatchCallKeyevent(keyCode: Int) {
        try {
            val audioManager = getSystemService(AudioManager::class.java)
            val eventDown = android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, keyCode)
            val eventUp = android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, keyCode)
            audioManager?.dispatchMediaKeyEvent(eventDown)
            audioManager?.dispatchMediaKeyEvent(eventUp)
        } catch (e: Exception) {
            Log.w(TAG, "AudioManager.dispatchMediaKeyEvent failed for keyCode $keyCode", e)
        }

        try {
            // Shizuku first, Root only as fallback
            me.kavishdevar.librepods.core.privileged.PrivilegedShell.execArgs(
                arrayOf("input", "keyevent", keyCode.toString())
            )
        } catch (_: Exception) {}
    }

    fun isAnyCallActive(): Boolean {
        return virtualMic.isStreaming || isPhoneCallActive() || isVoipCallActive() || isVoipCallRinging
    }

    fun isPhoneCallActive(): Boolean {
        return try {
            val telephonyManager = getSystemService(TelephonyManager::class.java)
            val callState = telephonyManager?.callState ?: TelephonyManager.CALL_STATE_IDLE
            (callState == TelephonyManager.CALL_STATE_OFFHOOK) ||
            (callState == TelephonyManager.CALL_STATE_RINGING)
        } catch (_: Exception) {
            false
        }
    }

    private fun isVoipAudioModeActive(): Boolean {
        // Do not treat a cellular call's SCO route as VoIP; the manager leaves those calls alone.
        if (isPhoneCallActive()) return false

        val audioManager = getSystemService(AudioManager::class.java)
        val mode = audioManager?.mode
        val communicationMode =
            mode == AudioManager.MODE_IN_COMMUNICATION || mode == AudioManager.MODE_IN_CALL
        val scoRouteSelected = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            audioManager?.communicationDevice?.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO

        return communicationMode || scoRouteSelected
    }

    fun hasActiveVoipNotification(): Boolean =
        !isVoipCallRinging && activeVoipInfo != null

    fun isVoipCallActive(): Boolean {
        // Android's communication mode means the call has entered its active audio phase,
        // even if the notification listener has not yet replaced the incoming-call notification.
        if (isVoipAudioModeActive()) return true
        // Before answer, notification metadata alone must not start the AACP mic stream.
        return hasActiveVoipNotification()
    }

    private fun handleVoipCallEnded() {
        voipGestureActivationJob?.cancel()
        voipGestureActivationJob = null
        val wasRinging = isVoipCallRinging
        isVoipCallRinging = false

        if (!wasRinging &&
            (isVoipAudioModeActive() || virtualMic.hasActiveRecordingDemand())
        ) {
            // Some VoIP apps remove or replace their call notification while the call continues.
            // Keep AACP/HFP state until Android leaves communication mode and the hooked capture
            // session also ends; otherwise the manager reconnects A2DP mid-call.
            if (pendingVoipEndJob?.isActive != true) {
                Log.i(TAG, "VoIP notification ended while call audio is active; retaining call state")
                pendingVoipEndJob = serviceCoroutineScope.launch {
                    var inactiveSince = 0L
                    while (isActive) {
                        delay(1000)
                        if (isVoipCallRinging) break

                        val callAudioActive =
                            isVoipAudioModeActive() || virtualMic.hasActiveRecordingDemand()
                        if (callAudioActive) {
                            inactiveSince = 0L
                            continue
                        }

                        val now = System.currentTimeMillis()
                        if (inactiveSince == 0L) inactiveSince = now
                        // VoIP apps can recreate AudioRecord and briefly remove their call
                        // notification while the call is still active. Require a sustained
                        // inactive period before releasing AACP/HFP routing.
                        if (now - inactiveSince >= 30_000L) break
                    }
                    if (!isVoipCallRinging &&
                        !isVoipAudioModeActive() &&
                        !virtualMic.hasActiveRecordingDemand()
                    ) {
                        activeVoipInfo = null
                        Log.i(TAG, "VoIP audio and capture stayed inactive; cleared call state")
                    }
                    pendingVoipEndJob = null
                }
            }
            return
        }

        activeVoipInfo = null
        pendingVoipEndJob?.cancel()
        pendingVoipEndJob = null
        Log.i(TAG, "VoIP call ended; cleared call state")

        if (wasRinging) {
            val connectedDevice = (_devices.value.values.firstOrNull { device ->
                device is AppleDevice && device.connectionState.value == ConnectionState.CONNECTED
            } ?: _devices.value.values.firstOrNull { it is AppleDevice }) as? AppleDevice
            connectedDevice?.stopHeadTracking()
        }
    }

    private fun retireLegacyWatchdog() {
        val prefs = getSharedPreferences("service_migrations", MODE_PRIVATE)
        if (prefs.getBoolean("watchdog_retired", false)) return
        serviceCoroutineScope.launch(Dispatchers.IO) {
            val shell = me.kavishdevar.librepods.core.privileged.PrivilegedShell
            if (!shell.hasShizukuPermission()) return@launch
            val result = shell.execShell(
                "pkill -f '^/system/bin/sh /data/local/tmp/librepods_watchdog[.]sh$' || true\n" +
                    "! pgrep -f '^/system/bin/sh /data/local/tmp/librepods_watchdog[.]sh$'",
                allowRootFallback = false
            )
            if (result.isSuccess) prefs.edit().putBoolean("watchdog_retired", true).apply()
        }
    }

    private fun handleVoipCallActive(info: LibrePodsNotificationListenerService.VoipCallInfo) {
        pendingVoipEndJob?.cancel()
        pendingVoipEndJob = null
        activeVoipInfo = info
        if (isVoipCallRinging) {
            voipGestureActivationJob?.cancel()
            val ringingPackage = info.packageName
            val connectedDevice = (_devices.value.values.firstOrNull { device ->
                device is AppleDevice && device.connectionState.value == ConnectionState.CONNECTED
            } ?: _devices.value.values.firstOrNull { it is AppleDevice }) as? AppleDevice

            // Call notifications may be reposted as "active" before Android switches the
            // communication route. Keep answer/reject gestures armed until call audio really starts.
            voipGestureActivationJob = serviceCoroutineScope.launch {
                repeat(50) {
                    if (!isVoipCallRinging || activeVoipInfo?.packageName != ringingPackage) {
                        return@launch
                    }
                    if (isVoipAudioModeActive() || virtualMic.hasActiveRecordingDemand()) {
                        isVoipCallRinging = false
                        connectedDevice?.stopHeadTracking()
                        voipGestureActivationJob = null
                        Log.i(TAG, "VoIP call audio became active - stopped incoming-call head gestures")
                        return@launch
                    }
                    delay(200)
                }
                voipGestureActivationJob = null
                Log.w(
                    TAG,
                    "VoIP active notification arrived without active call audio; keeping incoming-call gestures armed"
                )
            }
        }
        Log.i(TAG, "VoIP call active set for ${info.packageName}")
    }

    companion object {
        private const val TAG = "LibrePodsService"

        private const val WORKOUT_CHANNEL_ID = "workout_live_high"
        private const val WORKOUT_NOTIFICATION_ID = 1002
        private const val LOW_CASE_BATTERY_CHANNEL_ID = "case_low_battery"
        private const val LOW_CASE_BATTERY_NOTIFICATION_ID = 1003
        private const val LOW_CASE_BATTERY_THRESHOLD = 20

        const val ACTION_WORKOUT_START = "me.kavishdevar.librepods.action.WORKOUT_START"
        const val ACTION_WORKOUT_PAUSE = "me.kavishdevar.librepods.action.WORKOUT_PAUSE"
        const val ACTION_WORKOUT_RESUME = "me.kavishdevar.librepods.action.WORKOUT_RESUME"
        const val ACTION_WORKOUT_END = "me.kavishdevar.librepods.action.WORKOUT_END"

        @Volatile
        var instance: LibrePodsService? = null
            private set

        fun triggerVoipCallRinging(info: LibrePodsNotificationListenerService.VoipCallInfo) {
            instance?.handleVoipCallRinging(info)
        }

        fun triggerVoipCallActive(info: LibrePodsNotificationListenerService.VoipCallInfo) {
            instance?.handleVoipCallActive(info)
        }

        fun triggerVoipCallEnded() {
            instance?.handleVoipCallEnded()
        }
    }
}

// TODO: move out of this file
private enum class EarPresence { NONE, PARTIAL, FULL }

private fun earPresenceOf(components: Set<DeviceComponentState>): EarPresence {
    if (components.isEmpty()) return EarPresence.NONE
    val inEarCount = components.count { it.status == ComponentStatus.IN_EAR }
    return when (inEarCount) {
        0 -> EarPresence.NONE
        components.size -> EarPresence.FULL
        else -> EarPresence.PARTIAL
    }
}
