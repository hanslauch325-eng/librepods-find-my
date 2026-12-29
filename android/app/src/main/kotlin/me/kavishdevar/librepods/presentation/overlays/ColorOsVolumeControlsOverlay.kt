package me.kavishdevar.librepods.presentation.overlays

import android.content.Context
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.WindowManager
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.scaleIn
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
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
import me.kavishdevar.librepods.core.bluetooth.aacp.types.ControlCommandIdentifier
import me.kavishdevar.librepods.core.devices.AirPodsSpecs
import me.kavishdevar.librepods.core.devices.AppleDevice
import me.kavishdevar.librepods.core.devices.BaseCapability
import me.kavishdevar.librepods.services.LibrePodsAccessibilityService
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Non-Root ColorOS 17 Expanded Volume Slider overlay:
 * Renders two small independent [WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY] circular
 * buttons ("Noise control" & "Conversation") flanking SystemUI's native "Silent mode" button when
 * the ColorOS Expanded Volume Slider is open without native Xposed SystemUI hooks.
 *
 * Because each button is its own compact window (112dp × 116dp), all touches on the volume slider,
 * the centered "Silent mode" button, and the dimmed backdrop pass straight through to SystemUI.
 */
class ColorOsVolumeControlsOverlay(private var context: Context) {
    companion object {
        private const val TAG = "ColorOsVolumeOverlay"
        private const val BUTTON_WIN_WIDTH_DP = 112f
        private const val BUTTON_WIN_HEIGHT_DP = 118f
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var windowManager: WindowManager = context.getSystemService(WindowManager::class.java)

    private var noiseView: ComposeView? = null
    private var noiseLifecycle: OverlayLifecycleOwner? = null
    private var caView: ComposeView? = null
    private var caLifecycle: OverlayLifecycleOwner? = null

    private var activeDevice by mutableStateOf<AppleDevice?>(null)
    private var showTick by mutableIntStateOf(0)
    private var lastAnchorKey: String = ""

    @Volatile
    var isVisible: Boolean = false
        private set

    fun updateContext(newContext: Context) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { updateContext(newContext) }
            return
        }
        hide()
        context = newContext
        windowManager = newContext.getSystemService(WindowManager::class.java)
    }

    fun show(device: AppleDevice, silentButtonRect: Rect?, screenWidth: Int, screenHeight: Int) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { show(device, silentButtonRect, screenWidth, screenHeight) }
            return
        }
        if (context !is LibrePodsAccessibilityService) return

        val density = context.resources.displayMetrics.density
        val winW = (BUTTON_WIN_WIDTH_DP * density).roundToInt()
        val winH = (BUTTON_WIN_HEIGHT_DP * density).roundToInt()

        val spec = AirPodsSpecs.getSpec(device.metadata.value.model)
        val supportsCa = spec == null || BaseCapability.CONVERSATION_AWARENESS in spec.baseCapabilities

        // Compute positions flanking the native centered "Silent mode" button so we form the
        // authentic ColorOS 17 3-button bottom row without overlapping "Silent mode".
        val defaultTop = (screenHeight * 0.775f).roundToInt()
        val silentCentered = silentButtonRect != null &&
            silentButtonRect.centerX() in (screenWidth * 0.34f).roundToInt()..(screenWidth * 0.66f).roundToInt()

        val (noiseX, noiseY, caX, caY) = if (silentButtonRect == null || silentCentered) {
            val rowTop = (silentButtonRect?.top ?: defaultTop)
                .coerceIn((screenHeight * 0.58f).roundToInt(), screenHeight - winH - (16f * density).roundToInt())
            val leftCenter = (screenWidth * 0.185f).roundToInt()
            val rightCenter = (screenWidth * 0.815f).roundToInt()
            Quad(
                (leftCenter - winW / 2).coerceAtLeast(8),
                rowTop,
                (rightCenter - winW / 2).coerceAtMost(screenWidth - winW - 8),
                rowTop
            )
        } else {
            // Native row already has 2+ buttons (Silent mode isn't centered): place cleanly above it.
            val aboveTop = (silentButtonRect.top - winH - (12f * density).roundToInt())
                .coerceAtLeast((screenHeight * 0.56f).roundToInt())
            val leftCenter = (screenWidth * 0.31f).roundToInt()
            val rightCenter = (screenWidth * 0.69f).roundToInt()
            Quad(
                (leftCenter - winW / 2).coerceAtLeast(8),
                aboveTop,
                (rightCenter - winW / 2).coerceAtMost(screenWidth - winW - 8),
                aboveTop
            )
        }

        val anchorKey = "$noiseX,$noiseY,$caX,$caY,$supportsCa,${device.macAddress.value}"
        activeDevice = device

        if (isVisible && anchorKey == lastAnchorKey) {
            return
        }
        lastAnchorKey = anchorKey

        if (isVisible) {
            // Update coordinates smoothly without recreating views
            noiseView?.let { v ->
                if (v.parent != null) {
                    runCatching { windowManager.updateViewLayout(v, makeParams(winW, winH, noiseX, noiseY)) }
                }
            }
            if (supportsCa) {
                if (caView?.parent != null) {
                    runCatching { windowManager.updateViewLayout(caView!!, makeParams(winW, winH, caX, caY)) }
                } else {
                    attachConversationWindow(winW, winH, caX, caY)
                }
            } else {
                detachConversationWindow()
            }
            return
        }

        showTick++
        attachNoiseWindow(winW, winH, noiseX, noiseY)
        if (supportsCa) {
            attachConversationWindow(winW, winH, caX, caY)
        }
        isVisible = noiseView?.parent != null || caView?.parent != null
        if (isVisible) {
            Log.i(TAG, "Shown Non-Root ColorOS volume controls overlay (noise=($noiseX,$noiseY) ca=($caX,$caY))")
        }
    }

    fun hide() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { hide() }
            return
        }
        if (!isVisible && noiseView == null && caView == null) return
        detachNoiseWindow()
        detachConversationWindow()
        isVisible = false
        lastAnchorKey = ""
    }

    private fun makeParams(width: Int, height: Int, x: Int, y: Int): WindowManager.LayoutParams {
        return WindowManager.LayoutParams(
            width,
            height,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            this.x = x
            this.y = y
        }
    }

    private fun attachNoiseWindow(w: Int, h: Int, x: Int, y: Int) {
        detachNoiseWindow()
        val owner = OverlayLifecycleOwner().also { it.start() }
        val view = ComposeView(context).apply {
            setViewTreeLifecycleOwner(owner)
            setViewTreeViewModelStoreOwner(owner)
            setViewTreeSavedStateRegistryOwner(owner)
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setContent {
                val dev = activeDevice ?: return@setContent
                NoiseControlVolumeButton(
                    device = dev,
                    showTick = showTick
                )
            }
        }
        runCatching {
            windowManager.addView(view, makeParams(w, h, x, y))
            noiseView = view
            noiseLifecycle = owner
        }.onFailure {
            Log.w(TAG, "Could not add Noise Control overlay", it)
            owner.destroy()
        }
    }

    private fun detachNoiseWindow() {
        noiseView?.let { v ->
            if (v.parent != null) runCatching { windowManager.removeViewImmediate(v) }
        }
        noiseLifecycle?.destroy()
        noiseView = null
        noiseLifecycle = null
    }

    private fun attachConversationWindow(w: Int, h: Int, x: Int, y: Int) {
        detachConversationWindow()
        val owner = OverlayLifecycleOwner().also { it.start() }
        val view = ComposeView(context).apply {
            setViewTreeLifecycleOwner(owner)
            setViewTreeViewModelStoreOwner(owner)
            setViewTreeSavedStateRegistryOwner(owner)
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setContent {
                val dev = activeDevice ?: return@setContent
                ConversationVolumeButton(
                    device = dev,
                    showTick = showTick
                )
            }
        }
        runCatching {
            windowManager.addView(view, makeParams(w, h, x, y))
            caView = view
            caLifecycle = owner
        }.onFailure {
            Log.w(TAG, "Could not add Conversation overlay", it)
            owner.destroy()
        }
    }

    private fun detachConversationWindow() {
        caView?.let { v ->
            if (v.parent != null) runCatching { windowManager.removeViewImmediate(v) }
        }
        caLifecycle?.destroy()
        caView = null
        caLifecycle = null
    }

    private data class Quad(val a: Int, val b: Int, val c: Int, val d: Int)

    private class OverlayLifecycleOwner : LifecycleOwner, ViewModelStoreOwner, SavedStateRegistryOwner {
        private val lifecycleRegistry = LifecycleRegistry(this)
        private val store = ViewModelStore()
        private val savedStateController = SavedStateRegistryController.create(this)

        override val lifecycle: Lifecycle get() = lifecycleRegistry
        override val viewModelStore: ViewModelStore get() = store
        override val savedStateRegistry: SavedStateRegistry get() = savedStateController.savedStateRegistry

        fun start() {
            savedStateController.performRestore(null)
            lifecycleRegistry.currentState = Lifecycle.State.CREATED
            lifecycleRegistry.currentState = Lifecycle.State.STARTED
            lifecycleRegistry.currentState = Lifecycle.State.RESUMED
        }

        fun destroy() {
            lifecycleRegistry.currentState = Lifecycle.State.DESTROYED
            store.clear()
        }
    }
}

@Composable
private fun NoiseControlVolumeButton(
    device: AppleDevice,
    showTick: Int
) {
    val state by device.state.collectAsState()

    val isDe = remember { Locale.getDefault().language.equals("de", ignoreCase = true) }

    val actualMode = state.controlStates[ControlCommandIdentifier.LISTENING_MODE]
        ?.firstOrNull()?.toInt()?.and(0xFF) ?: 2
    val allowOff = device.allowsOff()

    var optimisticMode by remember { mutableIntStateOf(-1) }
    var optimisticAt by remember { mutableLongStateOf(0L) }
    val candidateMode = if (optimisticMode in 1..4 && System.currentTimeMillis() - optimisticAt < 2_500L) {
        optimisticMode
    } else {
        actualMode
    }
    val displayMode = if (candidateMode == 1 && !allowOff) 0 else candidateMode
    val isActive = displayMode != 1
    val title = if (isDe) "Geräuschkontr." else "Noise control"
    val subtitle = when (displayMode) {
        0 -> "—"
        1 -> if (isDe) "Aus" else "Off"
        4 -> if (isDe) "Adaptiv" else "Adaptive"
        3 -> if (isDe) "Transparenz" else "Transparency"
        else -> if (isDe) "Ein" else "On"
    }

    VolumeCircleTile(
        showTick = showTick,
        active = isActive,
        title = title,
        subtitle = subtitle,
        onClick = {
            val mask = device.listeningCycle()
            val cycleOrder = buildList {
                if ((mask and 0x02) != 0) add(2) // ANC
                if ((mask and 0x08) != 0) add(4) // Adaptive
                if ((mask and 0x04) != 0) add(3) // Transparency
                if ((mask and 0x01) != 0 && allowOff) add(1) // Off
            }.ifEmpty { listOf(2, 4, 3) }
            val idx = cycleOrder.indexOf(displayMode)
            val nextMode = if (idx >= 0) cycleOrder[(idx + 1) % cycleOrder.size] else cycleOrder.first()
            optimisticMode = nextMode
            optimisticAt = System.currentTimeMillis()
            device.setControlCommand(ControlCommandIdentifier.LISTENING_MODE, byteArrayOf(nextMode.toByte()))
        },
        icon = { tint ->
            NoiseControlGlyph(mode = displayMode, tint = tint)
        }
    )
}

@Composable
private fun ConversationVolumeButton(
    device: AppleDevice,
    showTick: Int
) {
    val state by device.state.collectAsState()
    val isDe = remember { Locale.getDefault().language.equals("de", ignoreCase = true) }

    val actualOn = state.controlStates[ControlCommandIdentifier.CONVERSATION_DETECT_CONFIG]
        ?.firstOrNull()?.toInt() == 1
    var optimisticOn by remember { mutableStateOf<Boolean?>(null) }
    var optimisticAt by remember { mutableLongStateOf(0L) }
    val displayOn = optimisticOn?.takeIf { System.currentTimeMillis() - optimisticAt < 2_500L } ?: actualOn

    val title = if (isDe) "Konversation" else "Conversation"
    val subtitle = if (displayOn) {
        if (isDe) "Ein" else "On"
    } else {
        if (isDe) "Aus" else "Off"
    }

    VolumeCircleTile(
        showTick = showTick,
        active = displayOn,
        title = title,
        subtitle = subtitle,
        onClick = {
            val next = !displayOn
            optimisticOn = next
            optimisticAt = System.currentTimeMillis()
            device.setControlCommand(
                ControlCommandIdentifier.CONVERSATION_DETECT_CONFIG,
                byteArrayOf(if (next) 0x01 else 0x02)
            )
        },
        icon = { tint ->
            ConversationGlyph(tint = tint)
        }
    )
}

@Composable
private fun VolumeCircleTile(
    showTick: Int,
    active: Boolean,
    title: String,
    subtitle: String,
    onClick: () -> Unit,
    icon: @Composable (Color) -> Unit
) {
    var visible by remember(showTick) { mutableStateOf(false) }
    LaunchedEffect(showTick) { visible = true }

    val activeBrush = remember {
        Brush.verticalGradient(
            colors = listOf(
                Color(0xFFECEEF1),
                Color(0xFFC4C8CE)
            )
        )
    }
    val inactiveBrush = remember {
        Brush.verticalGradient(
            colors = listOf(
                Color(0xD62A2A2E),
                Color(0xE01F1F23)
            )
        )
    }
    val borderColor = if (active) Color.White.copy(alpha = 0.78f) else Color.White.copy(alpha = 0.18f)
    val iconTint = if (active) Color(0xFF0A7AFF) else Color(0xFFE5E5EA)

    Box(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter
    ) {
        AnimatedVisibility(
            visible = visible,
            enter = fadeIn(tween(150)) + scaleIn(initialScale = 0.88f, animationSpec = tween(170))
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Top,
                modifier = Modifier
                    .width(108.dp)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = onClick
                    )
            ) {
                Box(
                    modifier = Modifier
                        .size(56.dp)
                        .clip(CircleShape)
                        .background(if (active) activeBrush else inactiveBrush)
                        .border(width = 1.dp, color = borderColor, shape = CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    icon(iconTint)
                }
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = title,
                    color = Color.White,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center
                )
                Text(
                    text = subtitle,
                    color = Color.White.copy(alpha = 0.68f),
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Normal,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center
                )
            }
        }
    }
}

/**
 * ColorOS 17 style ANC / Adaptive / Transparency silhouette glyph.
 */
@Composable
private fun NoiseControlGlyph(mode: Int, tint: Color) {
    Canvas(modifier = Modifier.size(25.dp)) {
        val w = size.width
        val h = size.height
        val stroke = Stroke(width = w * 0.085f, cap = StrokeCap.Round, join = StrokeJoin.Round)

        // Head circle
        drawCircle(
            color = tint,
            radius = w * 0.16f,
            center = Offset(w * 0.50f, h * 0.34f)
        )
        // Shoulders arc
        val body = Path().apply {
            moveTo(w * 0.24f, h * 0.80f)
            cubicTo(w * 0.24f, h * 0.56f, w * 0.76f, h * 0.56f, w * 0.76f, h * 0.80f)
            close()
        }
        drawPath(path = body, color = tint)

        // Outer acoustic ring around head (ColorOS style)
        when (mode) {
            2 -> {
                // Noise Canceling: solid protective outer arc + diagonal block line
                drawArc(
                    color = tint,
                    startAngle = -140f,
                    sweepAngle = 220f,
                    useCenter = false,
                    topLeft = Offset(w * 0.16f, h * 0.08f),
                    size = Size(w * 0.68f, h * 0.68f),
                    style = stroke
                )
                drawLine(
                    color = tint,
                    start = Offset(w * 0.20f, h * 0.18f),
                    end = Offset(w * 0.82f, h * 0.80f),
                    strokeWidth = w * 0.085f,
                    cap = StrokeCap.Round
                )
            }
            4 -> {
                // Adaptive: dual balanced arcs on both sides
                drawArc(
                    color = tint,
                    startAngle = 140f,
                    sweepAngle = 80f,
                    useCenter = false,
                    topLeft = Offset(w * 0.12f, h * 0.12f),
                    size = Size(w * 0.76f, h * 0.62f),
                    style = stroke
                )
                drawArc(
                    color = tint,
                    startAngle = -40f,
                    sweepAngle = 80f,
                    useCenter = false,
                    topLeft = Offset(w * 0.12f, h * 0.12f),
                    size = Size(w * 0.76f, h * 0.62f),
                    style = stroke
                )
            }
            3 -> {
                // Transparency: open inward waves on right side
                drawArc(
                    color = tint,
                    startAngle = -45f,
                    sweepAngle = 90f,
                    useCenter = false,
                    topLeft = Offset(w * 0.24f, h * 0.14f),
                    size = Size(w * 0.56f, h * 0.52f),
                    style = stroke
                )
                drawArc(
                    color = tint,
                    startAngle = -50f,
                    sweepAngle = 100f,
                    useCenter = false,
                    topLeft = Offset(w * 0.10f, h * 0.06f),
                    size = Size(w * 0.80f, h * 0.68f),
                    style = stroke
                )
            }
            else -> {
                // Off: subtle outline circle
                drawArc(
                    color = tint.copy(alpha = 0.55f),
                    startAngle = -140f,
                    sweepAngle = 220f,
                    useCenter = false,
                    topLeft = Offset(w * 0.16f, h * 0.08f),
                    size = Size(w * 0.68f, h * 0.68f),
                    style = stroke
                )
            }
        }
    }
}

/**
 * ColorOS 17 style Conversation Awareness glyph (person speaking with sound waves).
 */
@Composable
private fun ConversationGlyph(tint: Color) {
    Canvas(modifier = Modifier.size(25.dp)) {
        val w = size.width
        val h = size.height
        val stroke = Stroke(width = w * 0.085f, cap = StrokeCap.Round, join = StrokeJoin.Round)

        // Head slightly left
        drawCircle(
            color = tint,
            radius = w * 0.155f,
            center = Offset(w * 0.38f, h * 0.35f)
        )
        // Shoulders
        val body = Path().apply {
            moveTo(w * 0.14f, h * 0.80f)
            cubicTo(w * 0.14f, h * 0.57f, w * 0.62f, h * 0.57f, w * 0.62f, h * 0.80f)
            close()
        }
        drawPath(path = body, color = tint)

        // Speech waves radiating to the right
        drawArc(
            color = tint,
            startAngle = -38f,
            sweepAngle = 76f,
            useCenter = false,
            topLeft = Offset(w * 0.44f, h * 0.22f),
            size = Size(w * 0.26f, h * 0.32f),
            style = stroke
        )
        drawArc(
            color = tint,
            startAngle = -44f,
            sweepAngle = 88f,
            useCenter = false,
            topLeft = Offset(w * 0.50f, h * 0.14f),
            size = Size(w * 0.36f, h * 0.48f),
            style = stroke
        )
    }
}
