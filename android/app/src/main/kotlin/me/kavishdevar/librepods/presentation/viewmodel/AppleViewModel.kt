package me.kavishdevar.librepods.presentation.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import me.kavishdevar.librepods.billing.BillingManager
import me.kavishdevar.librepods.core.bluetooth.aacp.types.ControlCommandIdentifier
import me.kavishdevar.librepods.core.bluetooth.att.ATTHandle
import me.kavishdevar.librepods.core.data.StemAction
import me.kavishdevar.librepods.core.data.heartrate.HeartRateSample
import me.kavishdevar.librepods.core.data.recording.Recording
import me.kavishdevar.librepods.core.devices.AppleDevice
import me.kavishdevar.librepods.core.devices.AppleMetadata
import me.kavishdevar.librepods.core.devices.AppleSettings
import me.kavishdevar.librepods.core.devices.AppleState
import me.kavishdevar.librepods.data.xposed.XposedRemotePrefProvider
import me.kavishdevar.librepods.database.app.AppSettingsEntity
import me.kavishdevar.librepods.database.app.AppStateEntity
import me.kavishdevar.librepods.repository.AppDataRepository
import me.kavishdevar.librepods.repository.HeartRateRepository
import me.kavishdevar.librepods.repository.RecordingRepository
import me.kavishdevar.librepods.utils.XposedState
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

data class AppleUiState(
    val state: AppleState = AppleState(),
    val settings: AppleSettings = AppleSettings(),
    val metadata: AppleMetadata = AppleMetadata(),

    val appState: AppStateEntity = AppStateEntity(),
    val appSettings: AppSettingsEntity = AppSettingsEntity(),

    val isPremium: Boolean = false,
    val isL2capConnected: Boolean = false,
    val vendorIdHook: Boolean = false,
    val centralTwoWay: Boolean = false,
    val recordings: List<Recording> = emptyList(),

    val heartRateSamples: List<HeartRateSample> = emptyList(),

    val heartRateRange: ClosedRange<Long>? = null,
)

class AppleViewModel(
    private val device: AppleDevice,
    private val appDataRepository: AppDataRepository,
    private val recordingRepository: RecordingRepository,
    private val heartRateRepository: HeartRateRepository
) : ViewModel(), DeviceViewModel {
    val routingAddress get() = device.macAddress.value.uppercase()
    val billingManager = BillingManager

    val events = device.events

    private var attObserveJob: Job? = null

    private val _heartRateRange = MutableStateFlow<ClosedRange<Long>?>(null)

    /**
     * Die Aufnahmen aus dem App-Verzeichnis.
     *
     * Bisher wurde die Liste bei jeder Recomposition direkt von der Platte gelesen
     * (`recordingRepository.recordings()`), also auf dem Main-Thread – und sie änderte
     * sich nie, wenn eine Aufnahme gelöscht wurde. Jetzt ein Flow, der im IO-Scope neu
     * geladen wird.
     */
    private val _recordings = MutableStateFlow<List<Recording>>(emptyList())

    /**
     * Live-Verlauf der Herzfrequenz für den Graphen.
     *
     * Quelle ist der vom Gerät gemeldete `currentHeartRate` (ein Wert je Messung), nicht die
     * Datenbank: so ist der Graph ohne Verzögerung aktuell. Die Liste hält die letzten
     * [HR_WINDOW_MINUTES] Minuten und wird entprellt über den Zeitstempel dedupliziert.
     */
    private val _heartRateSamples = MutableStateFlow<List<HeartRateSample>>(emptyList())

    private companion object {
        private const val HR_WINDOW_MINUTES = 30
        private const val HR_MAX_SAMPLES = 2000
    }

    private data class DeviceSnapshot(
        val state: AppleState,
        val settings: AppleSettings,
        val metadata: AppleMetadata,
        val isL2capConnected: Boolean
    )

    private val deviceDetails = combine(
        device.state,
        device.settings,
        device.metadata,
        device.connectionState,
    ) { state, settings, metadata, connState ->
        DeviceSnapshot(
            state = state.copy(controlStates = state.controlStates + mapOf(
                ControlCommandIdentifier.LISTENING_MODE_CONFIGS to byteArrayOf(device.listeningCycle().toByte()),
                ControlCommandIdentifier.ALLOW_OFF_OPTION to byteArrayOf(if (device.allowsOff()) 1 else 2)
            )),
            settings = settings,
            metadata = metadata,
            isL2capConnected = connState == me.kavishdevar.librepods.core.devices.ConnectionState.CONNECTED
        )
    }

    private val appData = combine(
        appDataRepository.state,
        appDataRepository.settings
    ) { appState, appSettings ->
        Pair(appState, appSettings)
    }

    private val xposedPrefs = combine(
        XposedState.vendorIdHookFlow,
        XposedState.centralTwoWayFlow
    ) { vendorIdHook, central -> vendorIdHook to central }

    private val baseUiState = combine(
        deviceDetails,
        appData,
        billingManager.provider.isPremium,
        _recordings,
        _heartRateSamples,
    ) { snap, (appState, appSettings), isPremium, recordings, heartRateSamples ->
        val (state, settings, metadata, isL2capConnected) = snap
        AppleUiState(
            state = state,
            settings = settings,
            metadata = metadata,
            isPremium = isPremium,
            isL2capConnected = isL2capConnected,
            vendorIdHook = XposedState.isVendorIdHookEnabled,
            centralTwoWay = XposedState.centralTwoWayFlow.value,
            appState = appState,
            appSettings = appSettings,
            recordings = recordings,
            heartRateSamples = heartRateSamples
        )
    }

    val uiState = combine(
        baseUiState,
        xposedPrefs
    ) { base, (vendorIdHook, central) ->
        base.copy(
            vendorIdHook = vendorIdHook,
            centralTwoWay = central
        )
    }.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5000),
        AppleUiState(
            state = device.state.value,
            settings = device.settings.value,
            metadata = device.metadata.value,
            isPremium = billingManager.provider.isPremium.value,
            vendorIdHook = XposedState.isVendorIdHookEnabled,
            centralTwoWay = XposedState.centralTwoWayFlow.value
        )
    )

    init {
        refreshRecordings()

        viewModelScope.launch {
            device.state.collect { state ->
                val sample = state.currentHeartRate ?: return@collect

                _heartRateSamples.update { current ->
                    if (current.any { it.timestamp == sample.timestamp }) {
                        current
                    } else {
                        val cutoff = sample.timestamp - HR_WINDOW_MINUTES.minutes
                        (current + sample)
                            .filter { it.timestamp >= cutoff }
                            .takeLast(HR_MAX_SAMPLES)
                    }
                }
            }
        }
    }

    fun disconnect() = device.disconnect()

    /** Lädt die Aufnahmen neu (nach dem Aufnehmen oder Löschen). */
    fun refreshRecordings() {
        viewModelScope.launch(Dispatchers.IO) {
            _recordings.value = recordingRepository.recordings()
        }
    }

    /** Löscht eine Aufnahme und aktualisiert die Liste. */
    fun deleteRecording(recording: Recording) {
        viewModelScope.launch(Dispatchers.IO) {
            recordingRepository.delete(recording)
            _recordings.value = recordingRepository.recordings()
        }
    }

    fun updateSettings(transform: (AppleSettings) -> AppleSettings) {
        device.updateSettings(transform)
        me.kavishdevar.librepods.utils.SettingsSavedToast.show()
    }

    fun setCentralTwoWay(enabled: Boolean) {
        if (XposedState.setCentralTwoWay(enabled)) {
            me.kavishdevar.librepods.utils.SettingsSavedToast.show()
        }
    }

    fun sendRawPacket(packet: ByteArray) = device.sendRawPacket(packet)
    fun setCustomEqEnabled(enabled: Boolean) {
        device.setCustomEqEnabled(enabled)
        me.kavishdevar.librepods.utils.SettingsSavedToast.show()
    }
    fun setCustomEq(low: Int, mid: Int, high: Int) {
        device.setCustomEq(low, mid, high)
        me.kavishdevar.librepods.utils.SettingsSavedToast.show()
    }
    fun startHeadTracking() = device.startHeadTracking()
    fun stopHeadTracking() = device.stopHeadTracking()
    fun recenterHeadPose() {
        XposedRemotePrefProvider.create().putBoolean("apple_recenter", true)
    }
    fun setHeadTrackingInterval(interval: Duration) {
        device.setHeadTrackingInterval(interval)
        me.kavishdevar.librepods.utils.SettingsSavedToast.show()
    }
    fun setHeadGesturesEnabled(enabled: Boolean) {
        device.setHeadGesturesEnabled(enabled)
        me.kavishdevar.librepods.utils.SettingsSavedToast.show()
    }
    fun detectHeadGestures(onGesture: (Boolean) -> Unit) = device.detectHeadGestures(onGesture)
    fun setHeadGesturesHorizontalOffset(offset: Int) {
        device.setHeadGesturesHorizontalOffset(offset)
        me.kavishdevar.librepods.utils.SettingsSavedToast.show()
    }
    fun startHr() = device.startHr()
    fun stopHr() = device.stopHr()
    fun setHrRange(range: ClosedRange<Long>?) { _heartRateRange.value = range }

    fun setControlCommand(identifier: ControlCommandIdentifier, value: ByteArray): Boolean =
        device.setControlCommand(identifier, value).also {
            me.kavishdevar.librepods.utils.SettingsSavedToast.show()
        }

    fun setControlCommand(identifier: ControlCommandIdentifier, value: Byte): Boolean =
        device.setControlCommand(identifier, value).also {
            me.kavishdevar.librepods.utils.SettingsSavedToast.show()
        }

    fun setControlCommand(identifier: ControlCommandIdentifier, value: Int): Boolean =
        device.setControlCommand(identifier, value).also {
            me.kavishdevar.librepods.utils.SettingsSavedToast.show()
        }

    fun setControlCommand(identifier: ControlCommandIdentifier, value: Boolean): Boolean =
        device.setControlCommand(identifier, value).also {
            me.kavishdevar.librepods.utils.SettingsSavedToast.show()
        }

    fun writeATTCharacteristic(handle: ATTHandle, value: ByteArray) {
        viewModelScope.launch {
            device.writeATTCharacteristic(handle, value)
        }
        me.kavishdevar.librepods.utils.SettingsSavedToast.show()
    }

    fun observeATTCharacteristic(handle: ATTHandle) {
        attObserveJob = device.observeATTCharacteristic(handle)
    }
    fun stopObservingATTCharacteristic() {
        attObserveJob?.cancel()
        attObserveJob = null
    }

    fun startRecording() {
        if (device.connectionState.value != me.kavishdevar.librepods.core.devices.ConnectionState.CONNECTED) return
        device.startRecording(recordingRepository.createRecording())
    }
    fun stopRecording() = device.stopRecording()

    fun toggleListeningMode(modeBit: Int) {
        device.toggleListeningMode(modeBit)
        me.kavishdevar.librepods.utils.SettingsSavedToast.show()
    }

    fun setLongPressAction(side: String, action: StemAction) {
        device.setLongPressAction(side, action)
        me.kavishdevar.librepods.utils.SettingsSavedToast.show()
    }

    fun setCameraAction(action: me.kavishdevar.librepods.core.data.StemPressType?) {
        device.setCameraAction(action)
        me.kavishdevar.librepods.utils.SettingsSavedToast.show()
    }

    fun renameDevice(newName: String) {
        device.renameDevice(newName)
        me.kavishdevar.librepods.utils.SettingsSavedToast.show()
    }
}
