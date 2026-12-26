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

    fun loadInitialState(state: AppleState, settings: AppleSettings, metadata: AppleMetadata) {
        // Loud Sound Reduction und Transparency liegen auf der ATT-Ebene und tauchen im
        // `AppleCache` nicht auf. Der zuletzt vom Nutzer gesetzte Wunschzustand kommt
        // deshalb aus den Settings, sonst zeigt die App nach jedem Start „aus“.
        val restoredTransparency = runCatching {
            Base64.decode(settings.transparencyCustomization, Base64.NO_WRAP)
        }.getOrNull()?.takeIf { it.isNotEmpty() } ?: state.transparencyData

        _state.value = state.copy(
            loudSoundReductionEnabled = settings.loudSoundReductionEnabled,
            transparencyData = restoredTransparency
        )
        _settings.value = settings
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

    // should use applestate.state which gives the actual state from proximity instead of creating our own ConnectionSTate.AVAILABLE... well
    internal fun updateConnectionState(
        connectionState: ConnectionState
    ) = _connectionState.update { connectionState }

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

    fun updateSettings(
        transform: (AppleSettings) -> AppleSettings
    ) {
        _settings.update(transform)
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

    override fun connect(): Boolean {
        _connectionState.update {
            ConnectionState.CONNECTING
        }

        att.resetForReconnect()
        val success = aacp.connect() // && att.connect()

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
        if (success && att.hasEverSucceeded) {
            CoroutineScope(Dispatchers.IO).launch {
                delay(1500.milliseconds)
                if (connectionState.value != ConnectionState.CONNECTED) return@launch

                val settings = _settings.value
                if (settings.loudSoundReductionEnabled) {
                    writeATTCharacteristic(ATTHandle.LOUD_SOUND_REDUCTION, byteArrayOf(0x01))
                }

                val transparency = runCatching {
                    Base64.decode(settings.transparencyCustomization, Base64.NO_WRAP)
                }.getOrNull()
                if (transparency != null && transparency.isNotEmpty()) {
                    writeATTCharacteristic(ATTHandle.TRANSPARENCY, transparency)
                }
            }
        }

        _connectionState.update {
            if (success) ConnectionState.CONNECTED else ConnectionState.DISCONNECTED
        }
        _connectionNumber.update {
            it + 1
        }

        return success
    }

    override fun disconnect() {
        _state.update {
            it.copy(
                lastDisconnected = System.currentTimeMillis()
            )
        }
        _connectionState.update {
            ConnectionState.DISCONNECTING
        }

        aacp.disconnect()
//        att.disconnect()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.CINNAMON_BUN) {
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
    fun setControlCommand(identifier: ControlCommandIdentifier, value: Int): Boolean = aacp.sendControlCommand(identifier.value, value)
    fun setControlCommand(identifier: ControlCommandIdentifier, value: Boolean): Boolean = aacp.sendControlCommand(identifier.value, value)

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

            ATTHandle.HEARING_AID -> _state.update { it.copy(hearingAidData = value) }
        }

        return att.writeCharacteristic(handle, value)
    }

    // can't use att notifications; keeping ATT connected causes airpods to disconnect every few seconds for some reason
    // we will poll the characteristic every 1 seconds instead.
    fun observeATTCharacteristic(handle: ATTHandle): Job = CoroutineScope(Dispatchers.IO).launch {
        while (true) {
            val value = readATTCharacteristic(handle)
            if (value != null) {
                when (handle) {
                    ATTHandle.LOUD_SOUND_REDUCTION -> _state.update { it.copy(loudSoundReductionEnabled = value.getOrNull(0)?.toInt() == 1) }
                    ATTHandle.TRANSPARENCY -> _state.update { it.copy(transparencyData = value) }
                    ATTHandle.HEARING_AID -> _state.update { it.copy(hearingAidData = value) }
                }
            }
            delay(1000.milliseconds)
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
        aacp.endMicrophoneStream()
        if (!reconnectMedia) return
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
        val raw = state.value.controlStates[ControlCommandIdentifier.LISTENING_MODE_CONFIGS]?.get(0)?.toInt()?.and(0xFF) ?: 0
        val currentByte = if (raw != 0) raw else 0x0E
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

////    private val _cameraAction = MutableStateFlow(
////        sharedPreferences.getString("camera_action", null)
////            ?.let { value -> StemPressType.entries.find { it.name == value } })
////
////    val cameraAction: StateFlow<StemPressType?> = _cameraAction
////
////    fun setCameraAction(action: StemPressType?) {
////        sharedPreferences.edit {
////            if (action == null) remove("camera_action")
////            else putString("camera_action", action.name)
////        }
////        _cameraAction.value = action
////    }

}

private fun countEnabledModes(byteValue: Int): Int {
    var count = 0
    if ((byteValue and 0x01) != 0) count++
    if ((byteValue and 0x02) != 0) count++
    if ((byteValue and 0x04) != 0) count++
    if ((byteValue and 0x08) != 0) count++
    return count
}
