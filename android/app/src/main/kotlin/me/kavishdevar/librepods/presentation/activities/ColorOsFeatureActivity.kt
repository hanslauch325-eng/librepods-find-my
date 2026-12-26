// GPL-3.0 – Direct launcher for specialized LibrePods screens (Stufe 3) from ColorOS AirPods settings.
package me.kavishdevar.librepods.presentation.activities

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.IBinder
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
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import io.github.suqi8.coui.kmp.basic.CircularProgressIndicator
import io.github.suqi8.coui.kmp.theme.COUITheme
import kotlinx.coroutines.flow.MutableStateFlow
import me.kavishdevar.librepods.LibrePodsApplication
import me.kavishdevar.librepods.core.devices.AppleDevice
import me.kavishdevar.librepods.data.app.Design
import me.kavishdevar.librepods.data.app.NightTheme
import me.kavishdevar.librepods.presentation.components.apple.ColorOsFindMyGateway
import me.kavishdevar.librepods.presentation.design.LibrePodsTheme
import me.kavishdevar.librepods.presentation.screens.apple.HeadTrackingDiagnosticsScreen
import me.kavishdevar.librepods.presentation.screens.apple.HeadTrackingScreen
import me.kavishdevar.librepods.presentation.screens.apple.HeartRateRoute
import me.kavishdevar.librepods.presentation.screens.apple.RecordingScreenRoute
import me.kavishdevar.librepods.presentation.utils.LocalDebugMode
import me.kavishdevar.librepods.presentation.viewmodel.AppleViewModel
import me.kavishdevar.librepods.services.LibrePodsService

class ColorOsFeatureActivity : ComponentActivity() {
    companion object {
        const val EXTRA_FEATURE = "extra_feature"
        const val EXTRA_MAC = "extra_mac"

        const val FEATURE_EQUALIZER = "equalizer"
        const val FEATURE_HEART_RATE = "heart_rate"
        const val FEATURE_HEAD_TRACKING = "head_tracking"
        const val FEATURE_HEARING_AID = "hearing_aid"
        const val FEATURE_TRANSPARENCY = "transparency"
        const val FEATURE_RECORDINGS = "recordings"
        const val FEATURE_FIND_MY = "find_my"
        const val FEATURE_APP_SETTINGS = "app_settings"

        fun launch(context: Context, feature: String, mac: String?) {
            if (feature == FEATURE_APP_SETTINGS) {
                context.startActivity(
                    Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
                return
            }
            val intent = Intent(context, ColorOsFeatureActivity::class.java)
                .putExtra(EXTRA_FEATURE, feature)
                .putExtra(EXTRA_MAC, mac)
            if (context !is android.app.Activity) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }
    }

    private val serviceFlow = MutableStateFlow<LibrePodsService?>(null)
    private var serviceBound = false

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            serviceFlow.value = (binder as? LibrePodsService.LocalBinder)?.getService()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            serviceFlow.value = null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        val feature = intent?.getStringExtra(EXTRA_FEATURE) ?: FEATURE_EQUALIZER
        val requestedMac = intent?.getStringExtra(EXTRA_MAC)?.uppercase()

        if (feature == FEATURE_APP_SETTINGS) {
            startActivity(Intent(this, MainActivity::class.java))
            finish()
            return
        }

        val serviceIntent = Intent(this, LibrePodsService::class.java)
        runCatching { startForegroundService(serviceIntent) }
        serviceBound = runCatching {
            bindService(serviceIntent, connection, Context.BIND_AUTO_CREATE)
        }.getOrDefault(false)

        val app = application as LibrePodsApplication

        setContent {
            val settings by app.appDataRepository.settings.collectAsState()
            val systemDark = isSystemInDarkTheme()
            val darkTheme = when (settings.nightMode) {
                NightTheme.Dark -> true
                NightTheme.Light -> false
                NightTheme.System -> systemDark
            }
            val view = LocalView.current
            LaunchedEffect(darkTheme) {
                WindowCompat.getInsetsController(window, view).isAppearanceLightStatusBars = !darkTheme
            }

            CompositionLocalProvider(LocalDebugMode provides settings.debugMode) {
                LibrePodsTheme(
                    design = Design(
                        system = settings.designSystem,
                        iconStyle = settings.iconStyle,
                        blurTopBarInMaterial = settings.blurTopBarInMaterial,
                        progressiveBlurEnabled = settings.progressiveBlurTopBar,
                        hazePerformanceMode = settings.hazePerformanceMode,
                        hazeBlurStyle = settings.hazeBlurStyle,
                        colorStyle = settings.colorStyle,
                        paletteStyle = settings.paletteStyle,
                        overrideMaterialColor = settings.overrideMaterialColor,
                        contrastLevel = settings.contrastLevel,
                        amoledMode = settings.amoledMode
                    ),
                    accessibilitySettings = settings.accessibilitySettings,
                    fontSettings = settings.fontSettings,
                    darkTheme = darkTheme
                ) {
                    ColorOsCouiTheme {
                        FeatureHost(
                            feature = feature,
                            requestedMac = requestedMac,
                            serviceFlow = serviceFlow,
                            app = app,
                            onClose = { finish() }
                        )
                    }
                }
            }
        }
    }

    override fun onDestroy() {
        if (serviceBound) {
            runCatching { unbindService(connection) }
            serviceBound = false
        }
        super.onDestroy()
    }
}

@Composable
private fun FeatureHost(
    feature: String,
    requestedMac: String?,
    serviceFlow: MutableStateFlow<LibrePodsService?>,
    app: LibrePodsApplication,
    onClose: () -> Unit
) {
    if (feature == ColorOsFeatureActivity.FEATURE_FIND_MY) {
        ColorOsFindMyGateway(onClose = onClose)
        return
    }

    val service by serviceFlow.collectAsState()
    val devicesMap = service?.devices?.collectAsState()?.value.orEmpty()
    val device = remember(devicesMap, requestedMac) {
        devicesMap.values.filterIsInstance<AppleDevice>().firstOrNull {
            requestedMac == null || it.macAddress.value.equals(requestedMac, ignoreCase = true)
        } ?: devicesMap.values.filterIsInstance<AppleDevice>().firstOrNull()
    }

    if (device == null) {
        if (feature == ColorOsFeatureActivity.FEATURE_RECORDINGS) {
            ColorOsRecorderScreen(
                viewModel = null,
                offlineRepository = app.recordingRepository,
                onBack = onClose
            )
            return
        }
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(COUITheme.colorScheme.backgroundWithCard),
            contentAlignment = Alignment.Center
        ) {
            CircularProgressIndicator()
        }
        return
    }

    val factory: ViewModelProvider.Factory = remember(device) {
        viewModelFactory {
            initializer {
                AppleViewModel(
                    device = device,
                    appDataRepository = app.appDataRepository,
                    recordingRepository = app.recordingRepository,
                    heartRateRepository = app.heartRateRepository
                )
            }
        }
    }
    val appleViewModel: AppleViewModel = viewModel(
        key = "${device.macAddress.value}:${device.connectionNumber}:$feature",
        factory = factory
    )

    var subRoute by remember { mutableStateOf<String?>(null) }
    BackHandler(enabled = subRoute != null) { subRoute = null }

    AnimatedContent(
        targetState = subRoute,
        transitionSpec = {
            val animSpec = tween<androidx.compose.ui.unit.IntOffset>(durationMillis = 320, easing = FastOutSlowInEasing)
            val fadeSpec = tween<Float>(durationMillis = 240, easing = FastOutSlowInEasing)
            if (targetState != null) {
                (slideInHorizontally(animationSpec = animSpec) { it } + fadeIn(tween(180)))
                    .togetherWith(
                        slideOutHorizontally(animationSpec = animSpec) { -(it * 0.25f).toInt() } + fadeOut(fadeSpec)
                    ).apply { targetContentZIndex = 1f }
            } else {
                (slideInHorizontally(animationSpec = animSpec) { -(it * 0.25f).toInt() } + fadeIn(fadeSpec))
                    .togetherWith(
                        slideOutHorizontally(animationSpec = animSpec) { it } + fadeOut(tween(220))
                    ).apply { targetContentZIndex = 0f }
            }
        },
        label = "colorOsFeatureSubRoute"
    ) { activeSub ->
        when (activeSub) {
            "workout" -> ColorOsWorkoutScreen(app = app, onBack = { subRoute = null })
            "ht_diag" -> HeadTrackingDiagnosticsScreen(
                viewModel = appleViewModel,
                navigateBack = { subRoute = null }
            )
            "ha_adj" -> ColorOsHearingAidAdjustmentsScreen(
                viewModel = appleViewModel,
                onBack = { subRoute = null }
            )
            "ha_test" -> ColorOsUpdateHearingTestScreen(
                viewModel = appleViewModel,
                onBack = { subRoute = null }
            )
            else -> when (feature) {
                ColorOsFeatureActivity.FEATURE_EQUALIZER -> ColorOsEqualizerScreen(
                    viewModel = appleViewModel,
                    onBack = onClose
                )
                ColorOsFeatureActivity.FEATURE_HEART_RATE -> ColorOsHeartRateScreen(
                    viewModel = appleViewModel,
                    onBack = onClose,
                    onOpenWorkout = { subRoute = "workout" }
                )
                ColorOsFeatureActivity.FEATURE_HEAD_TRACKING -> ColorOsHeadTrackingScreen(
                    viewModel = appleViewModel,
                    onBack = onClose,
                    onOpenDiagnostics = { subRoute = "ht_diag" }
                )
                "head_tracking_3d" -> HeadTrackingScreen(
                    viewModel = appleViewModel,
                    navigateBack = onClose,
                    navigateToPurchase = {},
                    navigateToDiagnostics = { subRoute = "ht_diag" }
                )
                "heart_rate_full" -> HeartRateRoute(
                    viewModel = appleViewModel,
                    navigateBack = onClose,
                    navigateToWorkout = { subRoute = "workout" }
                )
                "recordings_full" -> RecordingScreenRoute(
                    viewModel = appleViewModel,
                    navigateBack = onClose
                )
                "workout" -> ColorOsWorkoutScreen(
                    app = app,
                    onBack = onClose
                )
                ColorOsFeatureActivity.FEATURE_HEARING_AID -> ColorOsHearingAidScreen(
                    viewModel = appleViewModel,
                    onBack = onClose,
                    onOpenAdjustments = { subRoute = "ha_adj" },
                    onOpenHearingTest = { subRoute = "ha_test" }
                )
                ColorOsFeatureActivity.FEATURE_TRANSPARENCY -> ColorOsTransparencyScreen(
                    device = device,
                    onBack = onClose
                )
                ColorOsFeatureActivity.FEATURE_RECORDINGS -> ColorOsRecorderScreen(
                    viewModel = appleViewModel,
                    onBack = onClose
                )
                else -> onClose()
            }
        }
    }
}
