package me.kavishdevar.librepods.presentation.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import me.kavishdevar.librepods.audio.virtualmic.VirtualMicPrefs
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
import kotlin.time.Duration

data class AppleUiState(
    val state: AppleState = AppleState(),
    val settings: AppleSettings = AppleSettings(),
    val metadata: AppleMetadata = AppleMetadata(),

    val appState: AppStateEntity = AppStateEntity(),
    val appSettings: AppSettingsEntity = AppSettingsEntity(),

    val isPremium: Boolean = false,
    val vendorIdHook: Boolean = false,
    val virtualMic: Boolean = false,
    val virtualMicSpoofMode: Boolean = false,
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
    val billingManager = BillingManager

    val events = device.events

    private var attObserveJob: Job? = null

    private val _heartRateRange = MutableStateFlow<ClosedRange<Long>?>(null)

    private val deviceDetails = combine(
        device.state,
        device.settings,
        device.metadata,
    ) { state, settings, metadata ->
        Triple(state, settings, metadata)
    }

    private val appData = combine(
        appDataRepository.state,
        appDataRepository.settings
    ) { appState, appSettings ->
        Pair(appState, appSettings)
    }

    val uiState = combine(
        deviceDetails,
        appData,
        billingManager.provider.isPremium,
    ) { (state, settings, metadata), (appState, appSettings), isPremium ->
        val pref = XposedRemotePrefProvider.create()
        AppleUiState(
            state = state,
            settings = settings,
            metadata = metadata,
            isPremium = isPremium,
            vendorIdHook = pref.getBoolean(
                "vendor_id_hook",
                false
            ),
            virtualMic = pref.getBoolean(
                VirtualMicPrefs.KEY_ENABLED,
                false
            ),
            virtualMicSpoofMode = pref.getBoolean(
                VirtualMicPrefs.KEY_SPOOF_CALL_MODE,
                false
            ),
            appState = appState,
            appSettings = appSettings
        )
    }.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5000),
        AppleUiState(
            state = device.state.value,
            settings = device.settings.value,
            metadata = device.metadata.value,
            isPremium = billingManager.provider.isPremium.value,
            vendorIdHook = XposedRemotePrefProvider.create().getBoolean("vendor_id_hook", false),
            virtualMic = XposedRemotePrefProvider.create().getBoolean(VirtualMicPrefs.KEY_ENABLED, false),
            virtualMicSpoofMode = XposedRemotePrefProvider.create().getBoolean(VirtualMicPrefs.KEY_SPOOF_CALL_MODE, false)
        )
    )

    fun disconnect() = device.disconnect()
    fun recordings(): List<Recording> = recordingRepository.recordings()

    fun updateSettings(transform: (AppleSettings) -> AppleSettings) = device.updateSettings(transform)

    fun setVirtualMic(enabled: Boolean) {
        XposedRemotePrefProvider.create().putBoolean(VirtualMicPrefs.KEY_ENABLED, enabled)
    }

    fun setVirtualMicSpoofMode(enabled: Boolean) {
        XposedRemotePrefProvider.create().putBoolean(VirtualMicPrefs.KEY_SPOOF_CALL_MODE, enabled)
    }

    fun sendRawPacket(packet: ByteArray) = device.sendRawPacket(packet)
    fun setCustomEqEnabled(enabled: Boolean) = device.setCustomEqEnabled(enabled)
    fun setCustomEq(low: Int, mid: Int, high: Int) = device.setCustomEq(low, mid, high)
    fun startHeadTracking() = device.startHeadTracking()
    fun stopHeadTracking() = device.stopHeadTracking()
    fun recenterHeadPose() {
        XposedRemotePrefProvider.create().putBoolean("apple_recenter", true)
    }
    fun setHeadTrackingInterval(interval: Duration) = device.setHeadTrackingInterval(interval)
    fun setHeadGesturesEnabled(enabled: Boolean) = device.setHeadGesturesEnabled(enabled)
    fun detectHeadGestures(onGesture: (Boolean) -> Unit) = device.detectHeadGestures(onGesture)
    fun setHeadGesturesHorizontalOffset(offset: Int) = device.setHeadGesturesHorizontalOffset(offset)
    fun startHr() = device.startHr()
    fun stopHr() = device.stopHr()
    fun setHrRange(range: ClosedRange<Long>?) { _heartRateRange.value = range }

    fun setControlCommand(identifier: ControlCommandIdentifier, value: ByteArray): Boolean =
        device.setControlCommand(identifier, value)

    fun setControlCommand(identifier: ControlCommandIdentifier, value: Byte): Boolean =
        device.setControlCommand(identifier, value)

    fun setControlCommand(identifier: ControlCommandIdentifier, value: Int): Boolean =
        device.setControlCommand(identifier, value)

    fun setControlCommand(identifier: ControlCommandIdentifier, value: Boolean): Boolean =
        device.setControlCommand(identifier, value)

    fun writeATTCharacteristic(handle: ATTHandle, value: ByteArray) {
        viewModelScope.launch {
            device.writeATTCharacteristic(handle, value)
        }
    }

    fun observeATTCharacteristic(handle: ATTHandle) {
        attObserveJob = device.observeATTCharacteristic(handle)
    }
    fun stopObservingATTCharacteristic() {
        attObserveJob?.cancel()
        attObserveJob = null
    }

    fun startRecording() = device.startRecording(recordingRepository.createRecording())
    fun stopRecording() = device.stopRecording()

    fun toggleListeningMode(modeBit: Int) = device.toggleListeningMode(modeBit)

    fun setLongPressAction(side: String, action: StemAction) = device.setLongPressAction(side, action)

    fun renameDevice(newName: String) = device.renameDevice(newName)
}
