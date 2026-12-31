package me.kavishdevar.librepods.presentation.activities

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.suqi8.coui.kmp.basic.BasicComponent
import io.github.suqi8.coui.kmp.basic.BasicComponentDefaults
import io.github.suqi8.coui.kmp.basic.Button
import io.github.suqi8.coui.kmp.basic.ButtonDefaults
import io.github.suqi8.coui.kmp.basic.Card
import io.github.suqi8.coui.kmp.basic.Text
import io.github.suqi8.coui.kmp.preference.RadioButtonLocation
import io.github.suqi8.coui.kmp.preference.RadioButtonPreference
import io.github.suqi8.coui.kmp.preference.SliderPreference
import io.github.suqi8.coui.kmp.preference.SwitchPreference
import io.github.suqi8.coui.kmp.theme.COUITheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.core.bluetooth.aacp.types.ControlCommandIdentifier
import me.kavishdevar.librepods.core.bluetooth.att.ATTHandle
import me.kavishdevar.librepods.core.data.StemAction
import me.kavishdevar.librepods.core.devices.AppleDevice
import me.kavishdevar.librepods.core.devices.ConnectionState
import me.kavishdevar.librepods.firmware.AirPodsFirmwareChecker
import me.kavishdevar.librepods.firmware.ComponentFirmwareStatus
import me.kavishdevar.librepods.firmware.FirmwareCheckResult
import me.kavishdevar.librepods.presentation.utils.LocalDebugMode
import java.util.Locale

internal const val SUBPAGE_PRESS_AND_HOLD = "press_and_hold"
internal const val SUBPAGE_CALL_CONTROL = "call_control"
internal const val SUBPAGE_CAMERA_CONTROL = "camera_control"
internal const val SUBPAGE_MICROPHONE = "microphone"
internal const val SUBPAGE_ACCESSIBILITY = "accessibility"
internal const val SUBPAGE_HEARING_PROTECTION = "hearing_protection"
internal const val SUBPAGE_VERSION_INFO = "version_info"

@Composable
internal fun ColorOsSubpageHost(
    subpage: String,
    device: AppleDevice?,
    onBack: () -> Unit
) {
    val isDe = Locale.getDefault().language.equals("de", ignoreCase = true)
    fun loc(en: String, de: String) = if (isDe) de else en

    val title = when (subpage) {
        SUBPAGE_PRESS_AND_HOLD -> loc("Press & Hold", "Drücken & Halten")
        SUBPAGE_CALL_CONTROL -> loc("Call Controls", "Anrufsteuerung")
        SUBPAGE_CAMERA_CONTROL -> stringResource(R.string.camera_control)
        SUBPAGE_MICROPHONE -> stringResource(R.string.microphone)
        SUBPAGE_ACCESSIBILITY -> stringResource(R.string.accessibility)
        SUBPAGE_HEARING_PROTECTION -> stringResource(R.string.hearing_protection)
        SUBPAGE_VERSION_INFO -> loc("About & Version", "Info & Version")
        else -> "AirPods"
    }

    CouiPage(
        title = title,
        onBack = onBack,
        topBarStyle = CouiTopBarStyle.Large,
    ) {
        if (device == null) {
            item(key = "no_device") {
                CouiCardSection {
                    item {
                        BasicComponent(
                            title = loc("No AirPods connected.", "Keine AirPods verbunden.")
                        )
                    }
                }
            }
        } else {
            when (subpage) {
                SUBPAGE_PRESS_AND_HOLD -> item(key = "press_hold") { PressAndHoldSubpage(device, isDe) }
                SUBPAGE_CALL_CONTROL -> item(key = "call_ctrl") { CallControlSubpage(device, isDe) }
                SUBPAGE_CAMERA_CONTROL -> item(key = "camera_ctrl") { CameraControlSubpage(device, isDe) }
                SUBPAGE_MICROPHONE -> item(key = "mic") { MicrophoneSubpage(device) }
                SUBPAGE_ACCESSIBILITY -> item(key = "access") { AccessibilitySubpage(device, isDe) }
                SUBPAGE_HEARING_PROTECTION -> item(key = "hearing_prot") { HearingProtectionSubpage(device) }
                SUBPAGE_VERSION_INFO -> item(key = "version_info") { VersionInfoSubpage(device, isDe) }
            }
        }
    }
}

@Composable
private fun PressAndHoldSubpage(device: AppleDevice, isDe: Boolean) {
    val state by device.state.collectAsState()
    val settings by device.settings.collectAsState()
    val isConnected = device.connectionState.collectAsState().value == ConnectionState.CONNECTED
    val currentByte = remember(device, state.controlStates) { device.listeningCycle() }
    val allowOff = remember(device, state.controlStates) { device.allowsOff() }

    CouiCardSection(title = stringResource(R.string.left)) {
        item {
            RadioButtonPreference(
                title = stringResource(R.string.listening_mode),
                selected = settings.leftLongPressAction == StemAction.CYCLE_listening_mode_MODES,
                enabled = isConnected,
                radioButtonLocation = RadioButtonLocation.End,
                onClick = {
                    device.setLongPressAction("left", StemAction.CYCLE_listening_mode_MODES)
                    me.kavishdevar.librepods.utils.SettingsSavedToast.show()
                }
            )
        }
        item {
            RadioButtonPreference(
                title = stringResource(R.string.digital_assistant),
                selected = settings.leftLongPressAction == StemAction.DIGITAL_ASSISTANT,
                enabled = isConnected,
                radioButtonLocation = RadioButtonLocation.End,
                onClick = {
                    device.setLongPressAction("left", StemAction.DIGITAL_ASSISTANT)
                    me.kavishdevar.librepods.utils.SettingsSavedToast.show()
                }
            )
        }
    }

    CouiCardSection(title = stringResource(R.string.right)) {
        item {
            RadioButtonPreference(
                title = stringResource(R.string.listening_mode),
                selected = settings.rightLongPressAction == StemAction.CYCLE_listening_mode_MODES,
                enabled = isConnected,
                radioButtonLocation = RadioButtonLocation.End,
                onClick = {
                    device.setLongPressAction("right", StemAction.CYCLE_listening_mode_MODES)
                    me.kavishdevar.librepods.utils.SettingsSavedToast.show()
                }
            )
        }
        item {
            RadioButtonPreference(
                title = stringResource(R.string.digital_assistant),
                selected = settings.rightLongPressAction == StemAction.DIGITAL_ASSISTANT,
                enabled = isConnected,
                radioButtonLocation = RadioButtonLocation.End,
                onClick = {
                    device.setLongPressAction("right", StemAction.DIGITAL_ASSISTANT)
                    me.kavishdevar.librepods.utils.SettingsSavedToast.show()
                }
            )
        }
    }

    CouiCardSection(title = if (isDe) "Zyklus-Modi" else "Noise Control Cycle") {
        item {
            SwitchPreference(
                title = stringResource(R.string.noise_cancellation),
                summary = stringResource(R.string.listening_mode_noise_cancellation_description),
                checked = (currentByte and 0x02) != 0,
                enabled = isConnected,
                onCheckedChange = {
                    device.toggleListeningMode(0x02)
                    me.kavishdevar.librepods.utils.SettingsSavedToast.show()
                }
            )
        }
        item {
            SwitchPreference(
                title = stringResource(R.string.adaptive),
                summary = stringResource(R.string.listening_mode_adaptive_description),
                checked = (currentByte and 0x08) != 0,
                enabled = isConnected,
                onCheckedChange = {
                    device.toggleListeningMode(0x08)
                    me.kavishdevar.librepods.utils.SettingsSavedToast.show()
                }
            )
        }
        item {
            SwitchPreference(
                title = stringResource(R.string.transparency),
                summary = stringResource(R.string.listening_mode_transparency_description),
                checked = (currentByte and 0x04) != 0,
                enabled = isConnected,
                onCheckedChange = {
                    device.toggleListeningMode(0x04)
                    me.kavishdevar.librepods.utils.SettingsSavedToast.show()
                }
            )
        }
        if (allowOff) {
            item {
                SwitchPreference(
                    title = stringResource(R.string.off),
                    summary = stringResource(R.string.listening_mode_off_description),
                    checked = (currentByte and 0x01) != 0,
                    enabled = isConnected,
                    onCheckedChange = {
                        device.toggleListeningMode(0x01)
                        me.kavishdevar.librepods.utils.SettingsSavedToast.show()
                    }
                )
            }
        }
    }
}

@Composable
private fun CallControlSubpage(device: AppleDevice, isDe: Boolean) {
    val state by device.state.collectAsState()
    val isConnected = device.connectionState.collectAsState().value == ConnectionState.CONNECTED
    val bytes = state.controlStates[ControlCommandIdentifier.CALL_MANAGEMENT_CONFIG]
    val flipped = bytes?.getOrNull(1) == 0x02.toByte()

    fun setFlipped(value: Boolean) {
        device.setControlCommand(
            ControlCommandIdentifier.CALL_MANAGEMENT_CONFIG,
            if (value) byteArrayOf(0x00, 0x02) else byteArrayOf(0x00, 0x03)
        )
        me.kavishdevar.librepods.utils.SettingsSavedToast.show()
    }

    CouiCardSection(title = stringResource(R.string.mute_unmute)) {
        item {
            RadioButtonPreference(
                title = stringResource(R.string.press_once),
                summary = if (isDe) "Zweimal drücken beendet den Anruf" else "Press twice ends call",
                selected = !flipped,
                enabled = isConnected,
                radioButtonLocation = RadioButtonLocation.End,
                onClick = { setFlipped(false) }
            )
        }
        item {
            RadioButtonPreference(
                title = stringResource(R.string.press_twice),
                summary = if (isDe) "Einmal drücken beendet den Anruf" else "Press once ends call",
                selected = flipped,
                enabled = isConnected,
                radioButtonLocation = RadioButtonLocation.End,
                onClick = { setFlipped(true) }
            )
        }
    }
}

@Composable
private fun CameraControlSubpage(device: AppleDevice, isDe: Boolean) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val settings by device.settings.collectAsState()
    val isConnected = device.connectionState.collectAsState().value == ConnectionState.CONNECTED
    val accessibilityService by me.kavishdevar.librepods.services.LibrePodsAccessibilityService.instance.collectAsState()
    val current = settings.cameraAction

    fun select(action: me.kavishdevar.librepods.core.data.StemPressType?) {
        if (action != null && accessibilityService == null) {
            runCatching {
                context.startActivity(
                    android.content.Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS)
                        .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }
        }
        device.setCameraAction(action)
        me.kavishdevar.librepods.utils.SettingsSavedToast.show(context)
    }

    CouiCardSection(title = stringResource(R.string.camera_control)) {
        item {
            RadioButtonPreference(
                title = stringResource(R.string.off),
                selected = current == null,
                enabled = isConnected,
                radioButtonLocation = RadioButtonLocation.End,
                onClick = { select(null) }
            )
        }
        item {
            RadioButtonPreference(
                title = stringResource(R.string.press_once),
                selected = current == me.kavishdevar.librepods.core.data.StemPressType.SINGLE_PRESS,
                enabled = isConnected,
                radioButtonLocation = RadioButtonLocation.End,
                onClick = { select(me.kavishdevar.librepods.core.data.StemPressType.SINGLE_PRESS) }
            )
        }
        item {
            RadioButtonPreference(
                title = stringResource(R.string.press_and_hold_airpods),
                selected = current == me.kavishdevar.librepods.core.data.StemPressType.LONG_PRESS,
                enabled = isConnected,
                radioButtonLocation = RadioButtonLocation.End,
                onClick = { select(me.kavishdevar.librepods.core.data.StemPressType.LONG_PRESS) }
            )
        }
    }
}

@Composable
private fun MicrophoneSubpage(device: AppleDevice) {
    val state by device.state.collectAsState()
    val isConnected = device.connectionState.collectAsState().value == ConnectionState.CONNECTED
    val selectedMode = state.controlStates[ControlCommandIdentifier.MIC_MODE]?.firstOrNull()?.toInt() ?: 0

    CouiCardSection {
        item {
            RadioButtonPreference(
                title = stringResource(R.string.microphone_automatic),
                selected = selectedMode == 0,
                enabled = isConnected,
                radioButtonLocation = RadioButtonLocation.End,
                onClick = {
                    device.setControlCommand(ControlCommandIdentifier.MIC_MODE, 0)
                    me.kavishdevar.librepods.utils.SettingsSavedToast.show()
                }
            )
        }
        item {
            RadioButtonPreference(
                title = stringResource(R.string.microphone_always_right),
                selected = selectedMode == 1,
                enabled = isConnected,
                radioButtonLocation = RadioButtonLocation.End,
                onClick = {
                    device.setControlCommand(ControlCommandIdentifier.MIC_MODE, 1)
                    me.kavishdevar.librepods.utils.SettingsSavedToast.show()
                }
            )
        }
        item {
            RadioButtonPreference(
                title = stringResource(R.string.microphone_always_left),
                selected = selectedMode == 2,
                enabled = isConnected,
                radioButtonLocation = RadioButtonLocation.End,
                onClick = {
                    device.setControlCommand(ControlCommandIdentifier.MIC_MODE, 2)
                    me.kavishdevar.librepods.utils.SettingsSavedToast.show()
                }
            )
        }
    }
}

@Composable
private fun AccessibilitySubpage(device: AppleDevice, isDe: Boolean) {
    val state by device.state.collectAsState()
    val isConnected = device.connectionState.collectAsState().value == ConnectionState.CONNECTED

    val pressSpeed = state.controlStates[ControlCommandIdentifier.DOUBLE_CLICK_INTERVAL]?.firstOrNull()?.toInt() ?: 0
    val holdDuration = state.controlStates[ControlCommandIdentifier.CLICK_HOLD_INTERVAL]?.firstOrNull()?.toInt() ?: 0
    val oneBudAnc = state.controlStates[ControlCommandIdentifier.ONE_BUD_ANC_MODE]?.firstOrNull()?.toInt() == 1
    val volumeSwipe = state.controlStates[ControlCommandIdentifier.VOLUME_SWIPE_MODE]?.firstOrNull()?.toInt() == 1
    val swipeInterval = state.controlStates[ControlCommandIdentifier.VOLUME_SWIPE_INTERVAL]?.firstOrNull()?.toInt() ?: 1
    val chimeRaw = state.controlStates[ControlCommandIdentifier.CHIME_VOLUME]?.firstOrNull()?.toInt()?.and(0xFF) ?: 80
    var chimeSlider by remember(chimeRaw) { mutableFloatStateOf(chimeRaw.coerceIn(20, 100).toFloat()) }

    CouiCardSection(title = stringResource(R.string.press_speed)) {
        item {
            RadioButtonPreference(
                title = stringResource(R.string.default_option),
                selected = pressSpeed == 0,
                enabled = isConnected,
                radioButtonLocation = RadioButtonLocation.End,
                onClick = {
                    device.setControlCommand(ControlCommandIdentifier.DOUBLE_CLICK_INTERVAL, 0.toByte())
                    me.kavishdevar.librepods.utils.SettingsSavedToast.show()
                }
            )
        }
        item {
            RadioButtonPreference(
                title = stringResource(R.string.slower),
                selected = pressSpeed == 1,
                enabled = isConnected,
                radioButtonLocation = RadioButtonLocation.End,
                onClick = {
                    device.setControlCommand(ControlCommandIdentifier.DOUBLE_CLICK_INTERVAL, 1.toByte())
                    me.kavishdevar.librepods.utils.SettingsSavedToast.show()
                }
            )
        }
        item {
            RadioButtonPreference(
                title = stringResource(R.string.slowest),
                selected = pressSpeed == 2,
                enabled = isConnected,
                radioButtonLocation = RadioButtonLocation.End,
                onClick = {
                    device.setControlCommand(ControlCommandIdentifier.DOUBLE_CLICK_INTERVAL, 2.toByte())
                    me.kavishdevar.librepods.utils.SettingsSavedToast.show()
                }
            )
        }
    }

    CouiCardSection(title = stringResource(R.string.press_and_hold_duration)) {
        item {
            RadioButtonPreference(
                title = stringResource(R.string.default_option),
                selected = holdDuration == 0,
                enabled = isConnected,
                radioButtonLocation = RadioButtonLocation.End,
                onClick = {
                    device.setControlCommand(ControlCommandIdentifier.CLICK_HOLD_INTERVAL, 0.toByte())
                    me.kavishdevar.librepods.utils.SettingsSavedToast.show()
                }
            )
        }
        item {
            RadioButtonPreference(
                title = stringResource(R.string.slower),
                selected = holdDuration == 1,
                enabled = isConnected,
                radioButtonLocation = RadioButtonLocation.End,
                onClick = {
                    device.setControlCommand(ControlCommandIdentifier.CLICK_HOLD_INTERVAL, 1.toByte())
                    me.kavishdevar.librepods.utils.SettingsSavedToast.show()
                }
            )
        }
        item {
            RadioButtonPreference(
                title = stringResource(R.string.slowest),
                selected = holdDuration == 2,
                enabled = isConnected,
                radioButtonLocation = RadioButtonLocation.End,
                onClick = {
                    device.setControlCommand(ControlCommandIdentifier.CLICK_HOLD_INTERVAL, 2.toByte())
                    me.kavishdevar.librepods.utils.SettingsSavedToast.show()
                }
            )
        }
    }

    CouiCardSection(title = if (isDe) "Audio & Bedienung" else "Audio & Controls") {
        item {
            SwitchPreference(
                title = stringResource(R.string.noise_cancellation_single_airpod),
                summary = stringResource(R.string.noise_cancellation_single_airpod_description),
                checked = oneBudAnc,
                enabled = isConnected,
                onCheckedChange = {
                    device.setControlCommand(ControlCommandIdentifier.ONE_BUD_ANC_MODE, it)
                    me.kavishdevar.librepods.utils.SettingsSavedToast.show()
                }
            )
        }
        item {
            SliderPreference(
                value = chimeSlider,
                onValueChange = { chimeSlider = it },
                onValueChangeFinished = {
                    device.setControlCommand(
                        ControlCommandIdentifier.CHIME_VOLUME,
                        byteArrayOf(chimeSlider.toInt().coerceIn(20, 100).toByte(), 0x50)
                    )
                    me.kavishdevar.librepods.utils.SettingsSavedToast.show()
                },
                title = stringResource(R.string.tone_volume),
                valueText = "${(chimeSlider * 1.25f).toInt()}%",
                valueRange = 20f..100f,
                enabled = isConnected,
                showKeyPoints = true,
                keyPoints = listOf(20f, 40f, 60f, 80f, 100f),
                magnetThreshold = 0.04f,
                material = true,
                bottomAction = {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = 2.dp),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "25%",
                            style = COUITheme.textStyles.bodyXS,
                            color = COUITheme.colorScheme.labelSecondary
                        )
                        Text(
                            text = "125%",
                            style = COUITheme.textStyles.bodyXS,
                            color = COUITheme.colorScheme.labelSecondary
                        )
                    }
                }
            )
        }
        item {
            SwitchPreference(
                title = stringResource(R.string.volume_control),
                summary = stringResource(R.string.volume_control_description),
                checked = volumeSwipe,
                enabled = isConnected,
                onCheckedChange = {
                    device.setControlCommand(ControlCommandIdentifier.VOLUME_SWIPE_MODE, it)
                    me.kavishdevar.librepods.utils.SettingsSavedToast.show()
                }
            )
        }
    }

    if (volumeSwipe) {
        CouiCardSection(title = stringResource(R.string.volume_swipe_speed)) {
            item {
                RadioButtonPreference(
                    title = stringResource(R.string.default_option),
                    selected = swipeInterval == 1,
                    enabled = isConnected,
                    radioButtonLocation = RadioButtonLocation.End,
                    onClick = {
                        device.setControlCommand(ControlCommandIdentifier.VOLUME_SWIPE_INTERVAL, 1.toByte())
                        me.kavishdevar.librepods.utils.SettingsSavedToast.show()
                    }
                )
            }
            item {
                RadioButtonPreference(
                    title = stringResource(R.string.longer),
                    selected = swipeInterval == 2,
                    enabled = isConnected,
                    radioButtonLocation = RadioButtonLocation.End,
                    onClick = {
                        device.setControlCommand(ControlCommandIdentifier.VOLUME_SWIPE_INTERVAL, 2.toByte())
                        me.kavishdevar.librepods.utils.SettingsSavedToast.show()
                    }
                )
            }
            item {
                RadioButtonPreference(
                    title = stringResource(R.string.longest),
                    selected = swipeInterval == 3,
                    enabled = isConnected,
                    radioButtonLocation = RadioButtonLocation.End,
                    onClick = {
                        device.setControlCommand(ControlCommandIdentifier.VOLUME_SWIPE_INTERVAL, 3.toByte())
                        me.kavishdevar.librepods.utils.SettingsSavedToast.show()
                    }
                )
            }
        }
    }
}

@Composable
private fun HearingProtectionSubpage(device: AppleDevice) {
    val state by device.state.collectAsState()
    val isConnected = device.connectionState.collectAsState().value == ConnectionState.CONNECTED
    val scope = rememberCoroutineScope()
    val ppeEnabled = state.controlStates[ControlCommandIdentifier.PPE_TOGGLE_CONFIG]
        ?.firstOrNull()?.toInt() == 1

    CouiCardSection {
        item {
            SwitchPreference(
                title = stringResource(R.string.loud_sound_reduction),
                summary = stringResource(R.string.loud_sound_reduction_description),
                checked = state.loudSoundReductionEnabled,
                enabled = isConnected,
                onCheckedChange = { checked ->
                    scope.launch(Dispatchers.IO) {
                        runCatching {
                            device.writeATTCharacteristic(
                                ATTHandle.LOUD_SOUND_REDUCTION,
                                byteArrayOf(if (checked) 1.toByte() else 0.toByte())
                            )
                        }
                    }
                    me.kavishdevar.librepods.utils.SettingsSavedToast.show()
                }
            )
        }
        item {
            SwitchPreference(
                title = stringResource(R.string.ppe),
                summary = stringResource(R.string.workspace_use_description),
                checked = ppeEnabled,
                enabled = isConnected,
                onCheckedChange = {
                    device.setControlCommand(ControlCommandIdentifier.PPE_TOGGLE_CONFIG, it)
                    me.kavishdevar.librepods.utils.SettingsSavedToast.show()
                }
            )
        }
    }
}

@Composable
private fun VersionInfoSubpage(device: AppleDevice, isDe: Boolean) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val colors = COUITheme.colorScheme
    val metadata by device.metadata.collectAsState()
    val connState by device.connectionState.collectAsState()
    fun loc(en: String, de: String) = if (isDe) de else en

    var isChecking by remember { mutableStateOf(false) }
    var checkResult by remember { mutableStateOf<FirmwareCheckResult?>(null) }

    fun runCheck(forceRefresh: Boolean) {
        if (isChecking) return
        isChecking = true
        scope.launch {
            try {
                checkResult = AirPodsFirmwareChecker.checkFirmware(
                    context = context,
                    device = device,
                    fallbackMetadata = metadata,
                    macKey = device.macAddress.value,
                    forceCatalogRefresh = forceRefresh
                )
            } finally {
                isChecking = false
            }
        }
    }

    LaunchedEffect(device.macAddress, connState) {
        runCheck(forceRefresh = false)
    }

    // Firmware Update Check Card
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .padding(bottom = 14.dp)
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            val res = checkResult
            when {
                isChecking -> {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                            color = colors.primary
                        )
                        Text(
                            text = loc(
                                "Checking AirPods & Case firmware…",
                                "AirPods- & Case-Firmware wird geprüft…"
                            ),
                            style = COUITheme.textStyles.bodyL.copy(fontWeight = FontWeight.SemiBold),
                            color = colors.labelPrimary
                        )
                    }
                }
                res?.anyUpdateAvailable == true -> {
                    val target = res.buds.latestBuild ?: res.case?.latestBuild ?: ""
                    Text(
                        text = loc("Firmware Update Available", "Firmware-Update verfügbar"),
                        style = COUITheme.textStyles.headlineXS,
                        color = colors.primary
                    )
                    Text(
                        text = loc(
                            "Apple firmware $target is available. To update, place both AirPods in the Charging Case, connect the Case to power, and keep it connected to an Apple device for about 30 minutes.",
                            "Apple-Firmware $target ist verfügbar. Zum Aktualisieren lege beide AirPods ins Ladecase, schließe das Case an den Strom an und lasse es ca. 30 Minuten mit einem Apple-Gerät verbunden."
                        ),
                        style = COUITheme.textStyles.bodyS,
                        color = colors.labelSecondary
                    )
                }
                res?.errorMessage != null -> {
                    Text(
                        text = loc("Update Check Unavailable", "Update-Prüfung nicht verfügbar"),
                        style = COUITheme.textStyles.bodyL.copy(fontWeight = FontWeight.SemiBold),
                        color = colors.error
                    )
                    Text(
                        text = res.errorMessage,
                        style = COUITheme.textStyles.bodyS,
                        color = colors.labelSecondary
                    )
                }
                res?.allUpToDate == true -> {
                    val latest = res.buds.latestBuild ?: res.case?.latestBuild
                    Text(
                        text = loc("Firmware Up to Date", "Firmware ist aktuell"),
                        style = COUITheme.textStyles.headlineXS,
                        color = colors.green
                    )
                    Text(
                        text = if (latest != null) {
                            loc(
                                "Your ${res.modelName} are running the latest Apple firmware ($latest).",
                                "Deine ${res.modelName} nutzen die neueste Apple-Firmware ($latest)."
                            )
                        } else {
                            loc(
                                "Your ${res.modelName} are up to date.",
                                "Deine ${res.modelName} sind auf dem neuesten Stand."
                            )
                        },
                        style = COUITheme.textStyles.bodyS,
                        color = colors.labelSecondary
                    )
                }
                else -> {
                    Text(
                        text = loc("Firmware Update Check", "Firmware-Update-Prüfung"),
                        style = COUITheme.textStyles.bodyL.copy(fontWeight = FontWeight.SemiBold),
                        color = colors.labelPrimary
                    )
                    Text(
                        text = loc(
                            "Connect your AirPods to read Buds & Case firmware and check Apple's catalog.",
                            "Verbinde deine AirPods, um die Firmware von Buds & Case mit Apples Katalog abzugleichen."
                        ),
                        style = COUITheme.textStyles.bodyS,
                        color = colors.labelSecondary
                    )
                }
            }

            if (!isChecking) {
                Button(
                    onClick = { runCheck(forceRefresh = true) },
                    colors = ButtonDefaults.buttonColorsPrimary(),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(loc("Check for Updates", "Nach Updates suchen"))
                }
            }
        }
    }

    // Buds & Case Firmware Breakdown
    checkResult?.let { res ->
        fun formatSummary(c: ComponentFirmwareStatus): String = buildString {
            val cur = c.installedBuild ?: loc("Unknown", "Unbekannt")
            append(loc("Installed: $cur", "Installiert: $cur"))
            if (!c.installedDetail.isNullOrBlank() && c.installedDetail != cur) {
                append(" (${c.installedDetail})")
            }
            if (!c.latestBuild.isNullOrBlank()) {
                append(loc(" · Latest: ${c.latestBuild}", " · Aktuell: ${c.latestBuild}"))
            }
            when {
                c.updateAvailable -> append(loc(" · Update available", " · Update verfügbar"))
                c.isUpToDate -> append(loc(" · Up to date", " · Aktuell"))
            }
        }

        CouiCardSection(title = loc("Firmware Status", "Firmware-Status")) {
            item {
                BasicComponent(
                    title = res.buds.title,
                    titleColor = if (res.buds.updateAvailable) {
                        BasicComponentDefaults.titleColor(color = colors.primary)
                    } else {
                        BasicComponentDefaults.titleColor()
                    },
                    summary = formatSummary(res.buds)
                )
            }
            res.case?.let { caseInfo ->
                item {
                    BasicComponent(
                        title = loc("Charging Case", "Ladecase"),
                        titleColor = if (caseInfo.updateAvailable) {
                            BasicComponentDefaults.titleColor(color = colors.primary)
                        } else {
                            BasicComponentDefaults.titleColor()
                        },
                        summary = buildString {
                            append(formatSummary(caseInfo))
                            if (!caseInfo.hint.isNullOrBlank()) {
                                append("\n")
                                append(caseInfo.hint)
                            }
                        }
                    )
                }
            }
        }
    }

    CouiCardSection(title = loc("Device", "Gerät")) {
        item {
            BasicComponent(
                title = loc("Model Name", "Modellname"),
                summary = metadata.modelName.ifBlank { "AirPods" }
            )
        }
        if (metadata.modelNumber.isNotBlank()) {
            item {
                BasicComponent(
                    title = loc("Model Number", "Modellnummer"),
                    summary = metadata.modelNumber
                )
            }
        }
        if (metadata.serialNumber.isNotBlank()) {
            item {
                BasicComponent(
                    title = loc("Serial Number", "Seriennummer"),
                    summary = metadata.serialNumber
                )
            }
        }
        if (metadata.leftSerialNumber.isNotBlank()) {
            item {
                BasicComponent(
                    title = loc("Left Serial", "Seriennummer (Links)"),
                    summary = metadata.leftSerialNumber
                )
            }
        }
        if (metadata.rightSerialNumber.isNotBlank()) {
            item {
                BasicComponent(
                    title = loc("Right Serial", "Seriennummer (Rechts)"),
                    summary = metadata.rightSerialNumber
                )
            }
        }
    }

    val debugMode = LocalDebugMode.current
    if (debugMode) {
        val liveLogs by AirPodsFirmwareChecker.liveLogs.collectAsState()
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .padding(bottom = 14.dp)
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Live Debug Log (${liveLogs.size})",
                        style = COUITheme.textStyles.bodyL.copy(fontWeight = FontWeight.SemiBold),
                        color = colors.labelPrimary
                    )
                    Button(
                        onClick = { AirPodsFirmwareChecker.clearLogs() }
                    ) {
                        Text("Clear")
                    }
                }
                SelectionContainer {
                    Text(
                        text = if (liveLogs.isEmpty()) "No log entries yet." else liveLogs.joinToString("\n"),
                        style = COUITheme.textStyles.bodyXS.copy(
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            lineHeight = 15.sp
                        ),
                        color = colors.labelSecondary
                    )
                }
            }
        }
    }
}
