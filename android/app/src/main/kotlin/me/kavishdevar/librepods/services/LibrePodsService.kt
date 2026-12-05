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
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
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
import me.kavishdevar.librepods.core.bluetooth.aacp.types.ControlCommandIdentifier
import me.kavishdevar.librepods.core.bluetooth.aacp.types.MagicKeyType
import me.kavishdevar.librepods.core.bluetooth.ble.BLEManager
import me.kavishdevar.librepods.core.data.apple.AccessoryState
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


    private val bleManager by lazy {
        BLEManager(
            context = this,
            scope = serviceCoroutineScope,

            scanMode = ScanSettings.SCAN_MODE_BALANCED,
            reportDelay = 500L,

            getDevices = { devices.value },

            irkMap = irkMap,
            encKeyMap = encKeyMap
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

    /** `true`, wenn die aktuell sichtbare Karte aus [observeUnpairedAirPods] stammt. */
    private var unpairedCardShown = false

    /** Wann die Karte zuletzt über den Unpaired-Pfad gezeigt wurde. */
    private var unpairedCardShownAt = 0L

    /**
     * Fordert das Bonding an, sobald das Advertisement den Pairing-Mode meldet.
     *
     * `mfr[2] == 0x01` heisst „noch nicht bereit“; sobald der Nutzer die Geste ausgeführt
     * hat, wechselt der Wert (gemessen: `0x07`). Die zugleich gemeldete Adresse ist die
     * öffentliche BD_ADDR – direkt verwendbar, ohne Discovery.
     */
    private fun maybeStartBond(discovery: BLEManager.UnpairedAirPods) {
        if (!autoPairingEnabled) return
        if (discovery.pairedFlag == 0x01) return
        if (bondRequestedFor == discovery.address) return

        val now = System.currentTimeMillis()
        if (now - lastBondAttemptAt < bondRetryCooldownMs) return
        bondRequestedFor = discovery.address
        lastBondAttemptAt = now
        // Karte bis zum Abschluss des Bonds unterdrücken.
        suppressCardUntil = now + bondTimeoutMs + 5_000L
        // Doppeltipp erkannt – die Anweisungskarte verschwindet sofort.
        proximityCardWindow.close()

        // Binder-Aufrufe nicht auf dem Main-Thread: createBond() und bondState können
        // blockieren und haben im Mitschnitt einen ANR ausgelöst.
        serviceCoroutineScope.launch(Dispatchers.IO) {
            val adapter = getSystemService(BluetoothManager::class.java)?.adapter ?: return@launch
            val device = runCatching { adapter.getRemoteDevice(discovery.address) }.getOrNull()
                ?: return@launch
            if (device.bondState != BluetoothDevice.BOND_NONE) return@launch

            Log.i(
                TAG,
                "Pairing-Mode erkannt (flag=0x${discovery.pairedFlag.toString(16)}) – " +
                    "createBond(${discovery.address})"
            )
            LibrePodsAccessibilityService.autoConfirmPairing = true
            val started = device.createBond()
            Log.i(TAG, "Pairing: createBond() -> $started")
            if (!started) {
                LibrePodsAccessibilityService.autoConfirmPairing = false
                return@launch
            }

            // Auf Abschluss warten.
            //
            // Das ist der eigentliche Fix: ohne diese Prüfung blieb der Stack bei einem
            // abgebrochenen Bond in BT_BOND_STATE_BONDING hängen. Danach lehnt
            // `reject_bond_request_during_bonding` jede weitere Kopplung ab – auch die
            // normale über die Android-Einstellungen.
            val deadline = System.currentTimeMillis() + bondTimeoutMs
            while (System.currentTimeMillis() < deadline) {
                delay(500)
                if (device.bondState == BluetoothDevice.BOND_BONDED) {
                    Log.i(TAG, "Pairing: erfolgreich gekoppelt (${discovery.address})")
                    LibrePodsAccessibilityService.autoConfirmPairing = false
                    suppressCardUntil = 0L
                    pairingFlowStartedAt = 0L
                    proximityCardWindow.close()
                    return@launch
                }
            }

            Log.w(TAG, "Pairing: Timeout – Bond wird abgebrochen, damit der Stack frei wird")
            LibrePodsAccessibilityService.autoConfirmPairing = false
            runCatching {
                val method = BluetoothDevice::class.java.getMethod("cancelBondProcess")
                method.isAccessible = true
                method.invoke(device)
            }.onFailure {
                Log.w(TAG, "Pairing: cancelBondProcess nicht möglich (${it.javaClass.simpleName})")
            }
            // Neuen Versuch erst nach der Abklingzeit zulassen.
            bondRequestedFor = null
            suppressCardUntil = 0L
            pairingFlowStartedAt = 0L
        }
    }

    /**
     * Zeigt die Proximity-Karte auch für **ungekoppelte** AirPods.
     *
     * Der bekannte Pfad in [observeConnectionState] setzt zwingend ein [AppleDevice] voraus –
     * also eine bestehende Classic-Kopplung. Beim ersten Pairing existiert die noch nicht,
     * deshalb wurde bisher nie eine Karte angezeigt. Dieser Collector wertet stattdessen
     * [BLEManager.unpairedAirPods] aus.
     */
    private fun observeUnpairedAirPods() {
        serviceCoroutineScope.launch {
            // Zeitpunkte der letzten Zustandswechsel der AACP-Verbindung.
            var aacpConnectedSince = 0L
            var aacpDisconnectedSince = System.currentTimeMillis()

            bleManager.unpairedAirPods.collect { discovery ->
                if (discovery == null) {
                    // Case geschlossen bzw. ausser Reichweite – Karte nur dann schliessen,
                    // wenn sie von diesem Pfad stammt (sonst wuerde eine Karte fuer ein
                    // gekoppeltes Geraet mitgerissen).
                    //
                    // Waehrend einer laufenden Pairing-Suche NICHT schliessen: die
                    // Classic-Discovery stoppt auf vielen Controllern den LE-Scan, dadurch
                    // bleiben die Advertisements aus und die Karte wuerde im Sekundentakt
                    // zu- und aufgehen.
                    if (unpairedCardShown && pairingDiscoveryReceiver == null) {
                        unpairedCardShown = false
                        Log.i(TAG, "Ungekoppelte AirPods nicht mehr sichtbar – Karte schliessen")
                        proximityCardWindow.close()
                    }
                    bondRequestedFor = null
                    pairingFlowStartedAt = 0L
                    return@collect
                }

                // ── AACP-Sperre ────────────────────────────────────────────────
                //
                // Besteht die Classic-Verbindung länger als 3 s, gilt das Gerät als
                // eingerichtet – dann darf keine Pairing-Karte mehr erscheinen. Erst wenn
                // die Verbindung 3 s lang weg ist, ist sie wieder erlaubt.
                val nowMs = System.currentTimeMillis()
                val aacpActive = devices.value.values.any {
                    it is AppleDevice && it.connectionState.value == ConnectionState.CONNECTED
                }
                if (aacpActive) {
                    if (aacpConnectedSince == 0L) {
                        aacpConnectedSince = nowMs
                        aacpDisconnectedSince = 0L
                    }
                } else {
                    if (aacpDisconnectedSince == 0L) {
                        aacpDisconnectedSince = nowMs
                        aacpConnectedSince = 0L
                    }
                }

                if (aacpActive && aacpConnectedSince > 0L &&
                    nowMs - aacpConnectedSince >= aacpSettledMs
                ) {
                    return@collect
                }
                if (!aacpActive && aacpDisconnectedSince > 0L &&
                    nowMs - aacpDisconnectedSince < aacpSettledMs
                ) {
                    return@collect
                }
                // Haengt die Karte seit ueber einer Minute, blockiert der isVisible-Guard
                // jede weitere Anzeige. Deshalb hart schliessen.
                if (proximityCardWindow.isVisible && unpairedCardShown &&
                    System.currentTimeMillis() - unpairedCardShownAt > 60_000L
                ) {
                    Log.i(TAG, "Proximity-Karte haengt seit >60 s - schliessen")
                    unpairedCardShown = false
                    proximityCardWindow.close()
                    return@collect
                }
                // Bond-Anforderung auch dann prüfen, wenn die Karte schon sichtbar ist –
                // sonst würde der Wechsel auf flag=0x07 nach dem Doppeltipp nie gesehen.
                maybeStartBond(discovery)

                // Während der Dialog-Bestätigung keine Karte zeigen – sie würde den
                // System-Dialog verdecken, den der Accessibility-Service gerade bedienen soll.
                if (LibrePodsAccessibilityService.autoConfirmPairing) return@collect
                if (System.currentTimeMillis() < suppressCardUntil) return@collect

                // Laufender Pairing-Ablauf: Karte nicht erneut anzeigen. Sie wurde bereits
                // mit der Anweisung gezeigt und würde sonst den System-Dialog verdecken.
                if (pairingFlowStartedAt > 0L) {
                    if (System.currentTimeMillis() - pairingFlowStartedAt < pairingFlowMaxMs) {
                        return@collect
                    }
                    pairingFlowStartedAt = 0L
                }

                // Ein bereits bekanntes Gerät hat Vorrang.
                if (proximityCardWindow.isVisible) return@collect

                val model = AirPodsModel.fromProximityModelId(discovery.modelId)
                val spec = AirPodsSpecs.getSpec(model)
                Log.i(
                    TAG,
                    "Ungekoppelte AirPods erkannt: modelId=0x${discovery.modelId.toString(16)} " +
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
                    // Explizit zurücksetzen: `show()` behält sonst die zuletzt gesetzte
                    // Anweisung und die Karte würde direkt im „Double tap“-Zustand starten.
                    instructionText = null
                )
            }
        }
    }

    /**
     * Ersetzt den „Connect“-Button durch die modellabhängige Anweisung.
     *
     * Ab AirPods Pro 3 / AirPods 4 (ANC) / AirPods 5 genügt ein doppeltes Tippen auf das
     * Case; ältere Modelle verlangen, die Taste an der Rückseite zu halten, bis die LED
     * weiß blinkt.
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
        Log.i(TAG, "Pairing-Anweisung für $model: $instruction")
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

        // Kein startPairingSearch() mehr: die Classic-Inquiry hält den LE-Scan an, und die
        // BD_ADDR liefert bereits das Advertisement im Pairing-Mode (flag != 0x01).
    }

    /**
     * Automatisches Koppeln, sobald das Advertisement den Pairing-Mode meldet.
     *
     * Messung am Gerät: nach dem Doppeltipp wechselt `mfr[2]` von `0x01` auf `0x07`, und die
     * AirPods advertisen dabei mit ihrer **öffentlichen** BD_ADDR (`30:0E:43:4E:6A:48`).
     * Damit ist weder eine Classic-Inquiry noch eine Adressauflösung nötig.
     */
    private val autoPairingEnabled = true

    /** Adresse, für die bereits ein Bond angefordert wurde (verhindert Wiederholungen). */
    private var bondRequestedFor: String? = null

    /** Zeitpunkt des letzten Bond-Versuchs – verhindert Hämmern auf dem Stack. */
    private var lastBondAttemptAt = 0L

    /**
     * Bis zu diesem Zeitpunkt keine Proximity-Karte zeigen.
     *
     * Nötig, weil `LibrePodsAccessibilityService.autoConfirmPairing` nach dem Klick sofort
     * auf `false` geht – danach würde die nächste Advertisement die Karte wieder über den
     * System-Dialog legen. Erst wenn der Bond durch ist oder der Timeout greift, darf die
     * Karte zurückkommen.
     */
    private var suppressCardUntil = 0L

    /**
     * Beginn des Pairing-Ablaufs (Tippen auf „Connect“), `0` = kein Ablauf aktiv.
     *
     * Solange gesetzt, wird die Karte **nicht** erneut angezeigt – auch nicht, wenn ein
     * anderer Pfad (bekanntes Gerät, neue Advertisement) sie zeigen will. Der Ablauf endet
     * mit erfolgreicher Kopplung oder nach [PAIRING_FLOW_MAX_MS].
     */
    private var pairingFlowStartedAt = 0L

    /** Nach dieser Zeit gilt der Pairing-Ablauf als abgebrochen. */
    private val pairingFlowMaxMs = 60_000L

    /**
     * Karenzzeit für die AACP-Verbindung.
     *
     * Besteht sie länger als dieser Wert, gilt das Gerät als eingerichtet und die
     * Pairing-Karte erscheint nicht mehr. Nach einem Abbruch gilt dieselbe Karenz in die
     * andere Richtung, damit ein kurzer Aussetzer die Karte nicht sofort wieder auslöst.
     */
    private val aacpSettledMs = 3_000L

    /** Wie lange auf `BOND_BONDED` gewartet wird, bevor abgebrochen wird. */
    private val bondTimeoutMs = 30_000L

    /** Mindestabstand zwischen zwei Bond-Versuchen. */
    private val bondRetryCooldownMs = 60_000L

    // ────────────────────────── Pairing ──────────────────────────

    private var pairingDiscoveryReceiver: BroadcastReceiver? = null
    private var pairingSearchTimeout: Job? = null

    /**
     * Startet die Classic-Discovery, um die **BD_ADDR** der AirPods zu finden.
     *
     * Über BLE sehen wir nur eine RPA, die sich nicht verbinden lässt. Im Pairing-Mode
     * melden sich die AirPods zusätzlich über Classic mit Klarnamen – daraus beziehen wir
     * die Adresse für [BluetoothDevice.createBond].
     *
     * Der System-Dialog wird nicht unterdrückt, sondern vom Accessibility-Service
     * bestätigt ([LibrePodsAccessibilityService.autoConfirmPairing]).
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

                Log.i(TAG, "Pairing: Kandidat '$name' (${device.address})")
                stopPairingSearch()
                LibrePodsAccessibilityService.autoConfirmPairing = true
                val started = device.createBond()
                Log.i(TAG, "Pairing: createBond() -> $started")
                if (started) {
                    // Der System-Dialog uebernimmt ab hier; die Karte hat ihren Zweck erfuellt.
                    unpairedCardShown = false
                    proximityCardWindow.close()
                    serviceCoroutineScope.launch {
                        delay(20.seconds)
                        if (LibrePodsAccessibilityService.autoConfirmPairing) {
                            Log.i(TAG, "Pairing: kein Dialog erschienen – Auto-Bestaetigung aus")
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
            Log.w(TAG, "Pairing: startDiscovery fehlgeschlagen", e)
            false
        }
        Log.i(TAG, "Pairing: Discovery gestartet -> $started")

        pairingSearchTimeout = serviceCoroutineScope.launch {
            delay(30.seconds)
            if (pairingDiscoveryReceiver != null) {
                Log.i(TAG, "Pairing: Discovery-Timeout – keine AirPods gefunden")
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

    /** AirPods und Beats melden sich im Pairing-Mode mit diesen Namen. */
    private fun looksLikeAppleHeadphones(name: String): Boolean {
        val n = name.lowercase()
        return n.contains("airpods") || n.contains("beats") || n.contains("powerbeats")
    }

    @Suppress("unused")
    private fun observeCameraState() {
        CoroutineScope(Dispatchers.IO).launch {
            LibrePodsAccessibilityService.isCameraOpen.collect { isCamera ->
                if (isCamera) {
                    Log.d(TAG, "Camera is open")
                } else {
                    Log.d(TAG, "Camera is closed")
                }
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
                val connectedDevice = (_devices.value.values.firstOrNull { device ->
                    device is AppleDevice && device.connectionState.value == ConnectionState.CONNECTED
                } ?: _devices.value.values.firstOrNull { it is AppleDevice }) as? AppleDevice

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
                    Log.w(TAG, "Incoming call ringing, but no AppleDevice found in _devices!")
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

    private fun attemptConnect(trigger: String) {
        val candidates = bleManager.getCandidateDevicesForProxConnect()
        if (candidates.isEmpty()) {
            Log.d(TAG, "No valid BLE candidates found for $trigger takeover")
            return
        }

        for ((device, accessoryState) in candidates) {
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
        instance = this

        observeAppSettings()

        registerBluetoothReceivers()

        loadDevices()

        spatialHeadTracking.start()

        bleManager.start()

        observeUnpairedAirPods()

        startAccessibilityWatchdog()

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
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent != null) {
            when (intent.action) {
                LibrePodsIntents.ACTION_CONNECT -> {
                    val macAddress = intent.getStringExtra(LibrePodsIntents.Extras.MAC_ADDRESS)?.let { MacAddress(it) }
                    val device = devices.value[macAddress]
                    device?.connect()
                }
                LibrePodsIntents.ACTION_SET_ANC_MODE -> {
                    val appWidgetId = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, -1)
                    val macAddress = intent.getStringExtra(LibrePodsIntents.Extras.MAC_ADDRESS)?.let { MacAddress(it) }

                    val ancMode = intent.getIntExtra(LibrePodsIntents.Extras.ANC_MODE, -1)
                    val device =
                        widgetConfigRepository.widgetConfigs.value.find { it.appWidgetId == appWidgetId }
                            ?.let { config ->
                                devices.value[config.macAddress]
                            } ?: devices.value[macAddress]
                        ?: devices.value.values.firstOrNull { it.connectionState.value == ConnectionState.CONNECTED }

                    if (device != null && ancMode != -1) {
                        Log.i(
                            TAG,
                            "Setting ANC mode to $ancMode for device ${device.macAddress.toRedactedString()}"
                        )
                        when (device) {
                            is AppleDevice -> device.setControlCommand(
                                ControlCommandIdentifier.LISTENING_MODE,
                                ancMode
                            )
                        }
                    } else {
                        Log.w(TAG, "No connected Apple device found or invalid ANC mode: $ancMode")
                    }
                }
            }
        }

        return super.onStartCommand(intent, flags, startId)
    }

    override fun onDestroy() {
        virtualMic.shutdown()
        spatialHeadTracking.stop()
        unregisterBluetoothReceivers()
        bleManager.stop()
        serviceCoroutineScope.cancel("Service stopped")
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
        PrivilegedServiceHolder.setConnectionPolicy(this, device.macAddress.value, android.bluetooth.BluetoothProfile.HEADSET, 100)

        when (device) {
            is AppleDevice -> CoroutineScope(Dispatchers.IO).launch {
                Log.i(TAG, "Loading device ${device.macAddress.toRedactedString()} from db")

                appleRepository.load(device.macAddress)?.let { entity ->
                    val cache = entity.cache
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

                    if (device.settings.value.hrmAlertEnabled) {
                        device.startHr()
                    }
                }
            }
        }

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
        val device = devices.value[mac]?: return
        device.disconnect()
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
            // Bewusst **nicht** auf dem Main-Thread ausführen.
            //
            // onDeviceConnected() ruft Shizuku-Binder (setConnectionPolicy), die Datenbank
            // und device.connect(). Im Mitschnitt brauchte dieser Receiver dadurch bis zu
            // 36 s – das blockiert den Main-Thread und lässt die Proximity-Karte einfrieren
            // („dynamic_receiver cost time = 22064“ + dumpMsgWhenAnr).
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
            }
        }
    }

    fun registerBluetoothReceivers() {
        val intentFilter = IntentFilter().apply {
            addAction("android.bluetooth.device.action.ACL_CONNECTED")
            addAction("android.bluetooth.device.action.ACL_DISCONNECTED")
            addAction("android.bluetooth.device.action.UUID")
        }

        registerReceiver(bluetoothReceiver, intentFilter, RECEIVER_EXPORTED)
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
            is AppleDevice -> CoroutineScope(Dispatchers.IO).launch {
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
                observeAppleSettings(device)
                observeAppleMetadata(device)
                observeAppleMicrophoneFrames(device)
                virtualMic.attach(device)
            }
        }

        if (device != null) observeConnectionState(device)

        return device
    }

    fun observeConnectionState(device: Device<*, *, *>) {
        serviceCoroutineScope.launch {
            var previousConnectionState = ConnectionState.DISCONNECTED
            device.connectionState.collect { state ->
                if (proximityCardWindow.isVisible) proximityCardWindow.updateConnectionState(state == ConnectionState.CONNECTED)

                if (previousConnectionState == ConnectionState.DISCONNECTED && state == ConnectionState.AVAILABLE) {
                    when (device) {
                        is AppleDevice -> {
                            val settings = device.settings.value
                            val state = device.state.value
                            if (settings.alwaysConnectWhenAccessoryDisconnected && System.currentTimeMillis() - state.lastDisconnected > 5_000) {
                                Log.i(TAG, "device ${device.macAddress.toRedactedString()} is nearby, connecting")
                                device.connect()
                            }
                        }
                    }
                }

                previousConnectionState = state
            }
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

    fun observeAppleState(device: AppleDevice) {
        serviceCoroutineScope.launch {
            var previousState = device.state.value

            device.state.collect { state ->
                val deviceSettings = device.settings.value

                if (state.aacpPackets != previousState.aacpPackets) {
                    if (!appDataRepository.state.value.hasConnectedToAACP) {
                        appDataRepository.updateState { it.copy(hasConnectedToAACP = true) }
                    }
                    if (appDataRepository.state.value.firstSuccessfulConnectionTime == null) {
                        appDataRepository.updateState { it.copy(firstSuccessfulConnectionTime = System.currentTimeMillis()) }
                    }
                }

                when {
                    state.state != previousState.state -> {
                        if (state.state == AccessoryState.Disconnected) {
                            if (deviceSettings.alwaysConnectWhenAccessoryDisconnected && System.currentTimeMillis() - state.lastDisconnected > 5_000) {
                                Log.d(TAG, "device ${device.macAddress.toRedactedString()} is now disconnected, connecting")
                            }
                        }

                        if (MediaController.getMusicActive()) {
                            attemptConnect("media")
                        }
                    }

                    state.caseLidOpen != previousState.caseLidOpen -> {
                        if (state.caseLidOpen) {
                            if (appDataRepository.settings.value.proximityCardSettings.requireBothBudsInCase) {
                                val leftInCase = state.componentState.find { it.component == DeviceComponent.LEFT }?.status == ComponentStatus.IN_CASE ||
                                    state.battery.find { it.component == BatteryComponent.LEFT }?.status == BatteryStatus.CHARGING ||
                                    state.battery.find { it.component == BatteryComponent.LEFT }?.status == BatteryStatus.OPTIMIZED_CHARGING

                                val rightInCase = state.componentState.find { it.component == DeviceComponent.RIGHT }?.status == ComponentStatus.IN_CASE ||
                                    state.battery.find { it.component == BatteryComponent.RIGHT }?.status == BatteryStatus.CHARGING ||
                                    state.battery.find { it.component == BatteryComponent.RIGHT }?.status == BatteryStatus.OPTIMIZED_CHARGING

                                if (state.componentState.all { it.status == ComponentStatus.IN_CASE } || (leftInCase && rightInCase)) {
                                    proximityCardWindow.show(
                                        name = device.metadata.value.name,
                                        batteries = state.battery,
                                        spec = AirPodsSpecs.getSpec(device.metadata.value.model),
                                        onConnect = {
                                            device.connect()
                                        },
                                        airPodsConnected = device.connectionState.value == ConnectionState.CONNECTED
                                    )
                                } else proximityCardWindow.close()
                            } else {
                                proximityCardWindow.show(
                                    name = device.metadata.value.name,
                                    batteries = state.battery,
                                    spec = AirPodsSpecs.getSpec(device.metadata.value.model),
                                    onConnect = {
                                        device.connect()
                                    },
                                    airPodsConnected = device.connectionState.value == ConnectionState.CONNECTED
                                )
                            }
                        } else proximityCardWindow.close()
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

                        if (proximityCardWindow.isVisible) proximityCardWindow.updateBatteries(state.battery)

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

                    state.componentState != previousState.componentState -> {
                        Log.i(
                            TAG,
                            "component state changed for device ${device.macAddress.toRedactedString()}"
                        )
                        Log.d(TAG, "component state: ${state.componentState}")

                        val earDetectionCtrlCmdValue =
                            state.controlStates[ControlCommandIdentifier.EAR_DETECTION_CONFIG]
                                ?: byteArrayOf(0x01.toByte())
                        Log.d(
                            TAG,
                            "ear detection control command value: ${earDetectionCtrlCmdValue.toHexString()}"
                        )
                        val earDetectionEnabled = earDetectionCtrlCmdValue[0] == 0x01.toByte() || deviceSettings.earDetectionEnabled // temporary, cache broken (?)
                        Log.d(TAG, "ear detection enabled: $earDetectionEnabled")
                        if (earDetectionEnabled) {
                            processComponentStateChange(
                                device = device,
                                previousComponentState = previousState.componentState,
                                newComponentState = state.componentState,
                                disconnectWhenNotWearing = deviceSettings.disconnectWhenNotWearing
                            )
                        }

                        Log.d(TAG, "updating notification")
                        updateDeviceNotification(device = device)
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

                        Log.d(TAG, "updating notification")
                        updateDeviceNotification(device = device)
                    }

                    state.conversationAwarenessState != previousState.conversationAwarenessState -> {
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
                    }

                    state.currentHeartRate?.timestamp != previousState.currentHeartRate?.timestamp -> {
                        state.currentHeartRate?.let { heartRateSample ->
                            Log.i(
                                TAG,
                                "current heart rate changed from device ${device.macAddress.toRedactedString()}"
                            )
                            Log.d(
                                TAG,
                                "current heart rate: ${heartRateSample.bpm} bpm, timestamp: ${heartRateSample.timestamp.toJavaInstant()}. processing."
                            )

                            processHeartRateSample(
                                heartRateSample = heartRateSample,
                                interval = state.heartRateInterval,
                                alertThreshold = deviceSettings.hrmAlertThreshold
                            )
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

    fun observeAppleSettings(device: AppleDevice) {
        serviceCoroutineScope.launch {
            var previousSettings = device.settings.value

            device.settings.collect { settings ->
                if (settings != previousSettings) {
                    Log.i(TAG, "settings changed for device ${device.macAddress.toRedactedString()}")
                    Log.d(TAG, "settings: $settings")

                    appleRepository.saveSettings(device.macAddress, settings)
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

                if (state.componentState.isEmpty()) {
                    Log.w(TAG, "No component state available, can't show island")
                    return
                }

                if (settings.showIslandPopup) {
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

        val notificationManager = getSystemService(NotificationManager::class.java)
        notificationManager.createNotificationChannel(disconnectedNotificationChannel)
        notificationManager.createNotificationChannel(hrmAlertChannel)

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

    fun updateWidgets() {
        // TODO: Room
        val widgetMobileBatteryEnabled = getSharedPreferences(
            "settings",
            MODE_PRIVATE
        ).getBoolean("show_phone_battery_in_widget", false)

        val appWidgetManager = AppWidgetManager.getInstance(this)
        val componentName = ComponentName(this, BatteryWidget::class.java)
        val widgetIds = appWidgetManager.getAppWidgetIds(componentName)

        val remoteViews = RemoteViews(packageName, R.layout.battery_widget).also { it ->
            val openActivityIntent = PendingIntent.getActivity(
                this,
                0,
                Intent(this, MainActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            it.setOnClickPendingIntent(R.id.battery_widget, openActivityIntent)

            // TODO: device-specific widgets
            val device =
                devices.value.values.firstOrNull { it is AppleDevice && it.state.value.battery.any { it.level > 0 } } as? AppleDevice

            Log.d(TAG, "picked device: ${device?.macAddress?.toRedactedString()} for widget update")

            val leftBattery =
                device?.state?.value?.battery?.find { it.component == BatteryComponent.LEFT }
            val rightBattery =
                device?.state?.value?.battery?.find { it.component == BatteryComponent.RIGHT }
            val caseBattery =
                device?.state?.value?.battery?.find { it.component == BatteryComponent.CASE }

            it.setTextViewText(R.id.left_battery_widget, leftBattery?.let {
                "${it.level}%"
            } ?: "")
            it.setProgressBar(
                R.id.left_battery_progress, 100, leftBattery?.level ?: 0, false
            )
            it.setViewVisibility(
                R.id.left_charging_icon,
                if (leftBattery?.status == BatteryStatus.CHARGING || leftBattery?.status == BatteryStatus.OPTIMIZED_CHARGING) View.VISIBLE else View.GONE
            )

            it.setTextViewText(R.id.right_battery_widget, rightBattery?.let {
                "${it.level}%"
            } ?: "")
            it.setProgressBar(
                R.id.right_battery_progress, 100, rightBattery?.level ?: 0, false
            )
            it.setViewVisibility(
                R.id.right_charging_icon,
                if (rightBattery?.status == BatteryStatus.CHARGING || rightBattery?.status == BatteryStatus.OPTIMIZED_CHARGING) View.VISIBLE else View.GONE
            )

            it.setTextViewText(R.id.case_battery_widget, caseBattery?.let {
                "${it.level}%"
            } ?: "")
            it.setProgressBar(
                R.id.case_battery_progress, 100, caseBattery?.level ?: 0, false
            )
            it.setViewVisibility(
                R.id.case_charging_icon,
                if (caseBattery?.status == BatteryStatus.CHARGING || caseBattery?.status == BatteryStatus.OPTIMIZED_CHARGING) View.VISIBLE else View.GONE
            )

            it.setViewVisibility(
                R.id.phone_battery_widget_container,
                if (widgetMobileBatteryEnabled) View.VISIBLE else View.GONE
            )
            if (widgetMobileBatteryEnabled) {
                val batteryManager = getSystemService(BatteryManager::class.java)
                val batteryLevel =
                    batteryManager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
                val charging =
                    batteryManager.getIntProperty(BatteryManager.BATTERY_PROPERTY_STATUS) == BatteryManager.BATTERY_STATUS_CHARGING
                it.setTextViewText(
                    R.id.phone_battery_widget, "$batteryLevel%"
                )
                it.setViewVisibility(
                    R.id.phone_charging_icon, if (charging) View.VISIBLE else View.GONE
                )
                it.setProgressBar(
                    R.id.phone_battery_progress, 100, batteryLevel, false
                )
            }
        }
        appWidgetManager.updateAppWidget(widgetIds, remoteViews)
    }

    private fun processComponentStateChange(
        device: Device<*, *, *>,
        previousComponentState: Set<DeviceComponentState>,
        newComponentState: Set<DeviceComponentState>,
        disconnectWhenNotWearing: Boolean
    ) {
        val old = earPresenceOf(previousComponentState)
        val new = earPresenceOf(newComponentState)
        if (old == new) return

        Log.d(TAG, "earPresence: $old -> $new")

        // new != NONE because old!=new
        if (old == EarPresence.NONE) {
            showIsland(
                device = device,
                type = IslandType.CONNECTED
            )
            Log.i(TAG, "User put in at least one component, showing island.")
        }

        if (new == EarPresence.NONE && appDataRepository.settings.value.islandSettings.keepCompactVisible) {
            islandWindow.close()
        }

        var justEnabledA2dp = false

        when {
            old == EarPresence.NONE -> {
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
                if (disconnectWhenNotWearing) {
                    Log.d(
                        TAG,
                        "Disconnecting audio for device ${device.macAddress.toRedactedString()} because user took out all components and disconnectWhenNotWearing is true"
                    )
                    device.disableAudio()
                    device.disconnectAudio()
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

    private fun processHeartRateSample(heartRateSample: HeartRateSample, interval: Duration, alertThreshold: Int) {
        CoroutineScope(Dispatchers.IO).launch {
            Log.d(TAG, "inserting to local db")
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

        val connectedDevice = (_devices.value.values.firstOrNull { device ->
            device is AppleDevice && device.connectionState.value == ConnectionState.CONNECTED
        } ?: _devices.value.values.firstOrNull { it is AppleDevice }) as? AppleDevice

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

        if (ShizukuHeadTracker.isRootAvailable()) {
            try {
                val intentMethod = PendingIntent::class.java.getDeclaredMethod("getIntent")
                val intent = intentMethod.invoke(pendingIntent) as? Intent
                if (intent != null) {
                    val action = intent.action ?: ""
                    val component = intent.component?.flattenToString() ?: ""
                    val isBroadcast = pendingIntent.isBroadcast
                    val isService = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) pendingIntent.isForegroundService else false

                    Log.i(TAG, "Root fallback for VoIP intent: action=$action, component=$component, isBroadcast=$isBroadcast, isService=$isService")

                    if (component.isNotEmpty()) {
                        if (isBroadcast) {
                            Runtime.getRuntime().exec(arrayOf("su", "-c", "am broadcast -a \"$action\" -n \"$component\"")).waitFor()
                        } else if (isService) {
                            Runtime.getRuntime().exec(arrayOf("su", "-c", "am start-foreground-service -a \"$action\" -n \"$component\"")).waitFor()
                        } else {
                            Runtime.getRuntime().exec(arrayOf("su", "-c", "am start -W --display 0 -a \"$action\" -n \"$component\" --flag 0x10000000")).waitFor()
                            Runtime.getRuntime().exec(arrayOf("su", "-c", "am start -a \"$action\" -n \"$component\"")).waitFor()
                        }
                    } else if (action.isNotEmpty()) {
                        Runtime.getRuntime().exec(arrayOf("su", "-c", "am start -a \"$action\"")).waitFor()
                    }
                }
            } catch (t: Throwable) {
                Log.e(TAG, "Failed Root fallback for VoIP PendingIntent", t)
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
            val cmd = "input keyevent $keyCode"
            val p = Runtime.getRuntime().exec(arrayOf("su", "-c", cmd))
            p.waitFor()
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

    private fun isAccessibilityServiceEnabled(): Boolean {
        try {
            val am = getSystemService(AccessibilityManager::class.java) ?: return false
            val enabledServices = am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
            for (enabledService in enabledServices) {
                val serviceInfo = enabledService.resolveInfo?.serviceInfo ?: continue
                if (serviceInfo.packageName == packageName && serviceInfo.name == LibrePodsAccessibilityService::class.java.name) {
                    return true
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error checking accessibility service status", e)
        }
        return false
    }

    private fun isAccessibilityServiceConfigured(): Boolean {
        val component = ComponentName(this, LibrePodsAccessibilityService::class.java)
        val configured = Settings.Secure.getString(
            contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        return configured.split(':').any { entry ->
            ComponentName.unflattenFromString(entry) == component
        }
    }

    /**
     * Removes only LibrePods from the enabled list. The separate root watchdog notices the
     * missing component and re-adds it, which forces Android to bind a fresh service instance.
     */
    private fun disableAccessibilityForRestart(): Boolean {
        return try {
            val component = ComponentName(this, LibrePodsAccessibilityService::class.java)
            val configured = Settings.Secure.getString(
                contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: return false
            val entries = configured.split(':').filter(String::isNotBlank)
            val remaining = entries.filterNot {
                ComponentName.unflattenFromString(it) == component
            }
            if (remaining.size == entries.size) return false

            val updated = remaining.joinToString(":")
            val written = Settings.Secure.putString(
                contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                updated
            )
            if (written) {
                Log.w(TAG, "Accessibility service is enabled in settings but not bound; disabled it to trigger watchdog restart")
            }
            written
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to disable stuck AccessibilityService for restart", t)
            false
        }
    }

    private fun enableAccessibilityDirectly(): Boolean {
        return try {
            val cr = contentResolver
            val serviceComponent = "me.kavishdevar.librepods/me.kavishdevar.librepods.services.LibrePodsAccessibilityService"
            val cur = Settings.Secure.getString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: ""
            val cleanCur = if (cur == "null") "" else cur
            val newServices = if (cleanCur.isEmpty()) {
                serviceComponent
            } else if (!cleanCur.contains(serviceComponent)) {
                "$serviceComponent:$cleanCur"
            } else {
                cleanCur
            }

            Settings.Secure.putInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
            Settings.Secure.putString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, newServices)
            try {
                Settings.System.putInt(cr, "oplus_accessibility_enabled", 1)
            } catch (_: Throwable) {}
            Log.i(TAG, "Directly re-enabled LibrePodsAccessibilityService via WRITE_SECURE_SETTINGS ($newServices)")
            true
        } catch (t: Throwable) {
            Log.w(TAG, "Could not directly re-enable accessibility service via ContentResolver", t)
            false
        }
    }

    private fun startAccessibilityWatchdog() {
        serviceCoroutineScope.launch(Dispatchers.IO) {
            ShizukuHeadTracker.grantWriteSecureSettingsViaShizuku(this@LibrePodsService)

            val serviceComponent = "me.kavishdevar.librepods/me.kavishdevar.librepods.services.LibrePodsAccessibilityService"
            val fgsComponent = "me.kavishdevar.librepods/.services.LibrePodsService"

            if (ShizukuHeadTracker.isRootAvailable()) {
                try {
                    val script = "cat << 'EOF' > /data/local/tmp/librepods_watchdog.sh\n#!/system/bin/sh\nSERVICE=\"$serviceComponent\"\nFGS=\"$fgsComponent\"\nwhile true; do\n  if ! pidof me.kavishdevar.librepods >/dev/null 2>&1; then\n    am start-foreground-service -n \"\$FGS\" >/dev/null 2>&1\n  fi\n  CUR=\$(settings get secure enabled_accessibility_services)\n  if [ \"\$CUR\" = \"null\" ] || [ -z \"\$CUR\" ]; then\n    settings put secure enabled_accessibility_services \"\$SERVICE\"\n    settings put secure accessibility_enabled 1\n    settings put system oplus_accessibility_enabled 1\n  elif ! echo \"\$CUR\" | grep -q \"\$SERVICE\"; then\n    settings put secure enabled_accessibility_services \"\$SERVICE:\$CUR\"\n    settings put secure accessibility_enabled 1\n    settings put system oplus_accessibility_enabled 1\n  fi\n  sleep 3\ndone\nEOF\nchmod 755 /data/local/tmp/librepods_watchdog.sh\npkill -f librepods_watchdog.sh\nnohup /data/local/tmp/librepods_watchdog.sh >/dev/null 2>&1 &\n"

                    val p = Runtime.getRuntime().exec(arrayOf("su", "-c", script))
                    p.waitFor()
                    Log.i(TAG, "Successfully deployed and launched unkillable Root Watchdog script in /data/local/tmp/librepods_watchdog.sh")
                } catch (t: Throwable) {
                    Log.e(TAG, "Failed to launch Root Watchdog Daemon script", t)
                }
            }

            var accessibilityRecoveryGraceUntil = 0L
            while (isActive) {
                delay(3.seconds)

                val now = System.currentTimeMillis()
                val serviceConfigured = isAccessibilityServiceConfigured()
                val serviceBound = LibrePodsAccessibilityService.instance.value != null

                if (serviceConfigured && !serviceBound) {
                    if (accessibilityDisconnectedSince == 0L) {
                        accessibilityDisconnectedSince = now
                    }
                    val disconnectedFor = now - accessibilityDisconnectedSince
                    if (disconnectedFor >= 9_000L && now - lastAccessibilityRestartAt >= 60_000L) {
                        if (disableAccessibilityForRestart()) {
                            lastAccessibilityRestartAt = now
                            accessibilityRecoveryGraceUntil = now + 6_000L
                        }
                    }
                } else {
                    accessibilityDisconnectedSince = 0L
                }

                if (!isAccessibilityServiceEnabled()) {
                    if (now < accessibilityRecoveryGraceUntil) continue
                    Log.w(TAG, "Watchdog: LibrePodsAccessibilityService is disabled in system settings! Re-enabling...")
                    ShizukuHeadTracker.grantWriteSecureSettingsViaShizuku(this@LibrePodsService)

                    val enabledDirectly = enableAccessibilityDirectly()
                    if (!enabledDirectly && ShizukuHeadTracker.isRootAvailable()) {
                        try {
                            val cur = try {
                                val p = Runtime.getRuntime().exec(arrayOf("su", "-c", "settings get secure enabled_accessibility_services"))
                                p.inputStream.bufferedReader().readText().trim()
                            } catch (_: Exception) { "" }

                            val cleanCur = if (cur == "null") "" else cur
                            val newServices = if (cleanCur.isEmpty()) {
                                serviceComponent
                            } else if (!cleanCur.contains(serviceComponent)) {
                                "$serviceComponent:$cleanCur"
                            } else {
                                cleanCur
                            }

                            Runtime.getRuntime().exec(arrayOf("su", "-c", "settings put secure accessibility_enabled 1")).waitFor()
                            Runtime.getRuntime().exec(arrayOf("su", "-c", "settings put system oplus_accessibility_enabled 1")).waitFor()
                            Runtime.getRuntime().exec(arrayOf("su", "-c", "settings put secure enabled_accessibility_services \"$newServices\"")).waitFor()
                            Log.i(TAG, "Watchdog re-enabled LibrePodsAccessibilityService via Root ($newServices)")
                        } catch (t: Throwable) {
                            Log.e(TAG, "Watchdog error re-enabling accessibility service", t)
                        }
                    }
                }
            }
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
