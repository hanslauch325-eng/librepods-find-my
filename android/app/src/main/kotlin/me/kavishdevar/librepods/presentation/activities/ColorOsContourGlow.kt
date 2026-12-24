package me.kavishdevar.librepods.presentation.activities

import android.graphics.RuntimeShader
import android.os.Build
import android.view.HapticFeedbackConstants
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.OverscrollEffect
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sign

/**
 * Genuine GPU AGSL RuntimeShader reproducing ColorOS 17's Luminous Engine Contour Glow
 * (COUISpotLightEffect): crisp luminous perimeter rim focused at the touch point,
 * zero static box outline on idle cards, soft finger-following surface reflection,
 * and smooth ColorOS 17 release fade.
 */
private const val COLOROS_CONTOUR_GLOW_AGSL = """
uniform float2 uSize;
uniform float2 uTouch;
uniform float uCorner;
uniform float uPress;
uniform float uBorderWidth;
uniform float uAmbient;
uniform float4 uGlowColor;

float sdRoundedBox(float2 p, float2 b, float r) {
    float2 q = abs(p) - b + r;
    return min(max(q.x, q.y), 0.0) + length(max(q, 0.0)) - r;
}

half4 main(float2 fragCoord) {
    float2 halfSize = uSize * 0.5;
    float r = min(uCorner, min(halfSize.x, halfSize.y));
    float2 p = fragCoord - halfSize;
    float d = sdRoundedBox(p, halfSize, r);

    if (d > 0.5) {
        return half4(0.0);
    }

    // Crisp inner perimeter rim
    float edgeDist = abs(d + uBorderWidth * 0.55);
    float rim = 1.0 - smoothstep(0.0, uBorderWidth, edgeDist);

    // Optional ambient glass edge (used on floating glass buttons only, 0 on flat cards)
    float topBias = clamp(1.0 - (fragCoord.y / max(uSize.y, 1.0)) * 1.4, 0.0, 1.0);
    float ambientRim = rim * uAmbient * (0.35 + 0.65 * topBias);

    // Finger-tracking luminous contour glow
    float touchDist = length(fragCoord - uTouch);
    float rimSpread = clamp(max(uSize.x, uSize.y) * 0.52, 160.0, 420.0);
    float spotSpread = clamp(min(uSize.x, uSize.y) * 0.95, 110.0, 260.0);

    float contourArc = exp(-(touchDist * touchDist) / (rimSpread * rimSpread * 0.45));
    float wideContour = exp(-touchDist / (rimSpread * 1.35));
    float pressRim = rim * uPress * (0.14 + 0.86 * contourArc);

    // Soft inward halo bleeding from the lit edge
    float edgeBleed = (1.0 - smoothstep(0.0, uBorderWidth * 6.5, -d)) * uPress * wideContour * 0.22;

    // Gentle radial surface spotlight under finger
    float spot = exp(-(touchDist * touchDist) / (spotSpread * spotSpread * 0.7)) * uPress * 0.11;

    float alpha = clamp(ambientRim + pressRim * 0.95 + edgeBleed + spot, 0.0, 0.95);
    return half4(uGlowColor.rgb * alpha, alpha);
}
"""

/**
 * Applies ColorOS 17 finger-tracking GPU Contour Glow to any rounded card, button, or pill
 * without intercepting child click, drag, or scroll gestures.
 */
internal fun Modifier.colorOsContourGlow(
    cornerRadius: Dp = 20.dp,
    isDark: Boolean? = null,
    ambientBorderAlpha: Float = 0f,
    glowColor: Color? = null,
    enabled: Boolean = true
): Modifier = composed {
    if (!enabled || Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return@composed this

    val dark = isDark ?: isSystemInDarkTheme()
    val effectiveGlow = glowColor ?: if (dark) Color(0xFFFFFFFF) else Color(0xFF00A2C7)
    val density = LocalDensity.current
    val cornerPx = with(density) { cornerRadius.toPx() }
    val borderPx = with(density) { 1.0.dp.toPx() }

    val shader = remember { RuntimeShader(COLOROS_CONTOUR_GLOW_AGSL) }
    var touchPos by remember { mutableStateOf(Offset.Zero) }
    var isPressed by remember { mutableStateOf(false) }

    val pressIntensity by animateFloatAsState(
        targetValue = if (isPressed) 1f else 0f,
        animationSpec = if (isPressed) tween(durationMillis = 75) else tween(durationMillis = 340),
        label = "contourGlowPress"
    )

    this
        .pointerInput(Unit) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                touchPos = down.position
                isPressed = true
                try {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        val active = event.changes.firstOrNull { it.pressed }
                        if (active == null) break
                        touchPos = active.position
                    }
                } finally {
                    isPressed = false
                }
            }
        }
        .drawWithContent {
            drawContent()
            if (size.width > 1f && size.height > 1f && (ambientBorderAlpha > 0f || pressIntensity > 0.004f)) {
                shader.setFloatUniform("uSize", size.width, size.height)
                shader.setFloatUniform(
                    "uTouch",
                    if (touchPos == Offset.Zero) size.width * 0.5f else touchPos.x,
                    if (touchPos == Offset.Zero) size.height * 0.5f else touchPos.y
                )
                shader.setFloatUniform("uCorner", cornerPx)
                shader.setFloatUniform("uPress", pressIntensity)
                shader.setFloatUniform("uBorderWidth", borderPx)
                shader.setFloatUniform("uAmbient", if (dark) ambientBorderAlpha else ambientBorderAlpha * 0.55f)
                shader.setFloatUniform(
                    "uGlowColor",
                    effectiveGlow.red,
                    effectiveGlow.green,
                    effectiveGlow.blue,
                    effectiveGlow.alpha
                )
                drawRect(brush = ShaderBrush(shader), size = size)
            }
        }
}

/**
 * ColorOS 17 elastic spring bounce scroll container using Compose's real OverscrollEffect
 * pipeline so both drag-overscroll and fast-fling bounces at top/bottom always trigger cleanly.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ColorOsBounceScrollColumn(
    modifier: Modifier = Modifier,
    scrollState: ScrollState = rememberScrollState(),
    content: @Composable ColumnScope.() -> Unit
) {
    val scope = rememberCoroutineScope()
    val overscrollY = remember { Animatable(0f) }
    val density = LocalDensity.current
    val maxBouncePx = with(density) { 76.dp.toPx() }

    val bounceEffect = remember(maxBouncePx) {
        object : OverscrollEffect {
            override fun applyToScroll(
                delta: Offset,
                source: NestedScrollSource,
                performScroll: (Offset) -> Offset
            ): Offset {
                var remaining = delta
                val cur = overscrollY.value
                if (source == NestedScrollSource.UserInput && abs(cur) > 0.5f && sign(delta.y) != sign(cur)) {
                    val unwind = delta.y * 0.45f
                    val next = if (sign(cur + unwind) != sign(cur)) 0f else cur + unwind
                    scope.launch { overscrollY.snapTo(next) }
                    val usedY = if (next == 0f) -cur / 0.45f else delta.y
                    remaining = Offset(delta.x, delta.y - usedY)
                }

                val consumed = performScroll(remaining)
                val leftY = remaining.y - consumed.y

                if (source == NestedScrollSource.UserInput && abs(leftY) > 0.1f) {
                    val now = overscrollY.value
                    val damping = (1f - (abs(now) / (maxBouncePx * 1.4f)).coerceIn(0f, 0.88f)) * 0.28f
                    val target = (now + leftY * damping).coerceIn(-maxBouncePx, maxBouncePx)
                    scope.launch { overscrollY.snapTo(target) }
                    return delta
                }
                return consumed
            }

            override suspend fun applyToFling(
                velocity: Velocity,
                performFling: suspend (Velocity) -> Velocity
            ) {
                if (abs(overscrollY.value) > 0.5f) {
                    overscrollY.animateTo(
                        targetValue = 0f,
                        animationSpec = spring(
                            dampingRatio = 0.84f,
                            stiffness = 360f
                        )
                    )
                    return
                }
                val consumed = performFling(velocity)
                val remainingY = velocity.y - consumed.y
                if (abs(remainingY) > 320f) {
                    val impulse = (remainingY * 0.016f).coerceIn(-maxBouncePx * 0.35f, maxBouncePx * 0.35f)
                    overscrollY.animateTo(
                        targetValue = impulse,
                        animationSpec = tween(durationMillis = 75)
                    )
                    overscrollY.animateTo(
                        targetValue = 0f,
                        animationSpec = spring(
                            dampingRatio = 0.82f,
                            stiffness = 350f
                        )
                    )
                }
            }

            override val isInProgress: Boolean
                get() = abs(overscrollY.value) > 0.5f

            @Deprecated("Compose OverscrollEffect compatibility")
            override val effectModifier: Modifier = Modifier.graphicsLayer {
                translationY = overscrollY.value
            }
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .graphicsLayer { translationY = overscrollY.value }
            .verticalScroll(state = scrollState, overscrollEffect = bounceEffect),
        content = content
    )
}

/**
 * Authentic ColorOS 17 COUISwitch with 50x28dp pill track, elastic thumb squish on press,
 * and ColorOS spring slide physics.
 */
@Composable
internal fun ColorOsSwitch(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    enabled: Boolean = true,
    isDark: Boolean = isSystemInDarkTheme(),
    accentColor: Color = Color(0xFF00A2C7)
) {
    val view = LocalView.current
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()

    val thumbOffset by animateDpAsState(
        targetValue = if (checked) 22.dp else 0.dp,
        animationSpec = spring(
            dampingRatio = 0.72f,
            stiffness = 460f
        ),
        label = "couiSwitchSlide"
    )
    val thumbWidth by animateDpAsState(
        targetValue = if (pressed && enabled) 26.dp else 22.dp,
        animationSpec = spring(
            dampingRatio = 0.68f,
            stiffness = 500f
        ),
        label = "couiSwitchSquish"
    )
    val trackColor = when {
        checked -> accentColor
        isDark -> Color(0xFF3A3A3E)
        else -> Color(0xFFD5D8DE)
    }

    Box(
        modifier = Modifier
            .width(50.dp)
            .height(28.dp)
            .alpha(if (enabled) 1f else 0.38f)
            .clip(RoundedCornerShape(14.dp))
            .background(trackColor)
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                enabled = enabled
            ) {
                view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                onCheckedChange(!checked)
            }
            .padding(3.dp),
        contentAlignment = Alignment.CenterStart
    ) {
        val xShift = if (checked && thumbWidth > 22.dp) thumbOffset - (thumbWidth - 22.dp) else thumbOffset
        Box(
            modifier = Modifier
                .offset(x = xShift)
                .width(thumbWidth)
                .height(22.dp)
                .shadow(elevation = 2.dp, shape = CircleShape)
                .clip(CircleShape)
                .background(Color.White)
        )
    }
}

/**
 * Authentic ColorOS 17 Pill Slider with elastic press-expansion, step dots, haptic ticks,
 * and finger-tracking GPU AGSL Contour Glow.
 */
@Composable
internal fun ColorOs17PillSlider(
    value: Float,
    onValueChange: (Float) -> Unit,
    onValueChangeFinished: () -> Unit,
    valueRange: ClosedFloatingPointRange<Float> = 0f..100f,
    enabled: Boolean = true,
    isDark: Boolean = isSystemInDarkTheme(),
    accentColor: Color = Color(0xFF00A2C7),
    tickFractions: List<Float> = emptyList(),
    snapFraction: Float? = null,
    modifier: Modifier = Modifier
) {
    val view = LocalView.current
    var isDragging by remember { mutableStateOf(false) }
    var lastHapticStep by remember { mutableIntStateOf(-1) }
    var sliderWidthPx by remember { mutableFloatStateOf(1f) }

    val pillHeight by animateDpAsState(
        targetValue = if (isDragging && enabled) 30.dp else 24.dp,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioMediumBouncy,
            stiffness = Spring.StiffnessMedium
        ),
        label = "pillSliderHeight"
    )

    val span = (valueRange.endInclusive - valueRange.start).coerceAtLeast(0.0001f)
    val fraction = ((value - valueRange.start) / span).coerceIn(0f, 1f)

    fun updateFromX(x: Float) {
        if (!enabled) return
        var frac = (x / sliderWidthPx).coerceIn(0f, 1f)
        if (snapFraction != null && abs(frac - snapFraction) < 0.025f) {
            frac = snapFraction
        }
        val mapped = (valueRange.start + frac * span).coerceIn(valueRange.start, valueRange.endInclusive)
        val step = (frac * 20f).roundToInt()
        if (step != lastHapticStep) {
            lastHapticStep = step
            view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        }
        onValueChange(mapped)
    }

    val trackColor = if (isDark) Color(0xFF2C2C30) else Color(0xFFE3E5EA)
    val fillAlpha = if (enabled) 1f else 0.38f

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(42.dp),
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(pillHeight)
                .colorOsContourGlow(
                    cornerRadius = pillHeight / 2f,
                    isDark = isDark,
                    ambientBorderAlpha = 0.06f,
                    glowColor = if (isDark) Color(0xFFD6F7FF) else accentColor,
                    enabled = enabled
                )
                .pointerInput(enabled, valueRange) {
                    if (!enabled) return@pointerInput
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        sliderWidthPx = size.width.toFloat().coerceAtLeast(1f)
                        isDragging = true
                        updateFromX(down.position.x)
                        down.consume()
                        try {
                            while (true) {
                                val event = awaitPointerEvent()
                                val change = event.changes.firstOrNull { it.id == down.id }
                                    ?: event.changes.firstOrNull()
                                    ?: break
                                if (!change.pressed) break
                                updateFromX(change.position.x)
                                change.consume()
                            }
                        } finally {
                            isDragging = false
                            onValueChangeFinished()
                        }
                    }
                }
        ) {
            Canvas(modifier = Modifier.fillMaxWidth().height(pillHeight)) {
                sliderWidthPx = size.width.coerceAtLeast(1f)
                val h = size.height
                val r = h / 2f
                val corner = CornerRadius(r, r)

                drawRoundRect(
                    color = trackColor.copy(alpha = if (enabled) 1f else 0.55f),
                    size = size,
                    cornerRadius = corner
                )

                val fillW = (h + (size.width - h) * fraction).coerceIn(h, size.width)
                clipRect(0f, 0f, size.width, h) {
                    drawRoundRect(
                        color = accentColor.copy(alpha = fillAlpha),
                        topLeft = Offset.Zero,
                        size = Size(fillW, h),
                        cornerRadius = corner
                    )
                }

                val dotR = 2.1.dp.toPx()
                for (tf in tickFractions) {
                    val clamped = tf.coerceIn(0f, 1f)
                    val cx = r + (size.width - h) * clamped
                    val isCovered = cx <= fillW - r * 0.4f
                    drawCircle(
                        color = if (isCovered) {
                            Color.White.copy(alpha = 0.55f * fillAlpha)
                        } else if (isDark) {
                            Color.White.copy(alpha = 0.24f * fillAlpha)
                        } else {
                            Color.Black.copy(alpha = 0.22f * fillAlpha)
                        },
                        radius = dotR,
                        center = Offset(cx, h / 2f)
                    )
                }
            }
        }
    }
}
