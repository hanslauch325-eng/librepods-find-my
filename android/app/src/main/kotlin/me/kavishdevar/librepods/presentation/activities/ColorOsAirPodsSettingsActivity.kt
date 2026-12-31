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
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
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
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.suqi8.coui.kmp.basic.BasicComponent
import io.github.suqi8.coui.kmp.basic.BasicComponentDefaults
import io.github.suqi8.coui.kmp.basic.Button
import io.github.suqi8.coui.kmp.basic.ButtonDefaults
import io.github.suqi8.coui.kmp.basic.Card
import io.github.suqi8.coui.kmp.basic.CardListGroup
import io.github.suqi8.coui.kmp.basic.Icon
import io.github.suqi8.coui.kmp.basic.IconButton
import io.github.suqi8.coui.kmp.basic.Text
import io.github.suqi8.coui.kmp.icon.COUIIcons
import io.github.suqi8.coui.kmp.icon.extended.Rename
import io.github.suqi8.coui.kmp.layout.DialogButtonBar
import io.github.suqi8.coui.kmp.layout.DialogButtonBarAction
import io.github.suqi8.coui.kmp.overlay.OverlayDialog
import io.github.suqi8.coui.kmp.overlay.OverlayInputDialog
import io.github.suqi8.coui.kmp.preference.ArrowPreference
import io.github.suqi8.coui.kmp.preference.SliderPreference
import io.github.suqi8.coui.kmp.preference.SwitchPreference
import io.github.suqi8.coui.kmp.theme.COUITheme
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

/**
 * Fallback ColorOS 17 AirPods detail page built directly on authentic COUI 17 Compose components
 * (`io.github.suqi8.coui.kmp`) for ROMs where MyDevices does not ship the CN AirPods plugin.
 */
class ColorOsAirPodsSettingsActivity : ComponentActivity() {
    private var redirectMac: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        redirectMac = me.kavishdevar.librepods.services.LibrePodsAccessibilityService.consumeRedirect(intent)

        val requestedMac = intent.getStringExtra("address")?.uppercase()
        val initialSubpage = intent.getStringExtra("subpage")?.takeIf { it.isNotBlank() }

        setContent {
            ColorOsCouiTheme {
                ColorOsAirPodsSettingsScreen(
                    requestedMac = requestedMac,
                    initialSubpage = initialSubpage,
                    onBack = { finish() },
                    onOpenSpatialAudio = ::openColorOsSpatialAudio
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        redirectMac = me.kavishdevar.librepods.services.LibrePodsAccessibilityService.consumeRedirect(intent)
    }

    override fun finish() {
        redirectMac?.let {
            redirectMac = null
            me.kavishdevar.librepods.services.LibrePodsAccessibilityService.notifyColorOsScreenClosed(it)
        }
        super.finish()
    }

    private fun openColorOsSpatialAudio() {
        val action = "oplus.intent.action.settings.SOUND_EFFECTS_MAIN"
        val target = "com.oplus.settings.OplusSettingsActivity\$SoundEffectsActivity"
        val intent = Intent(action).setClassName("com.android.settings", target)
        if (runCatching { startActivity(intent) }.isSuccess) return
        lifecycleScope.launch {
            val opened = withContext(Dispatchers.IO) {
                runCatching {
                    val result = me.kavishdevar.librepods.core.privileged.PrivilegedShell.execArgs(
                        arrayOf("am", "start", "-W", "--user", "current", "-a", action,
                            "-n", "com.android.settings/$target"),
                        fallbackOnNonZero = true
                    )
                    result.isSuccess && result.stdout.contains("Status: ok")
                }.getOrDefault(false)
            }
            if (!opened && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                runCatching { startActivity(Intent(android.provider.Settings.ACTION_SOUND_SETTINGS).setPackage("com.android.settings")) }
                    .onFailure { android.widget.Toast.makeText(this@ColorOsAirPodsSettingsActivity, R.string.spatial_page_unavailable, android.widget.Toast.LENGTH_LONG).show() }
            }
        }
    }
}

@Composable
private fun ColorOsAirPodsSettingsScreen(
    requestedMac: String?,
    initialSubpage: String?,
    onBack: () -> Unit,
    onOpenSpatialAudio: () -> Unit
) {
    val context = LocalContext.current
    val serviceState = remember { mutableStateOf(LibrePodsService.instance) }
    var activeSubpage by remember(initialSubpage) { mutableStateOf(initialSubpage) }
    // Hoisted LazyListState so returning from a subpage restores the exact scroll position immediately.
    val mainListState = rememberLazyListState()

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

    BackHandler(enabled = activeSubpage != null && initialSubpage == null) {
        activeSubpage = null
    }

    val colors = COUITheme.colorScheme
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
    val keepAliveManager = remember(context) {
        (context.applicationContext as? me.kavishdevar.librepods.LibrePodsApplication)?.ownerKeepAliveManager
    }
    val keepAliveState = keepAliveManager?.state?.collectAsState()?.value
    val bestExactCase = keepAliveState?.let { keepAliveManager.bestExactCaseBattery() }
    val liveCaseLevel = validLevel(case)
    val leftLevel = validLevel(left)
    val rightLevel = validLevel(right)
    val (caseLevel, caseCharging) = when {
        liveCaseLevel != null && (bestExactCase == null || (case?.timestamp ?: 0L) >= bestExactCase.timestampMs) ->
            liveCaseLevel to (case?.status == BatteryStatus.CHARGING || case?.status == BatteryStatus.OPTIMIZED_CHARGING)
        bestExactCase != null && bestExactCase.isExact ->
            bestExactCase.percent to (bestExactCase.chargingStatus == BatteryStatus.CHARGING || bestExactCase.chargingStatus == BatteryStatus.OPTIMIZED_CHARGING)
        case != null && case.level in 1..100 ->
            case.level to false
        else -> null to false
    }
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
    val earDetectionEnabled = settings?.earDetectionEnabled == true
    val conversationAwarenessEnabled = state?.controlStates?.get(ControlCommandIdentifier.CONVERSATION_DETECT_CONFIG)
        ?.firstOrNull()?.toInt() == 1
    val adaptiveVolumeEnabled = state?.controlStates?.get(ControlCommandIdentifier.ADAPTIVE_VOLUME_CONFIG)
        ?.firstOrNull()?.toInt() == 1
    val loudSoundReductionEnabled = state?.loudSoundReductionEnabled == true

    val sleepDetectionEnabled = state?.controlStates?.get(ControlCommandIdentifier.SLEEP_DETECTION_CONFIG)
        ?.firstOrNull()?.toInt() == 1
    val optimizedChargingEnabled = state?.controlStates?.get(ControlCommandIdentifier.DYNAMIC_END_OF_CHARGE)
        ?.firstOrNull()?.toInt() == 1
    val allowOffEnabled = device?.allowsOff() == true
    var allowOffUi by remember(device, allowOffEnabled) { mutableStateOf(allowOffEnabled) }

    val caps = spec?.baseCapabilities.orEmpty()
    val supportsConversationAwareness = BaseCapability.CONVERSATION_AWARENESS in caps
    val supportsAdaptiveAudio = BaseCapability.ADAPTIVE_AUDIO in caps
    val supportsAdaptiveVolume = BaseCapability.ADAPTIVE_VOLUME in caps
    val supportsLoudSoundReduction = BaseCapability.LOUD_SOUND_REDUCTION in caps
    val supportsSleepDetection = BaseCapability.SLEEP_DETECTION in caps
    val supportsListeningMode = spec == null || BaseCapability.LISTENING_MODE in caps

    val vendorIdHook by me.kavishdevar.librepods.utils.XposedState.vendorIdHookFlow.collectAsState()
    var volSyncChecked by remember(device?.macAddress) { mutableStateOf(false) }

    val activeMac = device?.macAddress?.value ?: requestedMac
    var resumeTick by remember { mutableIntStateOf(0) }
    var spatialLabel by remember(activeMac) {
        mutableStateOf(readSpatialAudioLabel(context, activeMac, allowRootFallback = false))
    }
    LaunchedEffect(activeMac, device?.bluetoothDevice, resumeTick, vendorIdHook) {
        spatialLabel = withContext(Dispatchers.IO) {
            readSpatialAudioLabel(context, activeMac, allowRootFallback = true)
        }
        if (vendorIdHook) {
            volSyncChecked = withContext(Dispatchers.IO) {
                readAbsoluteVolumeOn(device?.bluetoothDevice)
            }
        }
    }
    val lifecycleOwner = LocalLifecycleOwner.current
    val caseSoundsController = remember(context) {
        me.kavishdevar.librepods.findmy.CaseChargingSoundsController.getInstance(context)
    }
    val caseSoundsState by caseSoundsController.state.collectAsState()
    var didCaseSoundsInitSync by remember { mutableStateOf(false) }
    LaunchedEffect(
        vendorIdHook,
        caseSoundsState.bluetoothEnabled,
        caseSoundsState.hasPermissions,
        caseSoundsState.hasBeaconKeys,
        caseSoundsState.ownerBridgeArmed
    ) {
        if (vendorIdHook &&
            !didCaseSoundsInitSync &&
            caseSoundsState.bluetoothEnabled &&
            caseSoundsState.hasPermissions &&
            caseSoundsState.hasBeaconKeys &&
            caseSoundsState.ownerBridgeArmed
        ) {
            didCaseSoundsInitSync = true
            caseSoundsController.refreshState()
        }
    }
    DisposableEffect(lifecycleOwner, activeMac, caseSoundsController) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> resumeTick++
                Lifecycle.Event.ON_PAUSE -> caseSoundsController.disconnectIfIdle()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            caseSoundsController.disconnectIfIdle()
        }
    }

    var hqTwoWayAudio by remember {
        mutableStateOf(me.kavishdevar.librepods.utils.XposedState.centralTwoWayEnabled())
    }



    val mac = device?.macAddress?.value?.uppercase() ?: requestedMac
    val modelAndFw = listOfNotNull(
        metadata?.modelNumber?.takeIf { it.isNotBlank() },
        metadata?.version3?.takeIf { it.isNotBlank() }?.let { "v$it" }
    ).joinToString(" • ")

    AnimatedContent(
        targetState = activeSubpage,
        transitionSpec = {
            val animSpec = tween<androidx.compose.ui.unit.IntOffset>(durationMillis = 320, easing = FastOutSlowInEasing)
            val fadeSpec = tween<Float>(durationMillis = 240, easing = FastOutSlowInEasing)
            if (targetState != null) {
                // Opening subpage: slide new page in from right over parallaxed main page
                (slideInHorizontally(animationSpec = animSpec) { it } + fadeIn(tween(180)))
                    .togetherWith(
                        slideOutHorizontally(animationSpec = animSpec) { -(it * 0.25f).toInt() } + fadeOut(fadeSpec)
                    ).apply { targetContentZIndex = 1f }
            } else {
                // Closing subpage: slide subpage off to right revealing main page gliding back from left
                (slideInHorizontally(animationSpec = animSpec) { -(it * 0.25f).toInt() } + fadeIn(fadeSpec))
                    .togetherWith(
                        slideOutHorizontally(animationSpec = animSpec) { it } + fadeOut(tween(220))
                    ).apply { targetContentZIndex = 0f }
            }
        },
        label = "colorOsSubpageTransition"
    ) { subpage ->
        if (subpage != null) {
            ColorOsSubpageHost(
                subpage = subpage,
                device = device,
                onBack = {
                    if (initialSubpage != null) onBack() else activeSubpage = null
                }
            )
            return@AnimatedContent
        }

    CouiPage(
        title = customTitle,
        onBack = onBack,
        topBarStyle = CouiTopBarStyle.Large,
        listState = mainListState,
        actions = {
            if (device != null) {
                IconButton(
                    onClick = {
                        renameText = customTitle
                        showRenameDialog = true
                    }
                ) {
                    Icon(
                        imageVector = COUIIcons.Rename,
                        contentDescription = stringResource(R.string.coloros_rename_title),
                        tint = colors.labelPrimary,
                    )
                }
            }
        },
        overlays = {
            OverlayInputDialog(
                show = showRenameDialog && device != null,
                value = renameText,
                onValueChange = { renameText = it },
                title = stringResource(R.string.coloros_rename_title),
                label = customTitle,
                negative = DialogButtonBarAction(
                    text = stringResource(android.R.string.cancel),
                    onClick = { showRenameDialog = false }
                ),
                positive = DialogButtonBarAction(
                    text = stringResource(android.R.string.ok),
                    recommended = true,
                    enabled = renameText.trim().isNotEmpty(),
                    onClick = {
                        val trimmed = renameText.trim()
                        if (trimmed.isNotEmpty() && device != null) {
                            runCatching {
                                BluetoothDevice::class.java
                                    .getMethod("setAlias", String::class.java)
                                    .invoke(device.bluetoothDevice, trimmed)
                            }
                            customTitle = trimmed
                            me.kavishdevar.librepods.utils.SettingsSavedToast.show(context)
                        }
                        showRenameDialog = false
                    }
                ),
                onDismissRequest = { showRenameDialog = false }
            )

            OverlayDialog(
                show = showUnpairDialog && device != null,
                title = stringResource(R.string.coloros_unpair_confirm_title),
                summary = stringResource(R.string.coloros_unpair_confirm_msg),
                onDismissRequest = { showUnpairDialog = false }
            ) {
                DialogButtonBar(
                    negative = DialogButtonBarAction(
                        text = stringResource(android.R.string.cancel),
                        onClick = { showUnpairDialog = false }
                    ),
                    positive = null,
                    neutral = DialogButtonBarAction(
                        text = stringResource(R.string.coloros_unpair),
                        onClick = {
                            if (device != null) {
                                runCatching {
                                    BluetoothDevice::class.java
                                        .getMethod("removeBond")
                                        .invoke(device.bluetoothDevice)
                                }
                            }
                            showUnpairDialog = false
                            onBack()
                        }
                    )
                )
            }
        }
    ) {
        // Compact left-aligned battery row directly under large title (Case / L / R)
        if (hasAnyBattery) {
            item(key = "battery_row") {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 24.dp)
                        .padding(bottom = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    CompactBatteryItem(
                        badge = "C",
                        level = caseLevel,
                        charging = caseCharging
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
        }

        // Centered AirPods hero product image
        item(key = "hero_artwork") {
            val activeModel = metadata?.model ?: AirPodsModel.AIRPODS_PRO_3
            val activeSpec = spec ?: AirPodsSpecs.getSpec(AirPodsModel.AIRPODS_PRO_3)
            val hasCaseImg = activeSpec.caseImageRes != null
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(216.dp),
                contentAlignment = Alignment.Center
            ) {
                if (activeModel == AirPodsModel.AIRPODS_PRO_3) {
                    Image(
                        painter = painterResource(id = R.drawable.img_airpods_pro_3_detail),
                        contentDescription = customTitle,
                        modifier = Modifier.size(204.dp),
                        contentScale = ContentScale.Fit
                    )
                } else if (hasCaseImg && activeSpec.caseImageRes != null) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy((-14).dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Image(
                            painter = painterResource(id = activeSpec.caseImageRes!!),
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

        // Prominent COUI 17 Connect button when AirPods are disconnected
        if (device != null && !isConnected) {
            item(key = "connect_cta") {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 44.dp)
                        .padding(top = 4.dp, bottom = 16.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Button(
                        onClick = { device.connect() },
                        colors = ButtonDefaults.buttonColorsPrimary(),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(46.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.connect),
                            style = COUITheme.textStyles.buttonL,
                        )
                    }
                }
            }
        }

        // Circular COUI 17 Noise Control buttons (Noise cancellation | Adaptive | Transparency [+ Off when enabled])
        if (device != null && supportsListeningMode) {
            item(key = "noise_control_circles") {
                    val showOff = allowOffUi
                val modes = buildList {
                    add(Triple(2, stringResource(R.string.noise_cancellation), R.drawable.ic_noise_cancellation))
                    add(Triple(4, stringResource(R.string.adaptive), R.drawable.ic_adaptive))
                    add(Triple(3, stringResource(R.string.transparency), R.drawable.ic_transparency))
                    if (showOff) {
                        add(Triple(1, stringResource(R.string.off), R.drawable.ic_noise_off))
                    }
                }
                val btnSize = if (modes.size >= 4) 54.dp else 58.dp
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.Top
                ) {
                    for ((modeValue, modeLabel, iconRes) in modes) {
                        val selected = listeningMode == modeValue
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .padding(horizontal = 3.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Button(
                                onClick = {
                                    device.setControlCommand(ControlCommandIdentifier.LISTENING_MODE, modeValue)
                                    me.kavishdevar.librepods.utils.SettingsSavedToast.show(context)
                                },
                                enabled = isConnected,
                                colors = if (selected) {
                                    ButtonDefaults.buttonColorsPrimary()
                                } else {
                                    ButtonDefaults.buttonColors()
                                },
                                minWidth = btnSize,
                                minHeight = btnSize,
                                insideMargin = PaddingValues(0.dp),
                                modifier = Modifier
                                    .size(btnSize)
                                    .alpha(if (isConnected) 1f else 0.45f)
                            ) {
                                Image(
                                    painter = painterResource(id = iconRes),
                                    contentDescription = modeLabel,
                                    modifier = Modifier.size(24.dp),
                                    colorFilter = ColorFilter.tint(
                                        if (selected) colors.onPrimary else colors.labelPrimary
                                    )
                                )
                            }
                            Spacer(modifier = Modifier.height(10.dp))
                            Text(
                                text = modeLabel,
                                style = COUITheme.textStyles.bodyXS,
                                fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
                                color = if (selected) colors.labelPrimary else colors.labelSecondary,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                textAlign = TextAlign.Center
                            )
                        }
                    }
                }
            }

            // Inline COUI 17 Adaptive Audio Strength SliderPreference directly below the 3 circles
            if (supportsAdaptiveAudio && listeningMode == 4) {
                item(key = "adaptive_slider") {
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp)
                            .padding(top = 6.dp, bottom = 16.dp)
                    ) {
                        CardListGroup {
                            item {
                                SliderPreference(
                                    value = adaptiveSlider,
                                    onValueChange = { adaptiveSlider = it },
                                    onValueChangeFinished = {
                                        device.setControlCommand(
                                            ControlCommandIdentifier.AUTO_ANC_STRENGTH,
                                            (100 - adaptiveSlider.toInt()).coerceIn(0, 100)
                                        )
                                        me.kavishdevar.librepods.utils.SettingsSavedToast.show(context)
                                    },
                                    title = loc("Adaptive Audio", "Adaptives Audio"),
                                    valueText = "${adaptiveSlider.toInt()}%",
                                    valueRange = 0f..100f,
                                    enabled = isConnected,
                                    showKeyPoints = true,
                                    keyPoints = listOf(0f, 25f, 50f, 75f, 100f),
                                    magnetThreshold = 0.03f,
                                    material = true,
                                )
                            }
                        }
                    }
                }
            } else {
                item(key = "noise_spacer") {
                    Spacer(modifier = Modifier.height(6.dp))
                }
            }
        }

        // 1. Audio effects (Personalized Spatial Audio)
        item(key = "sec_audio_effects") {
            CouiCardSection(title = stringResource(R.string.coloros_audio_effects)) {
                item {
                    ArrowPreference(
                        title = stringResource(R.string.coloros_spatial_audio),
                        endActions = {
                            Text(
                                text = spatialLabel,
                                style = COUITheme.textStyles.bodyS,
                                color = colors.labelSecondary,
                            )
                        },
                        onClick = onOpenSpatialAudio,
                    )
                }
            }
        }

        if (device != null) {
            val featMac = device.macAddress.value

            // 2. Earbud settings (In-ear detection, Conversation awareness)
            item(key = "sec_earbud_settings") {
                CouiCardSection(title = stringResource(R.string.coloros_earbud_settings)) {
                    item {
                        SwitchPreference(
                            title = stringResource(R.string.ear_detection),
                            summary = stringResource(R.string.coloros_in_ear_desc),
                            checked = earDetectionEnabled,
                            enabled = true,
                            onCheckedChange = { checked ->
                                if (isConnected) device.setControlCommand(ControlCommandIdentifier.EAR_DETECTION_CONFIG, checked)
                                device.updateSettings { it.copy(earDetectionEnabled = checked) }
                                me.kavishdevar.librepods.utils.SettingsSavedToast.show(context)
                            }
                        )
                    }
                    if (supportsConversationAwareness) {
                        item {
                            SwitchPreference(
                                title = stringResource(R.string.conversation_awareness),
                                summary = stringResource(R.string.conversation_awareness_description),
                                checked = conversationAwarenessEnabled,
                                enabled = isConnected,
                                onCheckedChange = { checked ->
                                    device.setControlCommand(ControlCommandIdentifier.CONVERSATION_DETECT_CONFIG, checked)
                                    me.kavishdevar.librepods.utils.SettingsSavedToast.show(context)
                                }
                            )
                        }
                    }
                }
            }

            // 3. Hearing Health
            item(key = "sec_hearing_health") {
                CouiCardSection(title = loc("Hearing Health", "Hörgesundheit")) {
                    item {
                        ArrowPreference(
                            title = stringResource(R.string.hearing_protection),
                            enabled = isConnected,
                            onClick = { activeSubpage = SUBPAGE_HEARING_PROTECTION }
                        )
                    }
                    if (vendorIdHook) {
                        item {
                            ArrowPreference(
                                title = loc("Hearing Aid", "Hörhilfe"),
                                enabled = isConnected,
                                onClick = { ColorOsFeatureActivity.launch(context, ColorOsFeatureActivity.FEATURE_HEARING_AID, featMac) }
                            )
                        }
                    }
                }
            }

            // 4. Recorder & Heart Rate
            item(key = "sec_recorder_hr") {
                CouiCardSection {
                    item {
                        ArrowPreference(
                            title = loc("Recorder", "Aufnahme"),
                            summary = loc(
                                "Use AirPods high-quality microphone to record audio.",
                                "Hochwertiges AirPods-Mikrofon für Audioaufnahmen nutzen."
                            ),
                            enabled = true,
                            onClick = { ColorOsFeatureActivity.launch(context, ColorOsFeatureActivity.FEATURE_RECORDINGS, featMac) }
                        )
                    }
                    item {
                        ArrowPreference(
                            title = loc("Heart Rate", "Herzfrequenz"),
                            enabled = isConnected,
                            onClick = { ColorOsFeatureActivity.launch(context, ColorOsFeatureActivity.FEATURE_HEART_RATE, featMac) }
                        )
                    }
                }
            }

            // 5. Press and Hold AirPods
            item(key = "sec_press_hold") {
                CouiCardSection(title = loc("Press and Hold AirPods", "AirPods drücken & halten")) {
                    item {
                        ArrowPreference(
                            title = loc("Press & Hold", "Drücken & Halten"),
                            enabled = isConnected,
                            onClick = { activeSubpage = SUBPAGE_PRESS_AND_HOLD }
                        )
                    }
                    item {
                        ArrowPreference(
                            title = loc("Call Controls", "Anrufsteuerung"),
                            enabled = isConnected,
                            onClick = { activeSubpage = SUBPAGE_CALL_CONTROL }
                        )
                    }
                    item {
                        val camAction = device.settings.collectAsState().value.cameraAction
                        val camSummary = when (camAction) {
                            me.kavishdevar.librepods.core.data.StemPressType.SINGLE_PRESS -> stringResource(R.string.press_once)
                            me.kavishdevar.librepods.core.data.StemPressType.LONG_PRESS -> stringResource(R.string.press_and_hold_airpods)
                            else -> stringResource(R.string.off)
                        }
                        ArrowPreference(
                            title = stringResource(R.string.camera_control),
                            summary = camSummary,
                            enabled = isConnected,
                            onClick = { activeSubpage = SUBPAGE_CAMERA_CONTROL }
                        )
                    }
                }
            }

            // 6. Audio
            item(key = "sec_audio") {
                CouiCardSection(title = loc("Audio", "Audio")) {
                    if (supportsAdaptiveVolume) {
                        item {
                            SwitchPreference(
                                title = loc("Personalized Volume", "Personalisierte Lautstärke"),
                                summary = loc(
                                    "Adjusts the volume of media in response to your environment.",
                                    "Passt die Medienlautstärke an deine Umgebung an."
                                ),
                                checked = adaptiveVolumeEnabled,
                                enabled = isConnected,
                                onCheckedChange = { checked ->
                                    device.setControlCommand(ControlCommandIdentifier.ADAPTIVE_VOLUME_CONFIG, checked)
                                    me.kavishdevar.librepods.utils.SettingsSavedToast.show(context)
                                }
                            )
                        }
                    }
                    if (supportsConversationAwareness) {
                        item {
                            SwitchPreference(
                                title = loc("Pause media during conversations", "Medien bei Gespräch pausieren"),
                                summary = loc(
                                    "Stops playback as soon as Conversation Awareness detects you talking, and resumes it when the conversation ends.",
                                    "Pausiert die Wiedergabe, sobald Konversationserkennung Sprache erkennt, und setzt sie danach fort."
                                ),
                                checked = settings?.conversationAwarenessPauseMusicEnabled == true,
                                enabled = isConnected && conversationAwarenessEnabled,
                                onCheckedChange = { checked ->
                                    device.updateSettings { it.copy(conversationAwarenessPauseMusicEnabled = checked) }
                                    me.kavishdevar.librepods.utils.SettingsSavedToast.show(context)
                                }
                            )
                        }
                    }
                    if (supportsLoudSoundReduction && vendorIdHook) {
                        item {
                            SwitchPreference(
                                title = stringResource(R.string.loud_sound_reduction),
                                summary = stringResource(R.string.loud_sound_reduction_description),
                                checked = loudSoundReductionEnabled,
                                enabled = isConnected,
                                onCheckedChange = { checked ->
                                    scope.launch(Dispatchers.IO) {
                                        runCatching {
                                            device.writeATTCharacteristic(
                                                ATTHandle.LOUD_SOUND_REDUCTION,
                                                byteArrayOf(if (checked) 0x01.toByte() else 0x00.toByte())
                                            )
                                        }
                                    }
                                    me.kavishdevar.librepods.utils.SettingsSavedToast.show(context)
                                }
                            )
                        }
                    }
                    item {
                        ArrowPreference(
                            title = loc("Equalizer", "Equalizer"),
                            enabled = isConnected,
                            onClick = { ColorOsFeatureActivity.launch(context, ColorOsFeatureActivity.FEATURE_EQUALIZER, featMac) }
                        )
                    }
                }
            }

            // 7. Connection & Microphone
            item(key = "sec_connection_mic") {
                CouiCardSection {
                    item {
                        SwitchPreference(
                            title = loc("Connect to this device automatically", "Automatisch mit diesem Gerät verbinden"),
                            summary = loc(
                                "AirPods will try to connect to this device automatically.",
                                "AirPods versuchen automatisch, sich mit diesem Gerät zu verbinden."
                            ),
                            checked = settings?.alwaysConnectWhenAccessoryDisconnected == true,
                            enabled = true,
                            onCheckedChange = { checked ->

                                device.updateSettings { it.copy(alwaysConnectWhenAccessoryDisconnected = checked) }
                                if (isConnected) {
                                    device.setControlCommand(ControlCommandIdentifier.SMART_ROUTING_MODE, checked)
                                }
                                me.kavishdevar.librepods.utils.SettingsSavedToast.show(context)
                            }
                        )
                    }
                    item {
                        SwitchPreference(
                            title = loc("Disconnect AirPods when not wearing", "AirPods trennen, wenn nicht getragen"),
                            summary = loc(
                                "Disconnects audio after removing AirPods from your ears.",
                                "Trennt die Audiowiedergabe nach dem Herausnehmen aus den Ohren."
                            ),
                            checked = settings?.disconnectWhenNotWearing == true,
                            enabled = true,
                            onCheckedChange = { checked ->
                                device.updateSettings { it.copy(disconnectWhenNotWearing = checked) }
                                me.kavishdevar.librepods.utils.SettingsSavedToast.show(context)
                            }
                        )
                    }
                    item {
                        ArrowPreference(
                            title = loc("Microphone Mode", "Mikrofonmodus"),
                            enabled = isConnected,
                            onClick = { activeSubpage = SUBPAGE_MICROPHONE }
                        )
                    }
                    if (vendorIdHook) {
                        item {
                            SwitchPreference(
                                title = loc("High quality two way audio", "Hochwertiges Zwei-Wege-Audio"),
                                summary = loc(
                                    "VoIP without app hooks. Requires Bluetooth and System Framework (system_server) in Vector. Restart the device after changing scope.",
                                    "VoIP ohne App-Hooks. In Vector Bluetooth und System Framework (system_server) auswählen. Nach einer Änderung des Geltungsbereichs neu starten."
                                ),
                                checked = hqTwoWayAudio,
                                enabled = isConnected,
                                onCheckedChange = { checked ->
                                    val saved = me.kavishdevar.librepods.utils.XposedState.setCentralTwoWay(checked)
                                    hqTwoWayAudio = me.kavishdevar.librepods.utils.XposedState.centralTwoWayEnabled()
                                    if (saved) me.kavishdevar.librepods.utils.SettingsSavedToast.show(context)
                                    else android.widget.Toast.makeText(context,
                                        loc("Could not save audio mode", "Audiomodus konnte nicht gespeichert werden"),
                                        android.widget.Toast.LENGTH_SHORT).show()
                                }
                            )
                        }
                    }
                }
            }

            // 8. Sleep & Head Gestures
            item(key = "sec_sleep_head") {
                CouiCardSection {
                    if (supportsSleepDetection) {
                        item {
                            SwitchPreference(
                                title = loc("Pause media when falling asleep", "Medien beim Einschlafen pausieren"),
                                checked = sleepDetectionEnabled,
                                enabled = isConnected,
                                onCheckedChange = { checked ->
                                    device.setControlCommand(ControlCommandIdentifier.SLEEP_DETECTION_CONFIG, checked)
                                    me.kavishdevar.librepods.utils.SettingsSavedToast.show(context)
                                }
                            )
                        }
                    }
                    item {
                        ArrowPreference(
                            title = loc("Head Gestures", "Kopfgesten"),
                            enabled = isConnected,
                            onClick = { ColorOsFeatureActivity.launch(context, ColorOsFeatureActivity.FEATURE_HEAD_TRACKING, featMac) }
                        )
                    }
                }
            }

            // 9. Optimized Charge Limit, Accessibility, Customize Transparency Mode, Off Listening Mode
            item(key = "sec_charge_access") {
                CouiCardSection {
                    item {
                        SwitchPreference(
                            title = loc("Optimized Charge Limit", "Optimiertes Ladelimit"),
                            summary = loc(
                                "Learns from your daily charging routine to preserve battery lifespan.",
                                "Lernt aus deinem Ladeverhalten, um die Akkulebensdauer zu schonen."
                            ),
                            checked = optimizedChargingEnabled,
                            enabled = isConnected,
                            onCheckedChange = { checked ->
                                device.setControlCommand(ControlCommandIdentifier.DYNAMIC_END_OF_CHARGE, checked)
                                me.kavishdevar.librepods.utils.SettingsSavedToast.show(context)
                            }
                        )
                    }
                    if (vendorIdHook && caseSoundsState.hasBeaconKeys && (spec == null || spec.caseImageRes != null)) {
                        val casePrereqsOk = caseSoundsState.bluetoothEnabled &&
                            caseSoundsState.hasPermissions &&
                            caseSoundsState.hasBeaconKeys &&
                            caseSoundsState.ownerBridgeArmed
                        val caseSummary = when {
                            caseSoundsState.isBusy -> loc(
                                "Syncing with Charging Case…",
                                "Synchronisiere mit Ladecase…"
                            )
                            !caseSoundsState.bluetoothEnabled -> loc(
                                "Turn on Bluetooth to adjust Charging Case sounds.",
                                "Aktiviere Bluetooth, um die Ladecase-Töne zu ändern."
                            )
                            !caseSoundsState.hasBeaconKeys -> loc(
                                "Import Find My keys to adjust Charging Case sounds.",
                                "Importiere Find-My-Keys, um Ladecase-Töne zu ändern."
                            )
                            !caseSoundsState.ownerBridgeArmed -> context.getString(R.string.owner_bridge_unavailable)
                            caseSoundsState.errorMessage != null -> loc(
                                "Could not reach Charging Case. Briefly open the lid and try again.",
                                "Ladecase nicht erreichbar. Deckel kurz öffnen und erneut versuchen."
                            )
                            else -> loc(
                                "Play sounds when your Charging Case starts charging or has low battery.",
                                "Spielt Töne ab, wenn das Ladecase lädt oder der Akku schwach ist."
                            )
                        }
                        item {
                            SwitchPreference(
                                title = loc("Toggle Charging Case Sounds", "Ladecase-Töne umschalten"),
                                summary = caseSummary,
                                checked = caseSoundsState.pendingEnabled ?: caseSoundsState.enabled ?: true,
                                enabled = casePrereqsOk,
                                onCheckedChange = { checked ->
                                    caseSoundsController.setCaseChargingSoundsEnabled(checked)
                                }
                            )
                        }
                    }
                    item {
                        ArrowPreference(
                            title = stringResource(R.string.accessibility),
                            enabled = isConnected,
                            onClick = { activeSubpage = SUBPAGE_ACCESSIBILITY }
                        )
                    }
                    if (vendorIdHook) {
                        item {
                            ArrowPreference(
                                title = loc("Customize Transparency Mode", "Transparenzmodus anpassen"),
                                enabled = isConnected,
                                onClick = { ColorOsFeatureActivity.launch(context, ColorOsFeatureActivity.FEATURE_TRANSPARENCY, featMac) }
                            )
                        }
                    }
                    if (supportsLoudSoundReduction || supportsListeningMode) {
                        item {
                            SwitchPreference(
                                title = stringResource(R.string.off_listening_mode),
                                summary = stringResource(R.string.off_listening_mode_description),
                                checked = allowOffUi,
                                enabled = isConnected,
                                onCheckedChange = { checked ->
                                    allowOffUi = checked
                                    device.setControlCommand(ControlCommandIdentifier.ALLOW_OFF_OPTION, checked)

                                    if (!checked && listeningMode == 1) {
                                        device.setControlCommand(ControlCommandIdentifier.LISTENING_MODE, 3)
                                    }
                                    me.kavishdevar.librepods.utils.SettingsSavedToast.show(context)
                                }
                            )
                        }
                    }
                }
            }

            // 10. Find My & About & Version
            item(key = "sec_findmy_version") {
                CouiCardSection {
                    item {
                        ArrowPreference(
                            title = loc("Find My", "Wo ist?"),
                            onClick = { ColorOsFeatureActivity.launch(context, ColorOsFeatureActivity.FEATURE_FIND_MY, featMac) }
                        )
                    }
                    item {
                        ArrowPreference(
                            title = loc("About & Firmware Update", "Info & Firmware-Update"),
                            onClick = { activeSubpage = SUBPAGE_VERSION_INFO }
                        )
                    }
                }
            }

            // 11. Device volume sync (Root / Xposed OplusBluetoothDevice hook required)
            if (vendorIdHook) {
                item(key = "sec_vol_sync") {
                    CouiCardSection {
                        item {
                            SwitchPreference(
                                title = stringResource(R.string.coloros_vol_sync),
                                summary = stringResource(R.string.coloros_vol_sync_desc),
                                checked = volSyncChecked,
                                enabled = true,
                                onCheckedChange = { checked ->
                                    volSyncChecked = checked
                                    scope.launch(Dispatchers.IO) {
                                        writeAbsoluteVolumeOn(device.bluetoothDevice, checked)
                                    }
                                    me.kavishdevar.librepods.utils.SettingsSavedToast.show(context)
                                }
                            )
                        }
                    }
                }
            }
        }

        // 12. Model & Firmware / MAC address
        if (!mac.isNullOrBlank() || modelAndFw.isNotBlank()) {
            item(key = "sec_device_info") {
                CouiCardSection {
                    if (modelAndFw.isNotBlank()) {
                        item {
                            ArrowPreference(
                                title = loc("Model & Firmware", "Modell & Firmware"),
                                summary = modelAndFw,
                                onClick = { activeSubpage = SUBPAGE_VERSION_INFO }
                            )
                        }
                    }
                    if (!mac.isNullOrBlank()) {
                        item {
                            BasicComponent(
                                title = stringResource(R.string.coloros_mac_address),
                                summary = mac
                            )
                        }
                    }
                }
            }
        }

        // 13. Disconnect & Unpair cards
        if (device != null) {
            item(key = "sec_disconnect") {
                CouiCardSection {
                    item {
                        BasicComponent(
                            title = if (isConnected) stringResource(R.string.coloros_disconnect) else stringResource(R.string.connect),
                            titleColor = BasicComponentDefaults.titleColor(
                                color = if (isConnected) colors.error else colors.primary
                            ),
                            onClick = {
                                if (isConnected) device.disconnect() else device.connect()
                            }
                        )
                    }
                }
            }
            item(key = "sec_unpair") {
                CouiCardSection {
                    item {
                        BasicComponent(
                            title = stringResource(R.string.coloros_unpair),
                            onClick = { showUnpairDialog = true }
                        )
                    }
                }
            }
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
    var inventory = runCatching {
        Settings.Secure.getString(context.contentResolver, "audio_device_inventory")
    }.getOrNull()
    if (inventory.isNullOrBlank() && allowRootFallback) {
        inventory = runCatching {
            val res = me.kavishdevar.librepods.core.privileged.PrivilegedShell.execArgs(
                arrayOf("settings", "get", "secure", "audio_device_inventory")
            )
            if (res.isSuccess) {
                res.stdout.trim().takeIf { it.isNotBlank() && it != "null" }
            } else {
                null
            }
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

private const val BT_ABS_VOL_PREFS_XML =
    "/data/user_de/0/com.android.bluetooth/shared_prefs/bluetooth_abs_whilelist_map.xml"

private fun readAbsoluteVolumeOn(device: BluetoothDevice?): Boolean {
    if (device == null) return false
    val oplusCls = runCatching { Class.forName("android.bluetooth.OplusBluetoothDevice") }.getOrNull()
    val oplusInst = oplusCls?.let {
        runCatching { it.getConstructor(BluetoothDevice::class.java).newInstance(device) }.getOrNull()
    }
    if (oplusCls != null && oplusInst != null) {
        val liveOn = runCatching {
            oplusCls.getMethod("isAbsoluteVolumeOn").invoke(oplusInst) as? Boolean
        }.getOrNull()
        if (liveOn == true) return true
        val supported = runCatching {
            oplusCls.getMethod("isSupportAbsoluteVolume").invoke(oplusInst) as? Boolean
        }.getOrNull()
        if (supported == true) return false
    }
    return readAbsoluteVolumeFromXml(device.address)
}

private fun writeAbsoluteVolumeOn(device: BluetoothDevice, enabled: Boolean) {
    val appliedLive = runCatching {
        val cls = Class.forName("android.bluetooth.OplusBluetoothDevice")
        val inst = cls.getConstructor(BluetoothDevice::class.java).newInstance(device)
        cls.getMethod("setAbsoluteVolumeOn", java.lang.Boolean.TYPE).invoke(inst, enabled) as? Boolean ?: false
    }.getOrDefault(false)
    if (!appliedLive) {
        writeAbsoluteVolumeToXml(device.address, enabled)
    }
}

internal fun readAbsoluteVolumeFromXml(mac: String): Boolean = runCatching {
    val proc = Runtime.getRuntime().exec(arrayOf("su", "-c", "cat $BT_ABS_VOL_PREFS_XML"))
    val xml = proc.inputStream.bufferedReader().readText()
    val regex = Regex("""<boolean\s+name="${Regex.escape(mac.uppercase())}"\s+value="(true|false)"\s*/>""", RegexOption.IGNORE_CASE)
    regex.find(xml)?.groupValues?.get(1)?.equals("true", ignoreCase = true) ?: false
}.getOrDefault(false)

internal fun writeAbsoluteVolumeToXml(mac: String, enabled: Boolean) {
    val upper = mac.uppercase()
    runCatching {
        val readProc = Runtime.getRuntime().exec(arrayOf("su", "-c", "cat $BT_ABS_VOL_PREFS_XML"))
        val existing = readProc.inputStream.bufferedReader().readText()
        val entryLine = """    <boolean name="$upper" value="$enabled" />"""
        val boolRegex = Regex("""[ \t]*<boolean\s+name="${Regex.escape(upper)}"\s+value="(true|false)"\s*/>""", RegexOption.IGNORE_CASE)
        val updated = when {
            existing.isBlank() || !existing.contains("<map") ->
                """<?xml version='1.0' encoding='utf-8' standalone='yes' ?>
<map>
$entryLine
    <set name="user_config_dynamic_abs_devices">
        <string>$upper</string>
    </set>
</map>
"""
            boolRegex.containsMatchIn(existing) ->
                existing.replace(boolRegex, entryLine)
            else ->
                existing.replaceFirst("<map>", "<map>\n$entryLine")
        }
        val b64 = android.util.Base64.encodeToString(updated.toByteArray(Charsets.UTF_8), android.util.Base64.NO_WRAP)
        val cmd = "echo '$b64' | base64 -d > $BT_ABS_VOL_PREFS_XML && chmod 660 $BT_ABS_VOL_PREFS_XML && chown bluetooth:bluetooth $BT_ABS_VOL_PREFS_XML && chcon u:object_r:bluetooth_data_file:s0 $BT_ABS_VOL_PREFS_XML"
        Runtime.getRuntime().exec(arrayOf("su", "-c", cmd)).waitFor()
    }
}

@Composable
private fun CompactBatteryItem(
    badge: String,
    level: Int?,
    charging: Boolean
) {
    if (level == null) return
    val colors = COUITheme.colorScheme
    val fg = colors.labelPrimary
    val bg = colors.backgroundWithCard
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (badge == "C") {
            Canvas(modifier = Modifier.size(width = 20.dp, height = 16.dp)) {
                val r = 5.dp.toPx()
                drawRoundRect(
                    color = fg,
                    cornerRadius = CornerRadius(r, r)
                )
                drawLine(
                    color = bg,
                    start = Offset(1.5.dp.toPx(), size.height * 0.42f),
                    end = Offset(size.width - 1.5.dp.toPx(), size.height * 0.42f),
                    strokeWidth = 1.4.dp.toPx()
                )
                drawCircle(
                    color = bg,
                    radius = 1.3.dp.toPx(),
                    center = Offset(size.width / 2f, size.height * 0.68f)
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
                        fontFamily = COUITheme.fontFamily,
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
            style = COUITheme.textStyles.bodyL,
            fontWeight = FontWeight.Medium,
            color = if (level <= 20) colors.error else fg
        )
        if (charging) {
            Spacer(modifier = Modifier.width(2.dp))
            Text(
                text = "⚡",
                fontSize = 12.sp,
                color = colors.green
            )
        }
    }
}
