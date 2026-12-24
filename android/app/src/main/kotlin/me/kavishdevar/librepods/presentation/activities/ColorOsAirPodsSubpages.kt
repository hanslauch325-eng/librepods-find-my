package me.kavishdevar.librepods.presentation.activities

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.core.bluetooth.aacp.types.ControlCommandIdentifier
import me.kavishdevar.librepods.core.bluetooth.att.ATTHandle
import me.kavishdevar.librepods.core.data.StemAction
import me.kavishdevar.librepods.core.devices.AppleDevice
import me.kavishdevar.librepods.core.devices.ConnectionState
import java.util.Locale

private val SubpageTeal = Color(0xFF00A2C7)

internal const val SUBPAGE_PRESS_AND_HOLD = "press_and_hold"
internal const val SUBPAGE_CALL_CONTROL = "call_control"
internal const val SUBPAGE_MICROPHONE = "microphone"
internal const val SUBPAGE_ACCESSIBILITY = "accessibility"
internal const val SUBPAGE_HEARING_PROTECTION = "hearing_protection"
internal const val SUBPAGE_VERSION_INFO = "version_info"

@Composable
internal fun ColorOsSubpageHost(
    subpage: String,
    device: AppleDevice?,
    isDark: Boolean,
    onBack: () -> Unit
) {
    val isDe = Locale.getDefault().language.equals("de", ignoreCase = true)
    fun loc(en: String, de: String) = if (isDe) de else en

    val title = when (subpage) {
        SUBPAGE_PRESS_AND_HOLD -> loc("Press & Hold", "Drücken & Halten")
        SUBPAGE_CALL_CONTROL -> loc("Call Controls", "Anrufsteuerung")
        SUBPAGE_MICROPHONE -> stringResource(R.string.microphone)
        SUBPAGE_ACCESSIBILITY -> stringResource(R.string.accessibility)
        SUBPAGE_HEARING_PROTECTION -> stringResource(R.string.hearing_protection)
        SUBPAGE_VERSION_INFO -> loc("About & Version", "Info & Version")
        else -> "AirPods"
    }

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            ColorOsBounceScrollColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .statusBarsPadding()
                    .navigationBarsPadding()
                    .padding(horizontal = 16.dp)
            ) {
                Spacer(modifier = Modifier.height(72.dp))

                Text(
                    text = title,
                    fontSize = 30.sp,
                    lineHeight = 36.sp,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onBackground,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = 4.dp)
                )

                Spacer(modifier = Modifier.height(20.dp))

                if (device == null) {
                    ColorOsCard {
                        Text(
                            text = loc("No AirPods connected.", "Keine AirPods verbunden."),
                            fontSize = 15.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(18.dp)
                        )
                    }
                } else {
                    when (subpage) {
                        SUBPAGE_PRESS_AND_HOLD -> PressAndHoldSubpage(device, isDe)
                        SUBPAGE_CALL_CONTROL -> CallControlSubpage(device, isDe)
                        SUBPAGE_MICROPHONE -> MicrophoneSubpage(device)
                        SUBPAGE_ACCESSIBILITY -> AccessibilitySubpage(device, isDark, isDe)
                        SUBPAGE_HEARING_PROTECTION -> HearingProtectionSubpage(device, isDark)
                        SUBPAGE_VERSION_INFO -> VersionInfoSubpage(device, isDe)
                    }
                }

                Spacer(modifier = Modifier.height(28.dp))
            }

            Box(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .fillMaxWidth()
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(
                                MaterialTheme.colorScheme.background,
                                MaterialTheme.colorScheme.background.copy(alpha = 0.92f),
                                Color.Transparent
                            )
                        )
                    )
                    .statusBarsPadding()
                    .padding(start = 12.dp, top = 6.dp, bottom = 14.dp)
            ) {
                ColorOsGlassBackButton(isDark = isDark, onClick = onBack)
            }
        }
    }
}

@Composable
private fun PressAndHoldSubpage(device: AppleDevice, isDe: Boolean) {
    val state by device.state.collectAsState()
    val settings by device.settings.collectAsState()
    val isConnected = device.connectionState.collectAsState().value == ConnectionState.CONNECTED
    val currentByte = state.controlStates[ControlCommandIdentifier.LISTENING_MODE_CONFIGS]
        ?.firstOrNull()?.toInt()?.and(0xFF) ?: 0
    val allowOff = state.controlStates[ControlCommandIdentifier.ALLOW_OFF_OPTION]
        ?.firstOrNull()?.toInt() == 1

    SectionHeader(stringResource(R.string.left))
    ColorOsCard {
        ColorOsRadioRow(
            title = stringResource(R.string.listening_mode),
            selected = settings.leftLongPressAction == StemAction.CYCLE_listening_mode_MODES,
            enabled = isConnected,
            onClick = { device.setLongPressAction("left", StemAction.CYCLE_listening_mode_MODES) }
        )
        SubpageDivider()
        ColorOsRadioRow(
            title = stringResource(R.string.digital_assistant),
            selected = settings.leftLongPressAction == StemAction.DIGITAL_ASSISTANT,
            enabled = isConnected,
            onClick = { device.setLongPressAction("left", StemAction.DIGITAL_ASSISTANT) }
        )
    }

    Spacer(modifier = Modifier.height(16.dp))

    SectionHeader(stringResource(R.string.right))
    ColorOsCard {
        ColorOsRadioRow(
            title = stringResource(R.string.listening_mode),
            selected = settings.rightLongPressAction == StemAction.CYCLE_listening_mode_MODES,
            enabled = isConnected,
            onClick = { device.setLongPressAction("right", StemAction.CYCLE_listening_mode_MODES) }
        )
        SubpageDivider()
        ColorOsRadioRow(
            title = stringResource(R.string.digital_assistant),
            selected = settings.rightLongPressAction == StemAction.DIGITAL_ASSISTANT,
            enabled = isConnected,
            onClick = { device.setLongPressAction("right", StemAction.DIGITAL_ASSISTANT) }
        )
    }

    Spacer(modifier = Modifier.height(16.dp))

    SectionHeader(if (isDe) "Zyklus-Modi" else "Noise Control Cycle")
    ColorOsCard {
        ColorOsRadioRow(
            title = stringResource(R.string.noise_cancellation),
            subtitle = stringResource(R.string.listening_mode_noise_cancellation_description),
            selected = (currentByte and 0x02) != 0,
            enabled = isConnected,
            onClick = { device.toggleListeningMode(0x02) }
        )
        SubpageDivider()
        ColorOsRadioRow(
            title = stringResource(R.string.adaptive),
            subtitle = stringResource(R.string.listening_mode_adaptive_description),
            selected = (currentByte and 0x08) != 0,
            enabled = isConnected,
            onClick = { device.toggleListeningMode(0x08) }
        )
        SubpageDivider()
        ColorOsRadioRow(
            title = stringResource(R.string.transparency),
            subtitle = stringResource(R.string.listening_mode_transparency_description),
            selected = (currentByte and 0x04) != 0,
            enabled = isConnected,
            onClick = { device.toggleListeningMode(0x04) }
        )
        if (allowOff) {
            SubpageDivider()
            ColorOsRadioRow(
                title = stringResource(R.string.off),
                subtitle = stringResource(R.string.listening_mode_off_description),
                selected = (currentByte and 0x01) != 0,
                enabled = isConnected,
                onClick = { device.toggleListeningMode(0x01) }
            )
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
    }

    SectionHeader(stringResource(R.string.mute_unmute))
    ColorOsCard {
        ColorOsRadioRow(
            title = stringResource(R.string.press_once),
            subtitle = if (isDe) "Zweimal drücken beendet den Anruf" else "Press twice ends call",
            selected = !flipped,
            enabled = isConnected,
            onClick = { setFlipped(false) }
        )
        SubpageDivider()
        ColorOsRadioRow(
            title = stringResource(R.string.press_twice),
            subtitle = if (isDe) "Einmal drücken beendet den Anruf" else "Press once ends call",
            selected = flipped,
            enabled = isConnected,
            onClick = { setFlipped(true) }
        )
    }
}

@Composable
private fun MicrophoneSubpage(device: AppleDevice) {
    val state by device.state.collectAsState()
    val isConnected = device.connectionState.collectAsState().value == ConnectionState.CONNECTED
    val selectedMode = state.controlStates[ControlCommandIdentifier.MIC_MODE]?.firstOrNull()?.toInt() ?: 0

    ColorOsCard {
        ColorOsRadioRow(
            title = stringResource(R.string.microphone_automatic),
            selected = selectedMode == 0,
            enabled = isConnected,
            onClick = { device.setControlCommand(ControlCommandIdentifier.MIC_MODE, 0) }
        )
        SubpageDivider()
        ColorOsRadioRow(
            title = stringResource(R.string.microphone_always_right),
            selected = selectedMode == 1,
            enabled = isConnected,
            onClick = { device.setControlCommand(ControlCommandIdentifier.MIC_MODE, 1) }
        )
        SubpageDivider()
        ColorOsRadioRow(
            title = stringResource(R.string.microphone_always_left),
            selected = selectedMode == 2,
            enabled = isConnected,
            onClick = { device.setControlCommand(ControlCommandIdentifier.MIC_MODE, 2) }
        )
    }
}

@Composable
private fun AccessibilitySubpage(device: AppleDevice, isDark: Boolean, isDe: Boolean) {
    val state by device.state.collectAsState()
    val isConnected = device.connectionState.collectAsState().value == ConnectionState.CONNECTED

    val pressSpeed = state.controlStates[ControlCommandIdentifier.DOUBLE_CLICK_INTERVAL]?.firstOrNull()?.toInt() ?: 0
    val holdDuration = state.controlStates[ControlCommandIdentifier.CLICK_HOLD_INTERVAL]?.firstOrNull()?.toInt() ?: 0
    val oneBudAnc = state.controlStates[ControlCommandIdentifier.ONE_BUD_ANC_MODE]?.firstOrNull()?.toInt() == 1
    val volumeSwipe = state.controlStates[ControlCommandIdentifier.VOLUME_SWIPE_MODE]?.firstOrNull()?.toInt() == 1
    val swipeInterval = state.controlStates[ControlCommandIdentifier.VOLUME_SWIPE_INTERVAL]?.firstOrNull()?.toInt() ?: 1
    val chimeRaw = state.controlStates[ControlCommandIdentifier.CHIME_VOLUME]?.firstOrNull()?.toInt()?.and(0xFF) ?: 80
    var chimeSlider by remember(chimeRaw) { mutableFloatStateOf(chimeRaw.coerceIn(20, 100).toFloat()) }

    SectionHeader(stringResource(R.string.press_speed))
    ColorOsCard {
        ColorOsRadioRow(
            title = stringResource(R.string.default_option),
            selected = pressSpeed == 0,
            enabled = isConnected,
            onClick = { device.setControlCommand(ControlCommandIdentifier.DOUBLE_CLICK_INTERVAL, 0.toByte()) }
        )
        SubpageDivider()
        ColorOsRadioRow(
            title = stringResource(R.string.slower),
            selected = pressSpeed == 1,
            enabled = isConnected,
            onClick = { device.setControlCommand(ControlCommandIdentifier.DOUBLE_CLICK_INTERVAL, 1.toByte()) }
        )
        SubpageDivider()
        ColorOsRadioRow(
            title = stringResource(R.string.slowest),
            selected = pressSpeed == 2,
            enabled = isConnected,
            onClick = { device.setControlCommand(ControlCommandIdentifier.DOUBLE_CLICK_INTERVAL, 2.toByte()) }
        )
    }

    Spacer(modifier = Modifier.height(16.dp))

    SectionHeader(stringResource(R.string.press_and_hold_duration))
    ColorOsCard {
        ColorOsRadioRow(
            title = stringResource(R.string.default_option),
            selected = holdDuration == 0,
            enabled = isConnected,
            onClick = { device.setControlCommand(ControlCommandIdentifier.CLICK_HOLD_INTERVAL, 0.toByte()) }
        )
        SubpageDivider()
        ColorOsRadioRow(
            title = stringResource(R.string.slower),
            selected = holdDuration == 1,
            enabled = isConnected,
            onClick = { device.setControlCommand(ControlCommandIdentifier.CLICK_HOLD_INTERVAL, 1.toByte()) }
        )
        SubpageDivider()
        ColorOsRadioRow(
            title = stringResource(R.string.slowest),
            selected = holdDuration == 2,
            enabled = isConnected,
            onClick = { device.setControlCommand(ControlCommandIdentifier.CLICK_HOLD_INTERVAL, 2.toByte()) }
        )
    }

    Spacer(modifier = Modifier.height(16.dp))

    SectionHeader(if (isDe) "Audio & Bedienung" else "Audio & Controls")
    ColorOsCard {
        ColorOsToggleRow(
            title = stringResource(R.string.noise_cancellation_single_airpod),
            subtitle = stringResource(R.string.noise_cancellation_single_airpod_description),
            checked = oneBudAnc,
            enabled = isConnected,
            isDark = isDark,
            onCheckedChange = { device.setControlCommand(ControlCommandIdentifier.ONE_BUD_ANC_MODE, it) }
        )
        SubpageDivider()
        Column(modifier = Modifier.padding(horizontal = 18.dp, vertical = 14.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.tone_volume),
                    fontSize = 16.sp,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = "${(chimeSlider * 1.25f).toInt()}%",
                    fontSize = 13.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Spacer(modifier = Modifier.height(6.dp))
            ColorOs17PillSlider(
                value = chimeSlider,
                onValueChange = { chimeSlider = it },
                onValueChangeFinished = {
                    device.setControlCommand(
                        ControlCommandIdentifier.CHIME_VOLUME,
                        byteArrayOf(chimeSlider.toInt().coerceIn(20, 100).toByte(), 0x50)
                    )
                },
                valueRange = 20f..100f,
                enabled = isConnected,
                isDark = isDark,
                accentColor = SubpageTeal,
                tickFractions = listOf(0f, 0.25f, 0.5f, 0.75f, 1f),
                snapFraction = 0.75f
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text("25%", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text("125%", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        SubpageDivider()
        ColorOsToggleRow(
            title = stringResource(R.string.volume_control),
            subtitle = stringResource(R.string.volume_control_description),
            checked = volumeSwipe,
            enabled = isConnected,
            isDark = isDark,
            onCheckedChange = { device.setControlCommand(ControlCommandIdentifier.VOLUME_SWIPE_MODE, it) }
        )
    }

    if (volumeSwipe) {
        Spacer(modifier = Modifier.height(16.dp))
        SectionHeader(stringResource(R.string.volume_swipe_speed))
        ColorOsCard {
            ColorOsRadioRow(
                title = stringResource(R.string.default_option),
                selected = swipeInterval == 1,
                enabled = isConnected,
                onClick = { device.setControlCommand(ControlCommandIdentifier.VOLUME_SWIPE_INTERVAL, 1.toByte()) }
            )
            SubpageDivider()
            ColorOsRadioRow(
                title = stringResource(R.string.longer),
                selected = swipeInterval == 2,
                enabled = isConnected,
                onClick = { device.setControlCommand(ControlCommandIdentifier.VOLUME_SWIPE_INTERVAL, 2.toByte()) }
            )
            SubpageDivider()
            ColorOsRadioRow(
                title = stringResource(R.string.longest),
                selected = swipeInterval == 3,
                enabled = isConnected,
                onClick = { device.setControlCommand(ControlCommandIdentifier.VOLUME_SWIPE_INTERVAL, 3.toByte()) }
            )
        }
    }
}

@Composable
private fun HearingProtectionSubpage(device: AppleDevice, isDark: Boolean) {
    val state by device.state.collectAsState()
    val isConnected = device.connectionState.collectAsState().value == ConnectionState.CONNECTED
    val scope = rememberCoroutineScope()
    val ppeEnabled = state.controlStates[ControlCommandIdentifier.PPE_TOGGLE_CONFIG]
        ?.firstOrNull()?.toInt() == 1

    ColorOsCard {
        ColorOsToggleRow(
            title = stringResource(R.string.loud_sound_reduction),
            subtitle = stringResource(R.string.loud_sound_reduction_description),
            checked = state.loudSoundReductionEnabled,
            enabled = isConnected,
            isDark = isDark,
            onCheckedChange = { checked ->
                scope.launch(Dispatchers.IO) {
                    runCatching {
                        device.writeATTCharacteristic(
                            ATTHandle.LOUD_SOUND_REDUCTION,
                            byteArrayOf(if (checked) 1.toByte() else 0.toByte())
                        )
                    }
                }
            }
        )
        SubpageDivider()
        ColorOsToggleRow(
            title = stringResource(R.string.ppe),
            subtitle = stringResource(R.string.workspace_use_description),
            checked = ppeEnabled,
            enabled = isConnected,
            isDark = isDark,
            onCheckedChange = { device.setControlCommand(ControlCommandIdentifier.PPE_TOGGLE_CONFIG, it) }
        )
    }
}

@Composable
private fun VersionInfoSubpage(device: AppleDevice, isDe: Boolean) {
    val metadata by device.metadata.collectAsState()
    fun loc(en: String, de: String) = if (isDe) de else en

    SectionHeader(loc("Device", "Gerät"))
    ColorOsCard {
        InfoRow(loc("Model Name", "Modellname"), metadata.modelName.ifBlank { "AirPods" })
        if (metadata.modelNumber.isNotBlank()) {
            SubpageDivider()
            InfoRow(loc("Model Number", "Modellnummer"), metadata.modelNumber)
        }
        if (metadata.serialNumber.isNotBlank()) {
            SubpageDivider()
            InfoRow(loc("Serial Number", "Seriennummer"), metadata.serialNumber)
        }
        if (metadata.leftSerialNumber.isNotBlank()) {
            SubpageDivider()
            InfoRow(loc("Left Serial", "Seriennummer (Links)"), metadata.leftSerialNumber)
        }
        if (metadata.rightSerialNumber.isNotBlank()) {
            SubpageDivider()
            InfoRow(loc("Right Serial", "Seriennummer (Rechts)"), metadata.rightSerialNumber)
        }
    }

    Spacer(modifier = Modifier.height(16.dp))

    SectionHeader(stringResource(R.string.version))
    ColorOsCard {
        if (metadata.version3.isNotBlank()) {
            InfoRow("Firmware (v3)", metadata.version3)
        }
        if (metadata.version1.isNotBlank()) {
            SubpageDivider()
            InfoRow("Version 1", metadata.version1)
        }
        if (metadata.version2.isNotBlank()) {
            SubpageDivider()
            InfoRow("Version 2", metadata.version2)
        }
    }
}

@Composable
internal fun ColorOsNavRow(
    title: String,
    subtitle: String? = null,
    value: String? = null,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 18.dp, vertical = if (subtitle.isNullOrBlank()) 17.dp else 15.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(end = 10.dp)
        ) {
            Text(
                text = title,
                fontSize = 16.sp,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = if (enabled) 1f else 0.38f)
            )
            if (!subtitle.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = subtitle,
                    fontSize = 13.sp,
                    lineHeight = 18.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = if (enabled) 1f else 0.38f)
                )
            }
        }
        if (!value.isNullOrBlank()) {
            Text(
                text = value,
                fontSize = 14.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = if (enabled) 1f else 0.38f)
            )
            Spacer(modifier = Modifier.width(4.dp))
        }
        Icon(
            imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = if (enabled) 1f else 0.38f),
            modifier = Modifier.size(18.dp)
        )
    }
}

@Composable
internal fun ColorOsRadioRow(
    title: String,
    subtitle: String? = null,
    selected: Boolean,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 18.dp, vertical = 16.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(end = 14.dp)
        ) {
            Text(
                text = title,
                fontSize = 16.sp,
                color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (!subtitle.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = subtitle,
                    fontSize = 13.sp,
                    lineHeight = 18.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        if (selected) {
            Box(
                modifier = Modifier
                    .size(22.dp)
                    .clip(CircleShape)
                    .background(SubpageTeal),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Rounded.Check,
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.size(15.dp)
                )
            }
        }
    }
}

@Composable
private fun InfoRow(label: String, value: String) {
    Column(modifier = Modifier.padding(horizontal = 18.dp, vertical = 15.dp)) {
        Text(
            text = label,
            fontSize = 15.sp,
            color = MaterialTheme.colorScheme.onSurface
        )
        Spacer(modifier = Modifier.height(3.dp))
        Text(
            text = value,
            fontSize = 13.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
internal fun SubpageDivider() {
    HorizontalDivider(
        modifier = Modifier.padding(horizontal = 18.dp),
        thickness = 0.5.dp,
        color = MaterialTheme.colorScheme.outlineVariant
    )
}
