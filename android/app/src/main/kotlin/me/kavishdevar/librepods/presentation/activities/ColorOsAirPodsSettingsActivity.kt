package me.kavishdevar.librepods.presentation.activities

import android.bluetooth.BluetoothDevice
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.media.AudioManager
import android.os.Bundle
import android.os.IBinder
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.core.bluetooth.MacAddress
import me.kavishdevar.librepods.core.bluetooth.aacp.types.ControlCommandIdentifier
import me.kavishdevar.librepods.core.bluetooth.att.ATTHandle
import me.kavishdevar.librepods.core.devices.AirPodsModel
import me.kavishdevar.librepods.core.devices.AirPodsSpecs
import me.kavishdevar.librepods.core.devices.AppleDevice
import me.kavishdevar.librepods.core.devices.BaseCapability
import me.kavishdevar.librepods.core.devices.Battery
import me.kavishdevar.librepods.core.devices.BatteryComponent
import me.kavishdevar.librepods.core.devices.BatteryStatus
import me.kavishdevar.librepods.core.devices.ConnectionState
import me.kavishdevar.librepods.services.LibrePodsService
import java.util.Locale

private val ColorOsTeal = Color(0xFF00A2C7)
private val ColorOsRed = Color(0xFFFF4D4F)
private val ColorOsGreen = Color(0xFF34C759)

/**
 * Fallback ColorOS 17 AirPods detail page matching the native AirpodsSettingActivity UI 1:1
 * for ROMs where MyDevices does not ship the CN AirPods plugin (e.g. Global 17.25.30).
 */
class ColorOsAirPodsSettingsActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        val requestedMac = intent.getStringExtra("address")?.uppercase()
        val initialSubpage = intent.getStringExtra("subpage")?.takeIf { it.isNotBlank() }

        setContent {
            val dark = isSystemInDarkTheme()
            val colorScheme = if (dark) {
                darkColorScheme(
                    background = Color(0xFF0D0D0F),
                    surface = Color(0xFF1C1C1F),
                    surfaceVariant = Color(0xFF2E2E32),
                    primary = ColorOsTeal,
                    onPrimary = Color.White,
                    onBackground = Color(0xFFF5F5F7),
                    onSurface = Color(0xFFF5F5F7),
                    onSurfaceVariant = Color(0xFF94949A),
                    outlineVariant = Color(0xFF2E2E32)
                )
            } else {
                lightColorScheme(
                    background = Color(0xFFF2F3F5),
                    surface = Color(0xFFFFFFFF),
                    surfaceVariant = Color(0xFFE5E6EA),
                    primary = ColorOsTeal,
                    onPrimary = Color.White,
                    onBackground = Color(0xFF181818),
                    onSurface = Color(0xFF181818),
                    onSurfaceVariant = Color(0xFF777A80),
                    outlineVariant = Color(0xFFEAECEF)
                )
            }

            MaterialTheme(colorScheme = colorScheme) {
                ColorOsAirPodsSettingsScreen(
                    requestedMac = requestedMac,
                    initialSubpage = initialSubpage,
                    isDark = dark,
                    onBack = { finish() },
                    onOpenSpatialAudio = { openColorOsSpatialAudio() }
                )
            }
        }
    }

    private fun openColorOsSpatialAudio() {
        val spatialIntent = Intent("oplus.intent.action.settings.SPATIAL_AUDIO_MAIN")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (runCatching { startActivity(spatialIntent) }.isSuccess) return

        Thread {
            val started = runCatching {
                Runtime.getRuntime()
                    .exec(arrayOf("su", "-c", "am start -a oplus.intent.action.settings.SPATIAL_AUDIO_MAIN"))
                    .waitFor() == 0
            }.getOrDefault(false)
            if (!started) {
                runOnUiThread {
                    runCatching {
                        startActivity(
                            Intent(Settings.ACTION_SOUND_SETTINGS)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        )
                    }
                }
            }
        }.start()
    }
}

@Composable
private fun ColorOsAirPodsSettingsScreen(
    requestedMac: String?,
    initialSubpage: String?,
    isDark: Boolean,
    onBack: () -> Unit,
    onOpenSpatialAudio: () -> Unit
) {
    val context = LocalContext.current
    val serviceState = remember { mutableStateOf(LibrePodsService.instance) }
    var activeSubpage by remember(initialSubpage) { mutableStateOf(initialSubpage) }

    DisposableEffect(context) {
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                serviceState.value = (binder as? LibrePodsService.LocalBinder)?.getService()
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                serviceState.value = null
            }
        }
        val intent = Intent(context, LibrePodsService::class.java)
        runCatching { context.startForegroundService(intent) }
        context.bindService(intent, connection, Context.BIND_AUTO_CREATE)
        onDispose {
            runCatching { context.unbindService(connection) }
        }
    }

    val devicesFlow = remember(serviceState.value) {
        serviceState.value?.devices ?: MutableStateFlow(emptyMap())
    }
    val devices by devicesFlow.collectAsState()

    val device = (requestedMac?.let { devices[MacAddress(it)] as? AppleDevice }
        ?: devices.values.filterIsInstance<AppleDevice>()
            .firstOrNull { it.connectionState.value == ConnectionState.CONNECTED }
        ?: devices.values.filterIsInstance<AppleDevice>().firstOrNull())

    val currentSubpage = activeSubpage
    androidx.activity.compose.BackHandler(enabled = currentSubpage != null && initialSubpage == null) {
        activeSubpage = null
    }
    if (currentSubpage != null) {
        ColorOsSubpageHost(
            subpage = currentSubpage,
            device = device,
            isDark = isDark,
            onBack = {
                if (initialSubpage != null) onBack() else activeSubpage = null
            }
        )
        return
    }

    val state = device?.state?.collectAsState()?.value
    val metadata = device?.metadata?.collectAsState()?.value
    val connectionState = device?.connectionState?.collectAsState()?.value ?: ConnectionState.DISCONNECTED
    val isConnected = connectionState == ConnectionState.CONNECTED

    val spec = metadata?.let { AirPodsSpecs.getSpec(it.model) }
    val initialTitle = metadata?.name?.ifBlank { null }
        ?: runCatching { device?.bluetoothDevice?.alias?.takeIf { !it.isNullOrBlank() } }.getOrNull()
        ?: spec?.name
        ?: "AirPods"
    var customTitle by remember(initialTitle) { mutableStateOf(initialTitle) }

    var showRenameDialog by remember { mutableStateOf(false) }
    var renameText by remember { mutableStateOf(customTitle) }
    var showUnpairDialog by remember { mutableStateOf(false) }

    val batteries = state?.battery?.associateBy { it.component }.orEmpty()
    val left = batteries[BatteryComponent.LEFT]
    val right = batteries[BatteryComponent.RIGHT]
    val case = batteries[BatteryComponent.CASE]
    fun validLevel(b: Battery?) =
        b?.takeIf { it.level in 1..100 && it.status != BatteryStatus.DISCONNECTED }?.level
    val leftLevel = validLevel(left)
    val rightLevel = validLevel(right)
    val caseLevel = validLevel(case)
    val hasAnyBattery = leftLevel != null || rightLevel != null || caseLevel != null

    val settings = device?.settings?.collectAsState()?.value
    val scope = rememberCoroutineScope()
    val isDe = Locale.getDefault().language.equals("de", ignoreCase = true)
    fun loc(en: String, de: String) = if (isDe) de else en

    val listeningMode = state?.controlStates?.get(ControlCommandIdentifier.LISTENING_MODE)
        ?.firstOrNull()?.toInt()?.and(0xFF) ?: 2
    val adaptiveStrengthRaw = state?.controlStates?.get(ControlCommandIdentifier.AUTO_ANC_STRENGTH)
        ?.firstOrNull()?.toInt()?.and(0xFF) ?: 50
    var adaptiveSlider by remember(adaptiveStrengthRaw) {
        mutableFloatStateOf((100 - adaptiveStrengthRaw).coerceIn(0, 100).toFloat())
    }
    val earDetectionEnabled = state?.controlStates?.get(ControlCommandIdentifier.EAR_DETECTION_CONFIG)
        ?.firstOrNull()?.toInt() != 2
    val conversationAwarenessEnabled = state?.controlStates?.get(ControlCommandIdentifier.CONVERSATION_DETECT_CONFIG)
        ?.firstOrNull()?.toInt() == 1
    val adaptiveVolumeEnabled = state?.controlStates?.get(ControlCommandIdentifier.ADAPTIVE_VOLUME_CONFIG)
        ?.firstOrNull()?.toInt() == 1
    val loudSoundReductionEnabled = state?.loudSoundReductionEnabled == true
    val smartRoutingEnabled = state?.controlStates?.get(ControlCommandIdentifier.SMART_ROUTING_MODE)
        ?.firstOrNull()?.toInt() == 1
    val sleepDetectionEnabled = state?.controlStates?.get(ControlCommandIdentifier.SLEEP_DETECTION_CONFIG)
        ?.firstOrNull()?.toInt() == 1
    val optimizedChargingEnabled = state?.controlStates?.get(ControlCommandIdentifier.DYNAMIC_END_OF_CHARGE)
        ?.firstOrNull()?.toInt() == 1
    val allowOffEnabled = state?.controlStates?.get(ControlCommandIdentifier.ALLOW_OFF_OPTION)
        ?.firstOrNull()?.toInt() == 1

    val caps = spec?.baseCapabilities.orEmpty()
    val supportsConversationAwareness = BaseCapability.CONVERSATION_AWARENESS in caps
    val supportsAdaptiveAudio = BaseCapability.ADAPTIVE_AUDIO in caps
    val supportsAdaptiveVolume = BaseCapability.ADAPTIVE_VOLUME in caps
    val supportsLoudSoundReduction = BaseCapability.LOUD_SOUND_REDUCTION in caps
    val supportsSleepDetection = BaseCapability.SLEEP_DETECTION in caps
    val supportsListeningMode = spec == null || BaseCapability.LISTENING_MODE in caps

    var volSyncChecked by remember(device?.macAddress) {
        mutableStateOf(readAbsoluteVolumeOn(device?.bluetoothDevice))
    }

    val activeMac = device?.macAddress?.value ?: requestedMac
    var resumeTick by remember { mutableIntStateOf(0) }
    var spatialLabel by remember(activeMac) {
        mutableStateOf(readSpatialAudioLabel(context, activeMac, allowRootFallback = false))
    }
    LaunchedEffect(activeMac, resumeTick) {
        spatialLabel = withContext(Dispatchers.IO) {
            readSpatialAudioLabel(context, activeMac, allowRootFallback = true)
        }
    }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, activeMac) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                resumeTick++
                volSyncChecked = readAbsoluteVolumeOn(device?.bluetoothDevice)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    if (showRenameDialog && device != null) {
        AlertDialog(
            onDismissRequest = { showRenameDialog = false },
            title = { Text(stringResource(R.string.coloros_rename_title)) },
            text = {
                OutlinedTextField(
                    value = renameText,
                    onValueChange = { renameText = it },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    val trimmed = renameText.trim()
                    if (trimmed.isNotEmpty()) {
                        runCatching {
                            BluetoothDevice::class.java
                                .getMethod("setAlias", String::class.java)
                                .invoke(device.bluetoothDevice, trimmed)
                        }
                        customTitle = trimmed
                    }
                    showRenameDialog = false
                }) {
                    Text(stringResource(android.R.string.ok))
                }
            },
            dismissButton = {
                TextButton(onClick = { showRenameDialog = false }) {
                    Text(stringResource(android.R.string.cancel))
                }
            }
        )
    }

    if (showUnpairDialog && device != null) {
        AlertDialog(
            onDismissRequest = { showUnpairDialog = false },
            title = { Text(stringResource(R.string.coloros_unpair_confirm_title)) },
            text = { Text(stringResource(R.string.coloros_unpair_confirm_msg)) },
            confirmButton = {
                TextButton(onClick = {
                    runCatching {
                        BluetoothDevice::class.java
                            .getMethod("removeBond")
                            .invoke(device.bluetoothDevice)
                    }
                    showUnpairDialog = false
                    onBack()
                }) {
                    Text(stringResource(R.string.coloros_unpair), color = ColorOsRed)
                }
            },
            dismissButton = {
                TextButton(onClick = { showUnpairDialog = false }) {
                    Text(stringResource(android.R.string.cancel))
                }
            }
        )
    }

    val scrollState = rememberScrollState()
    val collapsedTitleAlpha by animateFloatAsState(
        targetValue = if (scrollState.value > 110) 1f else 0f,
        animationSpec = tween(durationMillis = 160),
        label = "collapsedTitleAlpha"
    )

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            ColorOsBounceScrollColumn(
                scrollState = scrollState,
                modifier = Modifier
                    .fillMaxSize()
                    .statusBarsPadding()
                    .navigationBarsPadding()
                    .padding(horizontal = 16.dp)
            ) {
                // Space reserved for the pinned ColorOS 17 floating back button
                Spacer(modifier = Modifier.height(72.dp))

                // Large clickable ColorOS page title (tap to rename)
            Text(
                text = customTitle,
                fontSize = 30.sp,
                lineHeight = 36.sp,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onBackground,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .padding(horizontal = 4.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .clickable(enabled = device != null) {
                        renameText = customTitle
                        showRenameDialog = true
                    }
            )

            // Compact left-aligned battery row directly under title (Case / L / R)
            if (hasAnyBattery) {
                Spacer(modifier = Modifier.height(8.dp))
                Row(
                    modifier = Modifier.padding(horizontal = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    CompactBatteryItem(
                        badge = "C",
                        level = caseLevel,
                        charging = case?.status == BatteryStatus.CHARGING || case?.status == BatteryStatus.OPTIMIZED_CHARGING
                    )
                    CompactBatteryItem(
                        badge = "L",
                        level = leftLevel,
                        charging = left?.status == BatteryStatus.CHARGING || left?.status == BatteryStatus.OPTIMIZED_CHARGING
                    )
                    CompactBatteryItem(
                        badge = "R",
                        level = rightLevel,
                        charging = right?.status == BatteryStatus.CHARGING || right?.status == BatteryStatus.OPTIMIZED_CHARGING
                    )
                }
            }

            Spacer(modifier = Modifier.height(12.dp))

            // Hero artwork: exact ColorOS 17 AirPods Pro 3 poster (falls back to spec art for other models)
            val activeSpec = spec ?: AirPodsSpecs.getSpec(AirPodsModel.AIRPODS_PRO_3)
            val isPro3 = device == null || device.metadata.value.model == AirPodsModel.AIRPODS_PRO_3
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(228.dp),
                contentAlignment = Alignment.Center
            ) {
                if (isPro3) {
                    Image(
                        painter = painterResource(id = R.drawable.img_airpods_pro_3_detail),
                        contentDescription = customTitle,
                        modifier = Modifier.size(220.dp),
                        contentScale = ContentScale.Fit
                    )
                } else {
                    val caseRes = activeSpec.caseImageRes
                    if (caseRes != null) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterHorizontally)
                        ) {
                            Image(
                                painter = painterResource(id = caseRes),
                                contentDescription = customTitle,
                                modifier = Modifier.size(156.dp),
                                contentScale = ContentScale.Fit
                            )
                            Image(
                                painter = painterResource(id = activeSpec.primaryImageRes),
                                contentDescription = customTitle,
                                modifier = Modifier.size(144.dp),
                                contentScale = ContentScale.Fit
                            )
                        }
                    } else {
                        Image(
                            painter = painterResource(id = activeSpec.primaryImageRes),
                            contentDescription = customTitle,
                            modifier = Modifier.size(196.dp),
                            contentScale = ContentScale.Fit
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(14.dp))

            // Prominent ColorOS 17 Connect pill button when AirPods are disconnected
            if (device != null && !isConnected) {
                Button(
                    onClick = { device.connect() },
                    shape = RoundedCornerShape(24.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = ColorOsTeal,
                        contentColor = Color.White
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 36.dp)
                        .height(46.dp)
                        .colorOsContourGlow(
                            cornerRadius = 23.dp,
                            isDark = isDark,
                            ambientBorderAlpha = 0.14f,
                            glowColor = Color(0xFFD6F7FF)
                        )
                ) {
                    Text(
                        text = stringResource(R.string.connect),
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Medium
                    )
                }
                Spacer(modifier = Modifier.height(16.dp))
            }

            // Floating 3 circular Noise Control buttons (Noise cancellation | Adaptive | Transparency)
            if (device != null && supportsListeningMode) {
                val modes = listOf(
                    Triple(2, stringResource(R.string.noise_cancellation), R.drawable.ic_noise_cancellation),
                    Triple(4, stringResource(R.string.adaptive), R.drawable.ic_adaptive),
                    Triple(3, stringResource(R.string.transparency), R.drawable.ic_transparency)
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 8.dp),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.Top
                ) {
                    for ((modeValue, modeLabel, iconRes) in modes) {
                        val selected = listeningMode == modeValue
                        val btnInteraction = remember { MutableInteractionSource() }
                        val btnPressed by btnInteraction.collectIsPressedAsState()
                        val btnScale by animateFloatAsState(
                            targetValue = if (btnPressed && isConnected) 0.91f else 1f,
                            animationSpec = spring(
                                dampingRatio = Spring.DampingRatioMediumBouncy,
                                stiffness = Spring.StiffnessMedium
                            ),
                            label = "ancCircleBounce"
                        )
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(14.dp))
                                .clickable(
                                    interactionSource = btnInteraction,
                                    indication = null,
                                    enabled = isConnected
                                ) {
                                    device.setControlCommand(ControlCommandIdentifier.LISTENING_MODE, modeValue)
                                }
                                .padding(vertical = 4.dp, horizontal = 4.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(58.dp)
                                    .graphicsLayer {
                                        scaleX = btnScale
                                        scaleY = btnScale
                                        alpha = if (isConnected) 1f else 0.42f
                                    }
                                    .clip(CircleShape)
                                    .background(
                                        if (selected) ColorOsTeal
                                        else MaterialTheme.colorScheme.surfaceVariant
                                    )
                                    .colorOsContourGlow(
                                        cornerRadius = 29.dp,
                                        isDark = isDark,
                                        ambientBorderAlpha = if (selected) 0.22f else 0.10f,
                                        glowColor = if (selected) Color(0xFFD6F7FF) else Color.White,
                                        enabled = isConnected
                                    ),
                                contentAlignment = Alignment.Center
                            ) {
                                Image(
                                    painter = painterResource(id = iconRes),
                                    contentDescription = modeLabel,
                                    modifier = Modifier.size(26.dp),
                                    colorFilter = ColorFilter.tint(
                                        if (selected) Color.White
                                        else if (isDark) Color(0xFFD0D0D5)
                                        else Color(0xFF5A5D63)
                                    )
                                )
                            }
                            Spacer(modifier = Modifier.height(10.dp))
                            Text(
                                text = modeLabel,
                                fontSize = 12.sp,
                                lineHeight = 15.sp,
                                fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
                                color = if (selected) MaterialTheme.colorScheme.onBackground else MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                textAlign = TextAlign.Center
                            )
                        }
                    }
                }
                Spacer(modifier = Modifier.height(12.dp))

                // Inline Adaptive Audio Strength ColorOS 17 Pill Slider directly below the 3 circles
                if (supportsAdaptiveAudio && listeningMode == 4) {
                    ColorOsCard {
                        Column(modifier = Modifier.padding(horizontal = 18.dp, vertical = 14.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = loc("Adaptive Audio", "Adaptives Audio"),
                                    fontSize = 15.sp,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Text(
                                    text = "${adaptiveSlider.toInt()}%",
                                    fontSize = 13.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Spacer(modifier = Modifier.height(4.dp))
                            ColorOs17PillSlider(
                                value = adaptiveSlider,
                                onValueChange = { adaptiveSlider = it },
                                onValueChangeFinished = {
                                    device.setControlCommand(
                                        ControlCommandIdentifier.AUTO_ANC_STRENGTH,
                                        (100 - adaptiveSlider.toInt()).coerceIn(0, 100)
                                    )
                                },
                                valueRange = 0f..100f,
                                enabled = isConnected,
                                isDark = isDark,
                                accentColor = ColorOsTeal,
                                tickFractions = listOf(0f, 0.25f, 0.5f, 0.75f, 1f)
                            )
                        }
                    }
                    Spacer(modifier = Modifier.height(16.dp))
                } else {
                    Spacer(modifier = Modifier.height(6.dp))
                }
            }

            // Audio effects section
            SectionHeader(stringResource(R.string.coloros_audio_effects))
            ColorOsCard {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(onClick = onOpenSpatialAudio)
                        .padding(horizontal = 18.dp, vertical = 18.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = stringResource(R.string.coloros_spatial_audio),
                        fontSize = 16.sp,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f)
                    )
                    Text(
                        text = spatialLabel,
                        fontSize = 14.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }

            Spacer(modifier = Modifier.height(18.dp))

            // 2. Earbud settings (In-ear detection, Conversation awareness) — 1:1 native ColorOS 17 order
            if (device != null) {
                val featMac = device.macAddress.value
                var hqTwoWayAudio by remember {
                    mutableStateOf(
                        runCatching {
                            val p = me.kavishdevar.librepods.data.xposed.XposedRemotePrefProvider.create()
                            p.getBoolean(me.kavishdevar.librepods.audio.virtualmic.VirtualMicPrefs.KEY_ENABLED, false) &&
                                p.getBoolean(me.kavishdevar.librepods.audio.virtualmic.VirtualMicPrefs.KEY_SPOOF_CALL_MODE, false)
                        }.getOrDefault(false)
                    )
                }
                SectionHeader(stringResource(R.string.coloros_earbud_settings))
                ColorOsCard {
                    ColorOsToggleRow(
                        title = stringResource(R.string.ear_detection),
                        subtitle = stringResource(R.string.coloros_in_ear_desc),
                        checked = earDetectionEnabled,
                        enabled = isConnected,
                        isDark = isDark,
                        onCheckedChange = { checked ->
                            device.setControlCommand(ControlCommandIdentifier.EAR_DETECTION_CONFIG, checked)
                            device.updateSettings { it.copy(earDetectionEnabled = checked) }
                        }
                    )
                    if (supportsConversationAwareness) {
                        HorizontalDivider(
                            modifier = Modifier.padding(horizontal = 18.dp),
                            thickness = 0.5.dp,
                            color = MaterialTheme.colorScheme.outlineVariant
                        )
                        ColorOsToggleRow(
                            title = stringResource(R.string.conversation_awareness),
                            subtitle = stringResource(R.string.conversation_awareness_description),
                            checked = conversationAwarenessEnabled,
                            enabled = isConnected,
                            isDark = isDark,
                            onCheckedChange = { checked ->
                                device.setControlCommand(ControlCommandIdentifier.CONVERSATION_DETECT_CONFIG, checked)
                            }
                        )
                    }
                }
                Spacer(modifier = Modifier.height(16.dp))

                // 3. Hearing Health (Hearing Protection, Hearing Aid)
                SectionHeader(loc("Hearing Health", "Hörgesundheit"))
                ColorOsCard {
                    ColorOsNavRow(
                        title = stringResource(R.string.hearing_protection),
                        enabled = isConnected,
                        onClick = { activeSubpage = SUBPAGE_HEARING_PROTECTION }
                    )
                    HorizontalDivider(
                        modifier = Modifier.padding(horizontal = 18.dp),
                        thickness = 0.5.dp,
                        color = MaterialTheme.colorScheme.outlineVariant
                    )
                    ColorOsNavRow(
                        title = loc("Hearing Aid", "Hörhilfe"),
                        enabled = isConnected,
                        onClick = { ColorOsFeatureActivity.launch(context, ColorOsFeatureActivity.FEATURE_HEARING_AID, featMac) }
                    )
                }
                Spacer(modifier = Modifier.height(14.dp))

                // 4. Recorder & Heart Rate
                ColorOsCard {
                    ColorOsNavRow(
                        title = loc("Recorder", "Aufnahme"),
                        subtitle = loc(
                            "Use AirPods high-quality microphone to record audio.",
                            "Hochwertiges AirPods-Mikrofon für Audioaufnahmen nutzen."
                        ),
                        enabled = isConnected,
                        onClick = { ColorOsFeatureActivity.launch(context, ColorOsFeatureActivity.FEATURE_RECORDINGS, featMac) }
                    )
                    HorizontalDivider(
                        modifier = Modifier.padding(horizontal = 18.dp),
                        thickness = 0.5.dp,
                        color = MaterialTheme.colorScheme.outlineVariant
                    )
                    ColorOsNavRow(
                        title = loc("Heart Rate", "Herzfrequenz"),
                        enabled = isConnected,
                        onClick = { ColorOsFeatureActivity.launch(context, ColorOsFeatureActivity.FEATURE_HEART_RATE, featMac) }
                    )
                }
                Spacer(modifier = Modifier.height(16.dp))

                // 5. Press and Hold AirPods (Press & Hold, Call Controls)
                SectionHeader(loc("Press and Hold AirPods", "AirPods drücken & halten"))
                ColorOsCard {
                    ColorOsNavRow(
                        title = loc("Press & Hold", "Drücken & Halten"),
                        enabled = isConnected,
                        onClick = { activeSubpage = SUBPAGE_PRESS_AND_HOLD }
                    )
                    HorizontalDivider(
                        modifier = Modifier.padding(horizontal = 18.dp),
                        thickness = 0.5.dp,
                        color = MaterialTheme.colorScheme.outlineVariant
                    )
                    ColorOsNavRow(
                        title = loc("Call Controls", "Anrufsteuerung"),
                        enabled = isConnected,
                        onClick = { activeSubpage = SUBPAGE_CALL_CONTROL }
                    )
                }
                Spacer(modifier = Modifier.height(16.dp))

                // 6. Audio (Personalized Volume, Pause media during conversations, Loud Sound Reduction, Equalizer)
                SectionHeader(loc("Audio", "Audio"))
                ColorOsCard {
                    if (supportsAdaptiveVolume) {
                        ColorOsToggleRow(
                            title = loc("Personalized Volume", "Personalisierte Lautstärke"),
                            subtitle = loc(
                                "Adjusts the volume of media in response to your environment.",
                                "Passt die Medienlautstärke an deine Umgebung an."
                            ),
                            checked = adaptiveVolumeEnabled,
                            enabled = isConnected,
                            isDark = isDark,
                            onCheckedChange = { checked ->
                                device.setControlCommand(ControlCommandIdentifier.ADAPTIVE_VOLUME_CONFIG, checked)
                            }
                        )
                        HorizontalDivider(
                            modifier = Modifier.padding(horizontal = 18.dp),
                            thickness = 0.5.dp,
                            color = MaterialTheme.colorScheme.outlineVariant
                        )
                    }
                    if (supportsConversationAwareness) {
                        ColorOsToggleRow(
                            title = loc("Pause media during conversations", "Medien bei Gespräch pausieren"),
                            subtitle = loc(
                                "Stops playback as soon as Conversation Awareness detects you talking, and resumes it when the conversation ends.",
                                "Pausiert die Wiedergabe, sobald Konversationserkennung Sprache erkennt, und setzt sie danach fort."
                            ),
                            checked = settings?.conversationAwarenessPauseMusicEnabled == true,
                            enabled = isConnected && conversationAwarenessEnabled,
                            isDark = isDark,
                            onCheckedChange = { checked ->
                                device.updateSettings { it.copy(conversationAwarenessPauseMusicEnabled = checked) }
                            }
                        )
                        HorizontalDivider(
                            modifier = Modifier.padding(horizontal = 18.dp),
                            thickness = 0.5.dp,
                            color = MaterialTheme.colorScheme.outlineVariant
                        )
                    }
                    if (supportsLoudSoundReduction) {
                        ColorOsToggleRow(
                            title = stringResource(R.string.loud_sound_reduction),
                            subtitle = stringResource(R.string.loud_sound_reduction_description),
                            checked = loudSoundReductionEnabled,
                            enabled = isConnected,
                            isDark = isDark,
                            onCheckedChange = { checked ->
                                scope.launch(Dispatchers.IO) {
                                    runCatching {
                                        device.writeATTCharacteristic(
                                            ATTHandle.LOUD_SOUND_REDUCTION,
                                            byteArrayOf(if (checked) 0x01.toByte() else 0x00.toByte())
                                        )
                                    }
                                }
                            }
                        )
                        HorizontalDivider(
                            modifier = Modifier.padding(horizontal = 18.dp),
                            thickness = 0.5.dp,
                            color = MaterialTheme.colorScheme.outlineVariant
                        )
                    }
                    ColorOsNavRow(
                        title = loc("Equalizer", "Equalizer"),
                        enabled = isConnected,
                        onClick = { ColorOsFeatureActivity.launch(context, ColorOsFeatureActivity.FEATURE_EQUALIZER, featMac) }
                    )
                }
                Spacer(modifier = Modifier.height(14.dp))

                // 7. Connection & Microphone
                val localUiPrefs = remember(context) {
                    context.applicationContext.getSharedPreferences("librepods_coloros_ui", Context.MODE_PRIVATE)
                }
                val smartRoutingKey = "smart_routing_${device.macAddress.value.uppercase()}"
                val liveSmartByte = state?.controlStates?.get(ControlCommandIdentifier.SMART_ROUTING_MODE)?.firstOrNull()
                var smartRoutingUi by remember(smartRoutingKey) {
                    mutableStateOf(localUiPrefs.getBoolean(smartRoutingKey, smartRoutingEnabled))
                }
                LaunchedEffect(liveSmartByte) {
                    if (liveSmartByte != null) {
                        val on = liveSmartByte == 0x01.toByte()
                        smartRoutingUi = on
                        localUiPrefs.edit().putBoolean(smartRoutingKey, on).apply()
                    }
                }
                ColorOsCard {
                    ColorOsToggleRow(
                        title = loc("Connect to this device automatically", "Automatisch mit diesem Gerät verbinden"),
                        subtitle = loc(
                            "AirPods will try to connect to this device automatically.",
                            "AirPods versuchen automatisch, sich mit diesem Gerät zu verbinden."
                        ),
                        checked = smartRoutingUi,
                        enabled = true,
                        isDark = isDark,
                        onCheckedChange = { checked ->
                            smartRoutingUi = checked
                            localUiPrefs.edit().putBoolean(smartRoutingKey, checked).apply()
                            if (isConnected) {
                                device.setControlCommand(ControlCommandIdentifier.SMART_ROUTING_MODE, checked)
                            }
                        }
                    )
                    HorizontalDivider(
                        modifier = Modifier.padding(horizontal = 18.dp),
                        thickness = 0.5.dp,
                        color = MaterialTheme.colorScheme.outlineVariant
                    )
                    ColorOsToggleRow(
                        title = loc("Disconnect AirPods when not wearing", "AirPods trennen, wenn nicht getragen"),
                        subtitle = loc(
                            "Disconnects audio after removing AirPods from your ears.",
                            "Trennt die Audiowiedergabe nach dem Herausnehmen aus den Ohren."
                        ),
                        checked = settings?.disconnectWhenNotWearing == true,
                        enabled = true,
                        isDark = isDark,
                        onCheckedChange = { checked ->
                            device.updateSettings { it.copy(disconnectWhenNotWearing = checked) }
                        }
                    )
                    HorizontalDivider(
                        modifier = Modifier.padding(horizontal = 18.dp),
                        thickness = 0.5.dp,
                        color = MaterialTheme.colorScheme.outlineVariant
                    )
                    ColorOsNavRow(
                        title = loc("Microphone Mode", "Mikrofonmodus"),
                        enabled = isConnected,
                        onClick = { activeSubpage = SUBPAGE_MICROPHONE }
                    )
                    HorizontalDivider(
                        modifier = Modifier.padding(horizontal = 18.dp),
                        thickness = 0.5.dp,
                        color = MaterialTheme.colorScheme.outlineVariant
                    )
                    ColorOsToggleRow(
                        title = loc("High quality two way audio", "Hochwertiges Zwei-Wege-Audio"),
                        subtitle = loc(
                            "Uses AirPods AAC-ELD mic instead of low-quality Bluetooth SCO.",
                            "Nutzt das AirPods AAC-ELD-Mikrofon statt Bluetooth SCO."
                        ),
                        checked = hqTwoWayAudio,
                        enabled = isConnected,
                        isDark = isDark,
                        onCheckedChange = { checked ->
                            hqTwoWayAudio = checked
                            runCatching {
                                val p = me.kavishdevar.librepods.data.xposed.XposedRemotePrefProvider.create()
                                p.putBoolean(me.kavishdevar.librepods.audio.virtualmic.VirtualMicPrefs.KEY_ENABLED, checked)
                                p.putBoolean(me.kavishdevar.librepods.audio.virtualmic.VirtualMicPrefs.KEY_SPOOF_CALL_MODE, checked)
                            }
                        }
                    )
                }
                Spacer(modifier = Modifier.height(14.dp))

                // 8. Sleep & Head Gestures
                ColorOsCard {
                    if (supportsSleepDetection) {
                        ColorOsToggleRow(
                            title = loc("Pause media when falling asleep", "Medien beim Einschlafen pausieren"),
                            subtitle = null,
                            checked = sleepDetectionEnabled,
                            enabled = isConnected,
                            isDark = isDark,
                            onCheckedChange = { checked ->
                                device.setControlCommand(ControlCommandIdentifier.SLEEP_DETECTION_CONFIG, checked)
                            }
                        )
                        HorizontalDivider(
                            modifier = Modifier.padding(horizontal = 18.dp),
                            thickness = 0.5.dp,
                            color = MaterialTheme.colorScheme.outlineVariant
                        )
                    }
                    ColorOsNavRow(
                        title = loc("Head Gestures", "Kopfgesten"),
                        enabled = isConnected,
                        onClick = { ColorOsFeatureActivity.launch(context, ColorOsFeatureActivity.FEATURE_HEAD_TRACKING, featMac) }
                    )
                }
                Spacer(modifier = Modifier.height(14.dp))

                // 9. Optimized Charge Limit, Accessibility, Customize Transparency Mode, Off Listening Mode
                ColorOsCard {
                    ColorOsToggleRow(
                        title = loc("Optimized Charge Limit", "Optimiertes Ladelimit"),
                        subtitle = loc(
                            "Learns from your daily charging routine to preserve battery lifespan.",
                            "Lernt aus deinem Ladeverhalten, um die Akkulebensdauer zu schonen."
                        ),
                        checked = optimizedChargingEnabled,
                        enabled = isConnected,
                        isDark = isDark,
                        onCheckedChange = { checked ->
                            device.setControlCommand(ControlCommandIdentifier.DYNAMIC_END_OF_CHARGE, checked)
                        }
                    )
                    HorizontalDivider(
                        modifier = Modifier.padding(horizontal = 18.dp),
                        thickness = 0.5.dp,
                        color = MaterialTheme.colorScheme.outlineVariant
                    )
                    ColorOsNavRow(
                        title = stringResource(R.string.accessibility),
                        enabled = isConnected,
                        onClick = { activeSubpage = SUBPAGE_ACCESSIBILITY }
                    )
                    HorizontalDivider(
                        modifier = Modifier.padding(horizontal = 18.dp),
                        thickness = 0.5.dp,
                        color = MaterialTheme.colorScheme.outlineVariant
                    )
                    ColorOsNavRow(
                        title = loc("Customize Transparency Mode", "Transparenzmodus anpassen"),
                        enabled = isConnected,
                        onClick = { ColorOsFeatureActivity.launch(context, ColorOsFeatureActivity.FEATURE_TRANSPARENCY, featMac) }
                    )
                    if (supportsLoudSoundReduction) {
                        HorizontalDivider(
                            modifier = Modifier.padding(horizontal = 18.dp),
                            thickness = 0.5.dp,
                            color = MaterialTheme.colorScheme.outlineVariant
                        )
                        ColorOsToggleRow(
                            title = stringResource(R.string.off_listening_mode),
                            subtitle = stringResource(R.string.off_listening_mode_description),
                            checked = allowOffEnabled,
                            enabled = isConnected,
                            isDark = isDark,
                            onCheckedChange = { checked ->
                                device.setControlCommand(ControlCommandIdentifier.ALLOW_OFF_OPTION, checked)
                            }
                        )
                    }
                }
                Spacer(modifier = Modifier.height(14.dp))

                // 10. Find My & About & Version
                ColorOsCard {
                    ColorOsNavRow(
                        title = loc("Find My", "Wo ist?"),
                        onClick = { ColorOsFeatureActivity.launch(context, ColorOsFeatureActivity.FEATURE_FIND_MY, featMac) }
                    )
                    HorizontalDivider(
                        modifier = Modifier.padding(horizontal = 18.dp),
                        thickness = 0.5.dp,
                        color = MaterialTheme.colorScheme.outlineVariant
                    )
                    ColorOsNavRow(
                        title = loc("About & Version", "Info & Version"),
                        onClick = { activeSubpage = SUBPAGE_VERSION_INFO }
                    )
                }
                Spacer(modifier = Modifier.height(14.dp))
            }

            // Device volume sync card
            if (device != null) {
                ColorOsCard {
                    ColorOsToggleRow(
                        title = stringResource(R.string.coloros_vol_sync),
                        subtitle = stringResource(R.string.coloros_vol_sync_desc),
                        checked = volSyncChecked,
                        enabled = true,
                        isDark = isDark,
                        onCheckedChange = { checked ->
                            volSyncChecked = checked
                            writeAbsoluteVolumeOn(device.bluetoothDevice, checked)
                        }
                    )
                }
                Spacer(modifier = Modifier.height(14.dp))
            }

            // About (Model & Firmware) & Device MAC address card
            val mac = device?.macAddress?.value?.uppercase() ?: requestedMac
            val modelAndFw = listOfNotNull(
                metadata?.modelNumber?.takeIf { it.isNotBlank() },
                metadata?.version3?.takeIf { it.isNotBlank() }?.let { "v$it" }
            ).joinToString(" • ")
            if (!mac.isNullOrBlank() || modelAndFw.isNotBlank()) {
                ColorOsCard {
                    if (modelAndFw.isNotBlank()) {
                        Column(modifier = Modifier.padding(horizontal = 18.dp, vertical = 16.dp)) {
                            Text(
                                text = loc("Model & Firmware", "Modell & Firmware"),
                                fontSize = 16.sp,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = modelAndFw,
                                fontSize = 13.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        if (!mac.isNullOrBlank()) {
                            HorizontalDivider(
                                modifier = Modifier.padding(horizontal = 18.dp),
                                thickness = 0.5.dp,
                                color = MaterialTheme.colorScheme.outlineVariant
                            )
                        }
                    }
                    if (!mac.isNullOrBlank()) {
                        Column(modifier = Modifier.padding(horizontal = 18.dp, vertical = 16.dp)) {
                            Text(
                                text = stringResource(R.string.coloros_mac_address),
                                fontSize = 16.sp,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = mac,
                                fontSize = 13.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
                Spacer(modifier = Modifier.height(18.dp))
            }

            // Bottom Disconnect card
            if (device != null) {
                ColorOsCard {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                if (isConnected) device.disconnect() else device.connect()
                            }
                            .padding(horizontal = 18.dp, vertical = 18.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = if (isConnected) stringResource(R.string.coloros_disconnect) else stringResource(R.string.connect),
                            fontSize = 16.sp,
                            color = if (isConnected) ColorOsRed else ColorOsTeal
                        )
                    }
                }
                Spacer(modifier = Modifier.height(14.dp))

                // Bottom Unpair card
                ColorOsCard {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { showUnpairDialog = true }
                            .padding(horizontal = 18.dp, vertical = 18.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = stringResource(R.string.coloros_unpair),
                            fontSize = 16.sp,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(28.dp))
            }

            // Top scrim + pinned ColorOS 17 glass back button + collapsing compact title
            Row(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .fillMaxWidth()
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(
                                MaterialTheme.colorScheme.background,
                                MaterialTheme.colorScheme.background.copy(alpha = 0.94f),
                                Color.Transparent
                            )
                        )
                    )
                    .statusBarsPadding()
                    .padding(start = 12.dp, end = 16.dp, top = 6.dp, bottom = 14.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                ColorOsGlassBackButton(
                    isDark = isDark,
                    onClick = onBack
                )
                Spacer(modifier = Modifier.width(10.dp))
                Text(
                    text = customTitle,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onBackground.copy(alpha = collapsedTitleAlpha),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

private fun readSpatialAudioLabel(
    context: Context,
    mac: String?,
    allowRootFallback: Boolean = false
): String {
    val isDe = Locale.getDefault().language.equals("de", ignoreCase = true)
    // AOSP SpatializerHelper persists per-device state in Settings.Secure "audio_device_inventory":
    // type,address,spatialEnabled,hasHeadTracker,headTrackerEnabled,... (type 8 = A2DP, 26 = BLE Audio)
    var inventory = runCatching {
        Settings.Secure.getString(context.contentResolver, "audio_device_inventory")
    }.getOrNull()
    if (inventory.isNullOrBlank() && allowRootFallback) {
        inventory = runCatching {
            val proc = Runtime.getRuntime()
                .exec(arrayOf("su", "-c", "settings get secure audio_device_inventory"))
            proc.inputStream.bufferedReader().readText().trim().takeIf { it.isNotBlank() && it != "null" }
        }.getOrNull()
    }
    if (!inventory.isNullOrBlank()) {
        val entries = inventory.split('|').map { it.split(',') }.filter { it.size >= 5 }
        val matched = if (!mac.isNullOrBlank()) {
            entries.firstOrNull { (it[0] == "8" || it[0] == "26") && it[1].equals(mac, ignoreCase = true) }
        } else {
            entries.firstOrNull { (it[0] == "8" || it[0] == "26") && it[2] == "1" }
        }
        if (matched != null) {
            val spatialEnabled = matched[2] == "1"
            val headTrackerEnabled = matched[4] == "1"
            return when {
                !spatialEnabled -> if (isDe) "Aus" else "Off"
                headTrackerEnabled -> if (isDe) "Kopf-Tracking" else "Head tracking"
                else -> if (isDe) "Fixiert" else "Fixed"
            }
        }
    }
    val audio = context.getSystemService(AudioManager::class.java)
    val spatializer = audio?.spatializer
    val holoOn = runCatching {
        Settings.Secure.getInt(context.contentResolver, "holo_audio_switch", 0) == 1
    }.getOrDefault(false)
    val spatialOn = (spatializer?.isEnabled == true) || holoOn
    if (!spatialOn) return if (isDe) "Aus" else "Off"
    val desiredMode = runCatching {
        spatializer?.javaClass?.getDeclaredMethod("getDesiredHeadTrackingMode")
            ?.apply { isAccessible = true }
            ?.invoke(spatializer) as? Int
    }.getOrNull()
    val headTracking = desiredMode != null && desiredMode > 0
    return when {
        headTracking -> if (isDe) "Kopf-Tracking" else "Head tracking"
        else -> if (isDe) "Fixiert" else "Fixed"
    }
}

private fun readAbsoluteVolumeOn(device: BluetoothDevice?): Boolean {
    if (device != null) {
        val oplusVal = runCatching {
            val cls = Class.forName("android.bluetooth.OplusBluetoothDevice")
            val inst = cls.getConstructor(BluetoothDevice::class.java).newInstance(device)
            cls.getMethod("isAbsoluteVolumeOn").invoke(inst) as? Boolean
        }.getOrNull()
        if (oplusVal != null) return oplusVal
    }
    return runCatching {
        val sp = Class.forName("android.os.SystemProperties")
        val disabled = sp.getMethod("getBoolean", String::class.java, java.lang.Boolean.TYPE)
            .invoke(null, "persist.bluetooth.disableabsvol", false) as? Boolean ?: false
        !disabled
    }.getOrDefault(false)
}

private fun writeAbsoluteVolumeOn(device: BluetoothDevice, enabled: Boolean) {
    val ok = runCatching {
        val cls = Class.forName("android.bluetooth.OplusBluetoothDevice")
        val inst = cls.getConstructor(BluetoothDevice::class.java).newInstance(device)
        cls.getMethod("setAbsoluteVolumeOn", java.lang.Boolean.TYPE).invoke(inst, enabled)
        true
    }.getOrDefault(false)
    if (!ok) {
        Thread {
            runCatching {
                Runtime.getRuntime()
                    .exec(arrayOf("su", "-c", "setprop persist.bluetooth.disableabsvol ${!enabled}"))
                    .waitFor()
            }
        }.start()
    }
}

@Composable
internal fun SectionHeader(text: String) {
    Text(
        text = text,
        fontSize = 13.sp,
        fontWeight = FontWeight.Normal,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 18.dp, bottom = 8.dp)
    )
}

@Composable
internal fun ColorOsCard(content: @Composable () -> Unit) {
    val isDark = isSystemInDarkTheme()
    val borderBrush = Brush.verticalGradient(
        colors = if (isDark) {
            listOf(
                Color.White.copy(alpha = 0.11f),
                Color.White.copy(alpha = 0.03f)
            )
        } else {
            listOf(
                Color.Black.copy(alpha = 0.07f),
                Color.Black.copy(alpha = 0.02f)
            )
        }
    )
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(0.75.dp, borderBrush)
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            content()
        }
    }
}

@Composable
private fun CompactBatteryItem(
    badge: String,
    level: Int?,
    charging: Boolean
) {
    if (level == null) return
    val fg = MaterialTheme.colorScheme.onBackground
    val bg = MaterialTheme.colorScheme.background
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (badge == "C") {
            // Native ColorOS 17 AirPods case glyph
            androidx.compose.foundation.Canvas(modifier = Modifier.size(width = 20.dp, height = 16.dp)) {
                val r = 5.dp.toPx()
                drawRoundRect(
                    color = fg,
                    cornerRadius = androidx.compose.ui.geometry.CornerRadius(r, r)
                )
                drawLine(
                    color = bg,
                    start = androidx.compose.ui.geometry.Offset(1.5.dp.toPx(), size.height * 0.42f),
                    end = androidx.compose.ui.geometry.Offset(size.width - 1.5.dp.toPx(), size.height * 0.42f),
                    strokeWidth = 1.4.dp.toPx()
                )
                drawCircle(
                    color = bg,
                    radius = 1.3.dp.toPx(),
                    center = androidx.compose.ui.geometry.Offset(size.width / 2f, size.height * 0.68f)
                )
            }
        } else {
            Box(
                modifier = Modifier
                    .size(18.dp)
                    .clip(CircleShape)
                    .background(fg),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = badge,
                    style = TextStyle(
                        fontSize = 10.sp,
                        lineHeight = 10.sp,
                        fontWeight = FontWeight.Bold,
                        color = bg,
                        textAlign = TextAlign.Center,
                        platformStyle = PlatformTextStyle(includeFontPadding = false),
                        lineHeightStyle = LineHeightStyle(
                            alignment = LineHeightStyle.Alignment.Center,
                            trim = LineHeightStyle.Trim.Both
                        )
                    )
                )
            }
        }
        Spacer(modifier = Modifier.width(4.dp))
        Text(
            text = "$level",
            fontSize = 15.sp,
            fontWeight = FontWeight.Medium,
            color = if (level <= 20) ColorOsRed else fg
        )
        if (charging) {
            Spacer(modifier = Modifier.width(2.dp))
            Text(
                text = "⚡",
                fontSize = 12.sp,
                color = ColorOsGreen
            )
        }
    }
}

@Composable
internal fun ColorOsToggleRow(
    title: String,
    subtitle: String?,
    checked: Boolean,
    enabled: Boolean,
    isDark: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled) { onCheckedChange(!checked) }
            .padding(horizontal = 18.dp, vertical = 16.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(end = 14.dp)
                .graphicsLayer { alpha = if (enabled) 1f else 0.38f }
        ) {
            Text(
                text = title,
                fontSize = 16.sp,
                color = MaterialTheme.colorScheme.onSurface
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
        ColorOsSwitch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            enabled = enabled,
            isDark = isDark,
            accentColor = ColorOsTeal
        )
    }
}

@Composable
internal fun ColorOsGlassBackButton(
    isDark: Boolean,
    onClick: () -> Unit
) {
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val maxTravelPx = with(density) { 15.dp.toPx() }
    val wideRangePx = with(density) { 115.dp.toPx() }
    val clickSlopPx = with(density) { 64.dp.toPx() }
    val dragX = remember { androidx.compose.animation.core.Animatable(0f) }
    val dragY = remember { androidx.compose.animation.core.Animatable(0f) }
    var pressed by remember { mutableStateOf(false) }

    val baseScale by animateFloatAsState(
        targetValue = if (pressed) 0.96f else 1f,
        animationSpec = spring(
            dampingRatio = 0.65f,
            stiffness = 400f
        ),
        label = "backBounce"
    )

    val normX = (dragX.value / maxTravelPx).coerceIn(-1.2f, 1.2f)
    val normY = (dragY.value / maxTravelPx).coerceIn(-1.2f, 1.2f)
    val absX = kotlin.math.abs(normX)
    val absY = kotlin.math.abs(normY)
    val stretchX = 1f + absX * 0.40f - absY * 0.16f
    val stretchY = 1f + absY * 0.40f - absX * 0.16f

    Box(
        modifier = Modifier
            .size(48.dp)
            .pointerInput(maxTravelPx, wideRangePx) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    pressed = true
                    var totalDx = 0f
                    var totalDy = 0f
                    var releasedInside = true
                    try {
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id }
                                ?: event.changes.firstOrNull()
                                ?: break
                            if (!change.pressed) {
                                releasedInside = kotlin.math.hypot(totalDx.toDouble(), totalDy.toDouble()) < clickSlopPx
                                change.consume()
                                break
                            }
                            totalDx = change.position.x - down.position.x
                            totalDy = change.position.y - down.position.y
                            val dampedX = (maxTravelPx * kotlin.math.tanh((totalDx / wideRangePx).toDouble())).toFloat()
                            val dampedY = (maxTravelPx * kotlin.math.tanh((totalDy / wideRangePx).toDouble())).toFloat()
                            scope.launch {
                                dragX.snapTo(dampedX)
                                dragY.snapTo(dampedY)
                            }
                            change.consume()
                        }
                    } finally {
                        pressed = false
                        scope.launch {
                            dragX.animateTo(0f, spring(dampingRatio = 0.50f, stiffness = 320f))
                        }
                        scope.launch {
                            dragY.animateTo(0f, spring(dampingRatio = 0.50f, stiffness = 320f))
                        }
                    }
                    if (releasedInside) onClick()
                }
            },
        contentAlignment = Alignment.Center
    ) {
        Surface(
            modifier = Modifier
                .size(42.dp)
                .graphicsLayer {
                    translationX = dragX.value
                    translationY = dragY.value
                    transformOrigin = androidx.compose.ui.graphics.TransformOrigin(
                        pivotFractionX = (0.5f - normX * 0.34f).coerceIn(0.10f, 0.90f),
                        pivotFractionY = (0.5f - normY * 0.34f).coerceIn(0.10f, 0.90f)
                    )
                    scaleX = baseScale * stretchX
                    scaleY = baseScale * stretchY
                }
                .clip(CircleShape)
                .colorOsContourGlow(
                    cornerRadius = 21.dp,
                    isDark = isDark,
                    ambientBorderAlpha = 0.24f,
                    glowColor = if (isDark) Color.White else ColorOsTeal
                ),
            shape = CircleShape,
            color = if (isDark) {
                Color(0xFF28282C).copy(alpha = if (pressed) 0.96f else 0.86f)
            } else {
                Color.White.copy(alpha = if (pressed) 0.98f else 0.90f)
            }
        ) {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onBackground,
                    modifier = Modifier.size(20.dp)
                )
            }
        }
    }
}
