package me.kavishdevar.librepods.core.devices

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.os.Build
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import me.kavishdevar.librepods.core.bluetooth.MacAddress
import me.kavishdevar.librepods.core.bluetooth.aacp.AACPManager
import me.kavishdevar.librepods.core.bluetooth.aacp.rtbuddy.proto.SensorServiceType
import me.kavishdevar.librepods.core.bluetooth.aacp.types.AppleEvent
import me.kavishdevar.librepods.core.bluetooth.aacp.types.ControlCommandIdentifier
import me.kavishdevar.librepods.core.bluetooth.att.ATTHandle
import me.kavishdevar.librepods.core.bluetooth.att.ATTManager
import me.kavishdevar.librepods.core.data.StemAction
import me.kavishdevar.librepods.core.data.apple.BuddyState
import me.kavishdevar.librepods.core.data.audio.MicrophoneFrame
import me.kavishdevar.librepods.core.data.audio.MicrophoneState
import me.kavishdevar.librepods.core.data.recording.Recording
import me.kavishdevar.librepods.core.data.recording.RecordingState
import me.kavishdevar.librepods.core.utils.GestureDetector
import me.kavishdevar.librepods.core.utils.HeadTracking
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private const val TAG = "AppleDevice"

internal fun normalizedListeningCycle(mask: Int, allowOff: Boolean): Int {
    val allowed = mask and (if (allowOff) 0x0F else 0x0E)
    return if (Integer.bitCount(allowed) >= 2) allowed else 0x0E
}

@SuppressLint("MissingPermission")
class AppleDevice(
    override val context: Context,
    override val bluetoothAdapter: BluetoothAdapter,
    override val bluetoothDevice: BluetoothDevice,
    currentState: ConnectionState
) : Device<AppleState, AppleSettings, AppleMetadata> {
    override val macAddress = MacAddress(bluetoothDevice.address)
    private val _state = MutableStateFlow(AppleState())
    override val state = _state.asStateFlow()

    private val _settings = MutableStateFlow(AppleSettings())
    override val settings = _settings.asStateFlow()

    private val _metadata = MutableStateFlow(AppleMetadata())
    override val metadata = _metadata.asStateFlow()

    private val _connectionState = MutableStateFlow(currentState)
    override val connectionState: StateFlow<ConnectionState> = _connectionState.asStateFlow()

    private val _events = MutableSharedFlow<AppleEvent>()
    val events = _events.asSharedFlow()

    private val _microphoneFrames = MutableSharedFlow<MicrophoneFrame>(
        extraBufferCapacity = 64
    )
    val microphoneFrames = _microphoneFrames.asSharedFlow()

    private val _connectionNumber = MutableStateFlow(0)
    override val connectionNumber = _connectionNumber.asStateFlow()

    private val lastBudSignal = MutableStateFlow(0L)
    val budSignalElapsedMs = lastBudSignal.asStateFlow()

    fun reportBudSignal(observed: Long) {
        lastBudSignal.update { maxOf(it, observed) }
    }

    private val earKey get() = "desired_ear_detection_${macAddress.value.uppercase()}"
    private val routingKey get() = "desired_smart_routing_${macAddress.value.uppercase()}"

    fun restoreAutomaticControls() {
        if (cyclePrefs.contains(earKey)) setControlCommand(ControlCommandIdentifier.EAR_DETECTION_CONFIG, cyclePrefs.getBoolean(earKey, true))
        if (cyclePrefs.contains(routingKey)) setControlCommand(ControlCommandIdentifier.SMART_ROUTING_MODE, cyclePrefs.getBoolean(routingKey, true))
    }

    @Synchronized
    fun loadInitialState(state: AppleState, settings: AppleSettings, metadata: AppleMetadata) {
        // Loud Sound Reduction und Transparency liegen auf der ATT-Ebene und tauchen im
        // `AppleCache` nicht auf. Der zuletzt vom Nutzer gesetzte Wunschzustand kommt
        // deshalb aus den Settings, sonst zeigt die App nach jedem Start „aus“.
        val restoredTransparency = runCatching {
            Base64.decode(settings.transparencyCustomization, Base64.NO_WRAP)
        }.getOrNull()?.takeIf { it.isNotEmpty() } ?: state.transparencyData

        val restoredHearingAid = runCatching {
            Base64.decode(settings.hearingAidCustomization, Base64.NO_WRAP)
        }.getOrNull()?.takeIf { it.size >= 104 } ?: state.hearingAidData

        // BLE and AACP can deliver live state while the repository is loading.
        _state.update { live ->
            live.copy(
                capabilities = live.capabilities.ifEmpty { state.capabilities },
                magicKeys = state.magicKeys + live.magicKeys,
                controlStates = state.controlStates + live.controlStates,
                loudSoundReductionEnabled = settings.loudSoundReductionEnabled,
                transparencyData = restoredTransparency,
                hearingAidData = if (live.hearingAidData.size >= 104) live.hearingAidData else restoredHearingAid
            )
        }
        _settings.value = settings.copy(
            earDetectionEnabled = cyclePrefs.getBoolean(earKey, settings.earDetectionEnabled),
            alwaysConnectWhenAccessoryDisconnected = cyclePrefs.getBoolean(routingKey, settings.alwaysConnectWhenAccessoryDisconnected)
        )
        _metadata.value = metadata
    }

    // exists because audio processing is done by Service and other parts use Device as source of truth for microphone state and I didn't want to make whole updateState public
    fun updateMicrophoneState(
        transform: (MicrophoneState) -> MicrophoneState
    ) {
        _state.update {
            it.copy(
                microphoneState = transform(it.microphoneState)
            )
        }
    }

    internal fun changeAvailability(expected: ConnectionState, next: ConnectionState) =
        _connectionState.compareAndSet(expected, next)

    internal inline fun updateState(
        transform: (AppleState) -> AppleState
    ) {
        _state.update(transform)
    }

    internal inline fun updateMetadata(
        transform: (AppleMetadata) -> AppleMetadata
    ) {
        _metadata.update(transform)
    }

    @Synchronized
    fun updateSettings(transform: (AppleSettings) -> AppleSettings) {
        val before = _settings.value
        _settings.update(transform)
        val after = _settings.value
        if (before.earDetectionEnabled != after.earDetectionEnabled ||
            before.alwaysConnectWhenAccessoryDisconnected != after.alwaysConnectWhenAccessoryDisconnected) {
            cyclePrefs.edit().apply {
                if (before.earDetectionEnabled != after.earDetectionEnabled) putBoolean(earKey, after.earDetectionEnabled)
                if (before.alwaysConnectWhenAccessoryDisconnected != after.alwaysConnectWhenAccessoryDisconnected)
                    putBoolean(routingKey, after.alwaysConnectWhenAccessoryDisconnected)
            }.apply()
        }
    }

    internal suspend fun emitEvent(event: AppleEvent) {
        _events.emit(event)
    }

    internal suspend fun emitMicrophoneFrame(frame: MicrophoneFrame) {
        _microphoneFrames.emit(frame)
    }

    val aacp = AACPManager(this)
    val att = ATTManager(this)


    // ik, probably wrong place. TODO
    private val gestureDetector by lazy {
        GestureDetector()
    }

    init {
        updateMetadata {
            it.copy(
                name = bluetoothDevice.alias ?: bluetoothDevice.name ?: "Unknown"
            )
        }

        if (currentState == ConnectionState.AVAILABLE) {
            connect()
        }
    }

    override fun connect(): Boolean = connectInternal(onlyIfAvailable = false)

    fun connectIfAvailable(): Boolean = connectInternal(onlyIfAvailable = true)

    private fun connectInternal(onlyIfAvailable: Boolean): Boolean {
        val current = _connectionState.value
        if (current == ConnectionState.CONNECTED) return true
        if (onlyIfAvailable && current != ConnectionState.AVAILABLE) return false
        if (current != ConnectionState.DISCONNECTED && current != ConnectionState.AVAILABLE) return false
        if (!_connectionState.compareAndSet(current, ConnectionState.CONNECTING)) return false

        att.resetForReconnect()
        val success = try {
            aacp.connect()
        } catch (e: Exception) {
            Log.e(TAG, "AACP connection failed", e)
            false
        }

        // Bewusst **keine** ATT-Reads mehr beim Verbinden.
        //
        // Jeder ATT-Request öffnet einen eigenen L2CAP-Kanal auf PSM 31. Auf diesem
        // Telefon lässt sich der Kanal nicht aufbauen (Fluoride: "Rcvd conn req for
        // unknown PSM: 31"); der Socket hängt bis zum Timeout im Stack und die AirPods
        // trennen daraufhin die komplette ACL-Verbindung – A2DP und HFP inklusive.
        // Die App hat danach sofort neu verbunden, was denselben Zyklus erneut
        // ausgelöst hat (Abbrüche im 11–31-Sekunden-Takt).
        //
        // Gelesen wird beim Verbinden nichts mehr (das kostete die Verbindung). Die zuletzt
        // vom Nutzer gesetzten Wünsche für Loud Sound Reduction und Transparency werden
        // nach dem Verbinden erneut geschrieben – aber **nur**, wenn der ATT-Kanal auf
        // diesem Gerät nachweislich funktioniert (`att.hasEverSucceeded`). Sonst kostet
        // jeder Versuch die Verbindung, weil die AirPods die komplette ACL trennen, sobald
        // der Kanalaufbau scheitert. Die Einstellungen selbst bleiben davon unberührt:
        // sie liegen in den Settings und werden beim nächsten erfolgreichen Kontakt
        // bzw. bei jeder Änderung durch den Nutzer übertragen.
        // Kein automatischer ATT-Write-Burst beim Verbinden: mehrfache PSM-31-Transaktionen
        // direkt nach dem Connect können bei AirPods Pro 3 ein HCI_ERR_PEER_USER (19) auslösen.
        // Die lokal gespeicherten Werte werden im UI sofort geladen und bei Nutzeränderung geschrieben.

        val failedState = if (onlyIfAvailable) ConnectionState.AVAILABLE else ConnectionState.DISCONNECTED
        if (!_connectionState.compareAndSet(
                ConnectionState.CONNECTING,
                if (success) ConnectionState.CONNECTED else failedState
            )
        ) return false
        if (success) {
            _connectionNumber.update { it + 1 }
        }

        return success
    }

    override fun disconnect() = disconnectInternal(requestPlatformDisconnect = true)

    // The classic link has already gone away. A second platform disconnect can
    // tear down a reconnect which started while the broadcast was queued.
    fun onClassicLinkLost() = disconnectInternal(requestPlatformDisconnect = false)

    @Volatile private var unexpectedLossAt = -1L

    fun reconnectDelayMs(disconnectedAt: Long) =
        if (disconnectedAt == unexpectedLossAt) 1_500L else 5_000L

    private fun disconnectInternal(requestPlatformDisconnect: Boolean) {
        val now = System.currentTimeMillis()
        unexpectedLossAt = if (!requestPlatformDisconnect && _connectionState.value == ConnectionState.CONNECTED) now else -1L
        _state.update { it.copy(lastDisconnected = now) }
        _connectionState.update {
            ConnectionState.DISCONNECTING
        }

        aacp.disconnect()
//        att.disconnect()

        if (requestPlatformDisconnect && Build.VERSION.SDK_INT >= Build.VERSION_CODES.CINNAMON_BUN) {
            try {
                bluetoothDevice.disconnect()
            } catch (e: Exception) {
                Log.e(TAG, "couldn't disconnect bluetooth device", e)
            }
        }

        _connectionState.update {
            ConnectionState.DISCONNECTED
        }
    }

    fun setControlCommand(identifier: ControlCommandIdentifier, value: ByteArray): Boolean = aacp.sendControlCommand(identifier.value, value)
    fun setControlCommand(identifier: ControlCommandIdentifier, value: Byte): Boolean = aacp.sendControlCommand(identifier.value, value)
    private val cyclePrefs by lazy { context.getSharedPreferences("coloros_ui_prefs", Context.MODE_PRIVATE) }
    private val cycleKey get() = "cycle_mask_${macAddress.value.uppercase()}"
    private val offKey get() = "requested_off_${macAddress.value.uppercase()}"

    fun allowsOff(): Boolean = cyclePrefs.getBoolean(offKey,
        state.value.controlStates[ControlCommandIdentifier.ALLOW_OFF_OPTION]?.firstOrNull()?.toInt() == 1)

    fun listeningCycle(): Int {
        val raw = state.value.controlStates[ControlCommandIdentifier.LISTENING_MODE_CONFIGS]?.firstOrNull()?.toInt() ?: 0
        return normalizedListeningCycle(cyclePrefs.getInt(cycleKey, raw), allowsOff())
    }

    fun restoreListeningCycle() {
        if (cyclePrefs.contains(offKey)) aacp.sendControlCommand(ControlCommandIdentifier.ALLOW_OFF_OPTION.value, allowsOff())
        if (cyclePrefs.contains(cycleKey)) aacp.sendControlCommand(ControlCommandIdentifier.LISTENING_MODE_CONFIGS.value, listeningCycle())
    }

    fun setControlCommand(identifier: ControlCommandIdentifier, value: Int): Boolean {
        if (identifier != ControlCommandIdentifier.LISTENING_MODE_CONFIGS) return aacp.sendControlCommand(identifier.value, value)
        val mask = value and (if (allowsOff()) 15 else 14)
        if (Integer.bitCount(mask) < 2) return false
        cyclePrefs.edit().putInt(cycleKey, mask).apply()
        return aacp.sendControlCommand(identifier.value, mask)
    }

    fun setControlCommand(identifier: ControlCommandIdentifier, value: Boolean): Boolean {
        if (identifier != ControlCommandIdentifier.ALLOW_OFF_OPTION) return aacp.sendControlCommand(identifier.value, value)
        val previous = listeningCycle()
        cyclePrefs.edit().putBoolean(offKey, value).apply()
        val sent = aacp.sendControlCommand(identifier.value, value)
        if (!value && previous and 1 != 0) {
            val remaining = previous and 14
            return setControlCommand(ControlCommandIdentifier.LISTENING_MODE_CONFIGS,
                if (Integer.bitCount(remaining) >= 2) remaining else 14) && sent
        }
        return sent
    }

    suspend fun writeATTCharacteristic(handle: ATTHandle, value: ByteArray): Boolean {
        // Wunschzustand **vor** dem ATT-Schreibvorgang übernehmen und merken.
        //
        // Der ATT-Kanal (PSM 31) lässt sich auf manchen Geräten gar nicht aufbauen. Ein
        // erfolgreicher Write darf deshalb keine Voraussetzung dafür sein, dass die
        // Einstellung erhalten bleibt: sie wird beim nächsten Verbinden erneut übertragen,
        // und die Screens initialisieren sich daraus statt auf den Gerätewert zu warten.
        when (handle) {
            ATTHandle.LOUD_SOUND_REDUCTION -> {
                val enabled = value.getOrNull(0)?.toInt() == 1
                _state.update { it.copy(loudSoundReductionEnabled = enabled) }
                updateSettings { it.copy(loudSoundReductionEnabled = enabled) }
            }

            ATTHandle.TRANSPARENCY -> {
                // Gleiches Layout wie die Geräteantwort (siehe parseTransparencySettingsResponse),
                // daher kann der Screen die Bytes direkt wieder einlesen.
                _state.update { it.copy(transparencyData = value) }
                updateSettings {
                    it.copy(transparencyCustomization = Base64.encodeToString(value, Base64.NO_WRAP))
                }
            }

            ATTHandle.HEARING_AID -> {
                val copy = value.copyOf()
                _state.update { it.copy(hearingAidData = copy) }
                if (copy.size >= 104) {
                    updateSettings {
                        it.copy(hearingAidCustomization = Base64.encodeToString(copy, Base64.NO_WRAP))
                    }
                }
            }
        }

        return att.writeCharacteristic(handle, value)
    }

    // Read once on screen open instead of polling PSM 31 every 1s: repeated short-lived
    // ATT socket opens/closes cause AirPods to terminate the ACL link (HCI_ERR_PEER_USER).
    fun observeATTCharacteristic(handle: ATTHandle): Job = CoroutineScope(Dispatchers.IO).launch {
        val value = readATTCharacteristic(handle)
        if (value != null) {
            when (handle) {
                ATTHandle.LOUD_SOUND_REDUCTION -> _state.update { it.copy(loudSoundReductionEnabled = value.getOrNull(0)?.toInt() == 1) }
                ATTHandle.TRANSPARENCY -> _state.update { it.copy(transparencyData = value.copyOf()) }
                ATTHandle.HEARING_AID -> _state.update { it.copy(hearingAidData = value.copyOf()) }
            }
        }
    }

    suspend fun readATTCharacteristic(handle: ATTHandle): ByteArray? = att.readCharacteristic(handle)

    fun requestMicrophoneStream() = aacp.requestMicrophoneStream()
    fun endMicrophoneStream() {
        aacp.endMicrophoneStream()
        reconnectA2dp()
    }

    /**
     * Microphone stream for the virtual microphone. Like [requestMicrophoneStream], but logs the
     * A2DP state afterwards so it is visible whether media playback survives the stream.
     */
    fun acquireMicrophoneStream() {
        requestMicrophoneStream()
        CoroutineScope(Dispatchers.IO).launch {
            delay(1500.milliseconds)
            logA2dpState("1.5s after mic stream start")
            delay(2500.milliseconds)
            logA2dpState("4s after mic stream start")
        }
    }

    /**
     * Counterpart of [acquireMicrophoneStream].
     *
     * Central VoIP passes reconnectMedia=false to preserve playback during route changes.
     * By default this forces a full A2DP disconnect/connect cycle via [reconnectA2dp],
     * the same thing [endMicrophoneStream] already relied on. A previous version of this
     * function used the softer [reconnectA2dpIfDown], which only reconnects if A2DP's
     * *connection state* actually dropped. In practice A2DP can stay "connected" while having
     * renegotiated down to a lower-quality codec (e.g. SBC instead of AAC) after the HFP
     * profile was touched for the call; that degraded codec only gets fixed by a real
     * disconnect/connect, not by checking the connection state. Skipping that reconnect left
     * media playback stuck at reduced quality even after the call/virtual mic session ended.
     */
    fun releaseMicrophoneStream(reconnectMedia: Boolean = true) {
        val stopSent = aacp.endMicrophoneStream(verifyStop = !reconnectMedia)
        if (!reconnectMedia) {
            Log.i("LibrePodsVoipRoute", "Post-call stereo: mic stop sent=$stopSent primary=${state.value.primaryComponent}")
            CoroutineScope(Dispatchers.IO).launch {
                delay(3_000L)
                if (connectionState.value == ConnectionState.CONNECTED) {
                    Log.i("LibrePodsVoipRoute", "Post-call stereo: primary after 3s=${state.value.primaryComponent}")
                }
            }
            return
        }
        CoroutineScope(Dispatchers.IO).launch {
            delay(200.milliseconds)
            logA2dpState("200ms after mic stream stop, before forced A2DP reconnect")
            reconnectA2dp()
        }
    }

    fun startRecording(recording: Recording): Boolean {
        if (connectionState.value != ConnectionState.CONNECTED) {
            Log.w(TAG, "Cannot start recording without active L2CAP/AACP connection (state=${connectionState.value})")
            return false
        }
        requestMicrophoneStream()
        updateState {
            it.copy(
                recordingState = RecordingState(
                    isRecording = true,
                    recording = recording
                )
            )
        }
        return true
    }
    fun stopRecording() {
        endMicrophoneStream()
        updateState {
            it.copy(
                recordingState = RecordingState(
                    isRecording = false,
                    recording = null
                ),
                microphoneState = MicrophoneState(),
            )
        }
    }

    fun toggleListeningMode(modeBit: Int) {
        val currentByte = listeningCycle()
        val newValue = if ((currentByte and modeBit) != 0) {
            val temp = currentByte and modeBit.inv()
            if (countEnabledModes(temp) >= 2) temp else currentByte
        } else {
            currentByte or modeBit
        }
        setControlCommand(ControlCommandIdentifier.LISTENING_MODE_CONFIGS, newValue)
    }

    fun setLongPressAction(side: String, action: StemAction) {
        _settings.update {
            if (side.lowercase() == "left") it.copy(leftLongPressAction = action) else it.copy(rightLongPressAction = action)
        }
    }

    /**
     * Benennt die AirPods um.
     *
     * Der Name wird **nur** übernommen, wenn das AACP-Paket tatsächlich rausgegangen ist.
     * Vorher wurde `sendRename` ohne Rückgabeprüfung aufgerufen und der Name trotzdem
     * gesetzt – bei fehlender Verbindung stand er kurz in der App, wurde nie übertragen und
     * sprang beim nächsten Verbindungsaufbau auf den Gerätenamen zurück.
     */
    /**
     * Umbenennen ist vorerst **deaktiviert**.
     *
     * Messung am Gerät: ~1 s nach dem Senden des `0x001A`-Pakets bricht die AACP-Verbindung
     * ab. Die AirPods verwerfen das Paket also nicht still, sondern beenden den Kanal – das
     * Verhalten eines **falschen Opcodes**. Jeder weitere Versuch trennt die Kopfhörer.
     *
     * Der korrekte Aufbau lässt sich nur aus einem Mitschnitt einer Umbenennung vom iPhone
     * bestimmen. Bis dahin wird nichts gesendet; der Name bleibt lokal unverändert, damit
     * App und Gerät nicht auseinanderlaufen.
     */
    private val renameOverAacpEnabled = false

    fun renameDevice(newName: String) {
        if (!renameOverAacpEnabled) {
            android.util.Log.w(
                "AppleDevice",
                "Umbenennen deaktiviert: AACP-Rename trennt die Verbindung (Opcode 0x001A unbestätigt)"
            )
            return
        }
        val sent = aacp.sendRename(newName)
        if (!sent) {
            android.util.Log.w(
                "AppleDevice",
                "Umbenennen nicht gesendet: AACP-Verbindung steht nicht (Name '$newName')"
            )
            return
        }
        _metadata.update {
            it.copy(name = newName)
        }
    }

    fun startHeadTracking() {
        val sensorServiceType = when (metadata.value.model) {
            AirPodsModel.AIRPODS_5,
            AirPodsModel.AIRPODS_5_WCC -> {
                SensorServiceType.CMA_COMMAND
            }
            else -> {
                if (metadata.value.version3MajorDigit >= 8) SensorServiceType.DEVMOTION6 else SensorServiceType.ACTIVITY
            }
        }
        aacp.setSensorServiceReportInterval(
            sensorServiceType = sensorServiceType,
            interval = _settings.value.headTrackingInterval
        )
        _state.update {
            it.copy(
                headTrackingState = BuddyState.WAITING
            )
        }
    }

    fun stopHeadTracking() {
        val sensorServiceType = when (metadata.value.model) {
            AirPodsModel.AIRPODS_5,
            AirPodsModel.AIRPODS_5_WCC -> {
                SensorServiceType.DEVMOTION6
            }
            else -> {
                if (metadata.value.version3MajorDigit >= 8) SensorServiceType.DEVMOTION6 else SensorServiceType.ACTIVITY
            }
        }
        aacp.setSensorServiceReportInterval(
            sensorServiceType = sensorServiceType,
            interval = Duration.ZERO
        )
        _state.update {
            it.copy(
                headTrackingState = BuddyState.INACTIVE,
            )
        }
        gestureDetector.stopDetection()
    }

    // TODO: multiple callbacks
    fun detectHeadGestures(callback: (Boolean) -> Unit) {
        gestureDetector.stopDetection()
        if (state.value.headTrackingState != BuddyState.ACTIVE) startHeadTracking()
        val started = gestureDetector.startDetection(HeadTracking.acceleration, callback)
        if (!started) {
            Log.w(TAG, "Failed to start gesture detection.")
        }
    }

    fun setHeadGesturesEnabled(enabled: Boolean) {
        _settings.update {
            it.copy(headGesturesEnabled = enabled)
        }
    }

    fun setHeadGesturesVerticalOffset(offset: Int) {
        _settings.update {
            it.copy(headGesturesVerticalOffset = offset)
        }
    }

    fun setHeadGesturesHorizontalOffset(offset: Int) {
        _settings.update {
            it.copy(headGesturesHorizontalOffset = offset)
        }
    }

    fun setHeadTrackingInterval(interval: Duration) {
        _settings.update {
            it.copy(headTrackingInterval = interval)
        }
        startHeadTracking()
    }

    fun setCustomEqEnabled(enabled: Boolean) {
        aacp.setCustomEq(_state.value.customEq.copy(state = if(enabled) 2 else 1))
    }

    fun setCustomEq(low: Int, mid: Int, high: Int) {
        require(low in 0..100)
        require(mid in 0..100)
        require(high in 0..100)
        aacp.setCustomEq(_state.value.customEq.copy(low = low, mid = mid, high = high))
    }

    // AACPManager sets hrmActive true when a valid reading is received
    fun startHr(): Boolean {
        val success = aacp.setSensorServiceReportInterval(
            sensorServiceType = if (metadata.value.version3MajorDigit >= 9) SensorServiceType.HEARTRATE_COMMAND else SensorServiceType.HEARTRATE,
            interval = 1.seconds
        )
        if (success) {
            _state.update {
                it.copy(
                    hrmState = BuddyState.WAITING
                )
            }
        }
        return success
    }
    fun stopHr(): Boolean {
        val success = aacp.setSensorServiceReportInterval(
            sensorServiceType = if (metadata.value.version3MajorDigit >= 9) SensorServiceType.HEARTRATE_COMMAND else SensorServiceType.HEARTRATE,
            interval = Duration.ZERO
        )
        if (state.value.hrmState != BuddyState.INACTIVE && success) _state.update {
            it.copy(
                hrmState = BuddyState.INACTIVE,
                currentHeartRate = null
            )
        }
        return success
    }

    fun sendRawPacket(data: ByteArray): Boolean = aacp.sendRawPacket(data)

    @Volatile
    private var lastRawGesturesMask: Int = 0

    fun setCameraAction(action: me.kavishdevar.librepods.core.data.StemPressType?) {
        updateSettings { it.copy(cameraAction = action) }
    }

    fun updateCameraRawGestures(cameraOpen: Boolean, force: Boolean = false): Boolean {
        if (connectionState.value != ConnectionState.CONNECTED) {
            lastRawGesturesMask = 0
            return false
        }
        val action = settings.value.cameraAction
        val single = cameraOpen && action == me.kavishdevar.librepods.core.data.StemPressType.SINGLE_PRESS
        val longPress = cameraOpen && action == me.kavishdevar.librepods.core.data.StemPressType.LONG_PRESS
        val mask = (if (single) 0x01 else 0) or (if (longPress) 0x08 else 0)
        if (!force && mask == lastRawGesturesMask) return true
        if (force && mask == 0 && lastRawGesturesMask == 0) return true
        val ok = aacp.sendRawGesturesConfig(
            singlePressCustomized = single,
            doublePressCustomized = false,
            triplePressCustomized = false,
            longPressCustomized = longPress
        )
        if (ok) lastRawGesturesMask = mask
        return ok
    }

}

private fun countEnabledModes(byteValue: Int): Int {
    var count = 0
    if ((byteValue and 0x01) != 0) count++
    if ((byteValue and 0x02) != 0) count++
    if ((byteValue and 0x04) != 0) count++
    if ((byteValue and 0x08) != 0) count++
    return count
}
