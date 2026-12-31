package me.kavishdevar.librepods.presentation.overlays

import android.content.Context
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import me.kavishdevar.librepods.core.devices.AirPodsModel
import me.kavishdevar.librepods.core.devices.AirPodsSpec
import me.kavishdevar.librepods.core.devices.AirPodsSpecs
import me.kavishdevar.librepods.core.devices.Battery
import me.kavishdevar.librepods.data.app.Design
import me.kavishdevar.librepods.data.app.NightTheme
import me.kavishdevar.librepods.data.app.ProximityCardSettings
import me.kavishdevar.librepods.database.app.AppSettingsEntity
import me.kavishdevar.librepods.presentation.design.LibrePodsTheme
import me.kavishdevar.librepods.services.LibrePodsAccessibilityService
import kotlin.math.roundToInt

enum class ProximityCardState {
    VISIBLE,
    CLOSED
}

@Suppress("unused")
class ProximityCardWindow(
    private var context: Context,
    private var appSettings: AppSettingsEntity
) {
    private var windowManager: WindowManager = context.getSystemService(WindowManager::class.java)
    private var composeView: ComposeView? = null
    private var lifecycleOwner: ProxCardLifecycleOwner? = null

    private var autoCloseHandler: Handler? = null
    private var autoCloseRunnable: Runnable? = null

    private var currentAppSettings by mutableStateOf(appSettings)
    // Keep the rebuilt ColorOS popup tied to the live app toggle, rather than evaluating a
    // cached preference only when the Compose view is first created.
    private var colorOsUiEnabled by mutableStateOf(
        me.kavishdevar.librepods.xposed.coloros.ColorOsIntegrationPrefs.isEnabled(context)
    )

    private var name by mutableStateOf("AirPods Pro2")
    private var batteries by mutableStateOf(emptySet<Battery>())
    private var spec by mutableStateOf(AirPodsSpecs.getSpec(AirPodsModel.AIRPODS_PRO_3))
    private var onConnect: () -> Unit = {}
    private var onUserDismiss: () -> Unit = {}
    private var airPodsConnected by mutableStateOf(false)

    /** Instruction shown after tapping "Connect"; `null` displays the button. */
    private var instructionText by mutableStateOf<String?>(null)

    var usingAccessibilityService by mutableStateOf(false)
        private set

    init {
        usingAccessibilityService = context is LibrePodsAccessibilityService
    }

    var cardState by mutableStateOf(ProximityCardState.CLOSED)
        private set

    private var lastClosedAtMs: Long = 0L

    val isVisible: Boolean
        get() = cardState == ProximityCardState.VISIBLE && composeView?.parent != null && composeView?.visibility == View.VISIBLE

    fun updateContext(context: Context) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            Handler(Looper.getMainLooper()).post { updateContext(context) }
            return
        }

        if (this.context === context) return
        // Window types cannot change in place when accessibility connects or disconnects.
        composeView?.let { view ->
            if (view.parent != null) runCatching { windowManager.removeViewImmediate(view) }
                .onFailure { Log.w("ProximityCardWindow", "Previous overlay detach failed", it) }
        }
        lifecycleOwner?.stop()
        composeView = null
        lifecycleOwner = null
        this.context = context
        this.usingAccessibilityService = context is LibrePodsAccessibilityService
        this.windowManager = context.getSystemService(WindowManager::class.java)
        this.colorOsUiEnabled =
            me.kavishdevar.librepods.xposed.coloros.ColorOsIntegrationPrefs.isEnabled(context)
        if (cardState == ProximityCardState.VISIBLE) {
            setupComposeView()
            attachPopup(allowRetry = true)
        }
    }

    fun updateSettings(appSettings: AppSettingsEntity) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            Handler(Looper.getMainLooper()).post { updateSettings(appSettings) }
            return
        }

        this.appSettings = appSettings
        this.currentAppSettings = appSettings

        updateWindowParams()
    }

    fun updateBatteries(batteries: Set<Battery>) {
        this.batteries = batteries
    }

    fun updateConnectionState(airPodsConnected: Boolean) {
        this.airPodsConnected = airPodsConnected
    }

    fun show(
        name: String = this.name,
        batteries: Set<Battery> = this.batteries,
        spec: AirPodsSpec = AirPodsSpecs.getSpec(AirPodsModel.AIRPODS_PRO_3),
        onConnect: () -> Unit = this.onConnect,
        airPodsConnected: Boolean = this.airPodsConnected,
        instructionText: String? = this.instructionText,
        allowInLandscape: Boolean = false,
        onUserDismiss: () -> Unit = {}
    ) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            Handler(Looper.getMainLooper()).post {
                show(name, batteries, spec, onConnect, airPodsConnected, instructionText, allowInLandscape, onUserDismiss)
            }
            return
        }

        if (!allowInLandscape && me.kavishdevar.librepods.xposed.coloros.isDisplayLandscape(context)) {
            Log.i("ProximityCardWindow", "Suppressing bottom popup in landscape orientation")
            return
        }

        val now = System.currentTimeMillis()
        if (!allowInLandscape &&
            !me.kavishdevar.librepods.xposed.coloros.ColorOsIntegrationPrefs.isEnabled(context) &&
            cardState == ProximityCardState.CLOSED &&
            now - lastClosedAtMs in 0L..2_000L &&
            !confirmedLidClose
        ) {
            Log.d("ProximityCardWindow", "Suppressing rapid bottom popup reopen")
            return
        }

        autoCloseRunnable?.let { autoCloseHandler?.removeCallbacks(it) }
        autoCloseRunnable = null
        confirmedLidClose = false
        this.name = name
        this.batteries = batteries
        this.spec = spec
        this.colorOsUiEnabled =
            me.kavishdevar.librepods.xposed.coloros.ColorOsIntegrationPrefs.isEnabled(context)
        this.onConnect = onConnect
        this.onUserDismiss = onUserDismiss
        this.airPodsConnected = airPodsConnected
        this.instructionText = instructionText

        // If already visible and open, update data in-place without re-triggering overlay animation.
        if (isVisible && cardState == ProximityCardState.VISIBLE) {
            return
        }

        this.cardState = ProximityCardState.VISIBLE

        if (composeView == null) {
            setupComposeView()
        }

        attachPopup(allowRetry = true)
    }

    private fun attachPopup(allowRetry: Boolean) {
        val view = composeView ?: return
        if (cardState != ProximityCardState.VISIBLE) return
        try {
            if (view.parent == null) {
                lifecycleOwner?.start()
                windowManager.addView(view, createLayoutParams())
            } else {
                updateWindowParams()
            }
            view.visibility = View.VISIBLE
            Log.i("ProximityCardWindow", "Bottom popup attached, ColorOS=$colorOsUiEnabled")
        } catch (e: RuntimeException) {
            if (allowRetry && e !is SecurityException) {
                Log.w("ProximityCardWindow", "Retrying popup after window attach failure", e)
                Handler(Looper.getMainLooper()).postDelayed({
                    if (composeView === view && !isVisible) attachPopup(allowRetry = false)
                }, 180L)
            } else {
                Log.e("ProximityCardWindow", "Could not attach bottom popup", e)
                cardState = ProximityCardState.CLOSED
                cleanupAndRemoveView()
            }
        }
    }

    private fun updateWindowParams() {
        if (composeView?.parent != null) {
            val params = createLayoutParams()
            windowManager.updateViewLayout(composeView, params)
        }
    }

    private fun isTablet(): Boolean {
        return (context.resources.configuration.screenLayout and Configuration.SCREENLAYOUT_SIZE_MASK) >= Configuration.SCREENLAYOUT_SIZE_XLARGE
    }

    private fun createLayoutParams(): WindowManager.LayoutParams {
        val windowType = if (context is android.accessibilityservice.AccessibilityService) {
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
        } else {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        }

        val cardSettings = appSettings.proximityCardSettings

        val colorOsMode = me.kavishdevar.librepods.xposed.coloros.ColorOsIntegrationPrefs.isEnabled(context)
        val isTabletDevice = isTablet() && cardSettings.centerOnTablet
        val density = context.resources.displayMetrics.density

        return WindowManager.LayoutParams(
            if (colorOsMode) WindowManager.LayoutParams.MATCH_PARENT else cardSettings.width.toInt(),
            if (colorOsMode) (415f * density).roundToInt() else cardSettings.height.toInt(),
            windowType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_SPLIT_TOUCH or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSPARENT
        ).apply {
            gravity = if (!colorOsMode && isTabletDevice) {
                Gravity.CENTER
            } else {
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            }

            x = 0
            y = if (colorOsMode || isTabletDevice) 0 else cardSettings.offsetY.roundToInt()

            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
    }

    private fun setupComposeView() {
        lifecycleOwner = ProxCardLifecycleOwner()

        composeView = ComposeView(context).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)

            setViewTreeLifecycleOwner(lifecycleOwner)
            setViewTreeSavedStateRegistryOwner(lifecycleOwner)
            setViewTreeViewModelStoreOwner(lifecycleOwner)

            setContent {
                val darkTheme = when (currentAppSettings.nightMode) {
                    NightTheme.Dark -> true
                    NightTheme.Light -> false
                    NightTheme.System -> isSystemInDarkTheme()
                }

                LibrePodsTheme(
                    design = Design(
                        system = currentAppSettings.designSystem,
                        colorStyle = currentAppSettings.colorStyle,
                        overrideMaterialColor = currentAppSettings.overrideMaterialColor,
                        contrastLevel = currentAppSettings.contrastLevel,
                        iconStyle = currentAppSettings.iconStyle
                    ),
                    accessibilitySettings = currentAppSettings.accessibilitySettings,
                    fontSettings = currentAppSettings.fontSettings,
                    darkTheme = darkTheme
                ) {
                    if (colorOsUiEnabled) {
                        ColorOs17BottomPopupContent(
                            name = name,
                            batteries = batteries,
                            modelName = spec.name,
                            cardState = cardState,
                            airPodsConnected = airPodsConnected,
                            darkTheme = darkTheme,
                            onConnect = onConnect,
                            onDismiss = { close(userDismissed = true) },
                            onClosed = { cleanupAndRemoveView() }
                        )
                    } else {
                        ProximityCardContent(
                            name = name,
                            batteries = batteries,
                            settings = appSettings.proximityCardSettings,

                            primaryImageRes = spec.primaryImageRes,
                            caseImageRes = spec.caseImageRes,
                            videoResId = spec.videoResId,

                            cardState = cardState,
                            onConnect = onConnect,
                            onDismiss = { close(userDismissed = true) },
                            onClosed = {
                                cleanupAndRemoveView()
                            },
                            airPodsConnected = airPodsConnected,
                            instructionText = instructionText
                        )
                    }
                }
            }
        }
    }

    private var confirmedLidClose = false

    fun close(lidClosed: Boolean = false, userDismissed: Boolean = false) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            Handler(Looper.getMainLooper()).post { close(lidClosed, userDismissed) }
            return
        }

        autoCloseRunnable?.let { autoCloseHandler?.removeCallbacks(it) }
        if (cardState == ProximityCardState.VISIBLE || isVisible) {
            lastClosedAtMs = System.currentTimeMillis()
        }
        confirmedLidClose = lidClosed
        cardState = ProximityCardState.CLOSED
        if (userDismissed) {
            onUserDismiss()
        }
    }

    private fun cleanupAndRemoveView() {
        if (cardState != ProximityCardState.CLOSED) return
        try {
            composeView?.let { view ->
                if (view.parent != null) {
                    windowManager.removeView(view)
                }
            }
            lifecycleOwner?.stop()
        } catch (e: Exception) {
            Log.e("ProximityCardWindow", "Error removing view: $e")
        } finally {
            composeView = null
            lifecycleOwner = null
            cardState = ProximityCardState.CLOSED
        }
    }
}

private class ProxCardLifecycleOwner: LifecycleOwner, ViewModelStoreOwner, SavedStateRegistryOwner {
    private val savedStateRegistryController = SavedStateRegistryController.create(this)
    private val store = ViewModelStore()

    override val lifecycle: Lifecycle
        field = LifecycleRegistry(this)

    override val savedStateRegistry: SavedStateRegistry
        get() = savedStateRegistryController.savedStateRegistry

    override val viewModelStore: ViewModelStore
        get() = store

    fun start() {
        if (lifecycle.currentState != Lifecycle.State.INITIALIZED) return
        savedStateRegistryController.performRestore(null)
        lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
        lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_START)
        lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
    }

    fun stop() {
        if (lifecycle.currentState == Lifecycle.State.INITIALIZED) {
            store.clear()
            return
        }
        lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
        lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
        lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        store.clear()
    }
}
