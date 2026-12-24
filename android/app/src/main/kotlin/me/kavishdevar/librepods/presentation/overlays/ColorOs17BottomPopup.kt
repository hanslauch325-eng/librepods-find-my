package me.kavishdevar.librepods.presentation.overlays

import android.content.Intent
import androidx.annotation.DrawableRes
import androidx.annotation.RawRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.offset
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import me.kavishdevar.librepods.presentation.activities.colorOsContourGlow
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.core.devices.Battery
import me.kavishdevar.librepods.core.devices.BatteryComponent
import me.kavishdevar.librepods.core.devices.BatteryStatus
import me.kavishdevar.librepods.presentation.activities.ColorOsAirPodsSettingsActivity
import me.kavishdevar.librepods.core.R as coreR
import java.util.Locale

private val PopupColorOsTeal = Color(0xFF42A1B6)
private val PopupColorOsRed = Color(0xFFFF4D4F)
private val PopupColorOsGreen = Color(0xFF34C759)

/**
 * 1:1 ColorOS 17 bottom sheet popup matching the native ColorOS AirPods popup:
 * docked full-width dark sheet, AirPods + Case side by side with horizontal battery icons
 * underneath each component, centered device name, and Settings / Done pill buttons.
 */
@Composable
internal fun ColorOs17BottomPopupContent(
    name: String,
    batteries: Set<Battery>,
    @DrawableRes primaryImageRes: Int,
    @DrawableRes caseImageRes: Int?,
    @RawRes videoResId: Int = coreR.raw.airpods_pro_2_prox_loop,
    cardState: ProximityCardState,
    airPodsConnected: Boolean,
    darkTheme: Boolean,
    onConnect: () -> Unit,
    onDismiss: () -> Unit,
    onClosed: () -> Unit
) {
    val context = LocalContext.current
    val isDe = remember { Locale.getDefault().language.equals("de", ignoreCase = true) }
    val visibilityState = remember {
        androidx.compose.animation.core.MutableTransitionState(false).apply { targetState = true }
    }

    LaunchedEffect(cardState) {
        visibilityState.targetState = cardState == ProximityCardState.VISIBLE
    }

    LaunchedEffect(visibilityState.currentState, visibilityState.isIdle) {
        if (!visibilityState.currentState && visibilityState.isIdle && cardState == ProximityCardState.CLOSED) {
            onClosed()
        }
    }

    val cardBg = if (darkTheme) Color(0xFF1C1C1F) else Color(0xFFFFFFFF)
    val fg = if (darkTheme) Color(0xFFF5F5F7) else Color(0xFF181818)
    val secondaryBtnBg = if (darkTheme) Color(0xFF3A3A3E) else Color(0xFFE5E6EA)
    val secondaryBtnFg = if (darkTheme) Color.White else Color(0xFF181818)

    val left = batteries.find { it.component == BatteryComponent.LEFT }
    val right = batteries.find { it.component == BatteryComponent.RIGHT }
    val case = batteries.find { it.component == BatteryComponent.CASE }
    val leftLvl = left?.level?.takeIf { it in 1..100 }
    val rightLvl = right?.level?.takeIf { it in 1..100 }
    val caseLvl = case?.level?.takeIf { it in 1..100 }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .fillMaxSize(),
        contentAlignment = Alignment.BottomCenter
    ) {
        AnimatedVisibility(
            visibleState = visibilityState,
            enter = slideInVertically(
                initialOffsetY = { it },
                animationSpec = spring(
                    dampingRatio = 0.80f,
                    stiffness = Spring.StiffnessMediumLow
                )
            ) + fadeIn(tween(180)),
            exit = slideOutVertically(
                targetOffsetY = { it },
                animationSpec = tween(220)
            ) + fadeOut(tween(180))
        ) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
                color = cardBg,
                shadowElevation = 20.dp
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .navigationBarsPadding()
                        .padding(horizontal = 24.dp)
                        .padding(top = 28.dp, bottom = 22.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    // Rotating 3D AirPods + Case animation (exact same proportions as native ColorOS / LibrePods)
                    val resolvedVideo = remember(videoResId, darkTheme) {
                        if (!darkTheme) return@remember videoResId
                        runCatching {
                            val base = context.resources.getResourceEntryName(videoResId)
                            val darkId = context.resources.getIdentifier("${base}_dark", "raw", context.packageName)
                            if (darkId != 0) darkId else videoResId
                        }.getOrDefault(videoResId)
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(164.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        LoopingVideoView(
                            videoResId = resolvedVideo,
                            modifier = Modifier.height(160.dp)
                        )
                    }

                    Spacer(modifier = Modifier.height(10.dp))

                    // Horizontal ColorOS 17 battery indicators aligned directly under Left bud, Right bud, and Case
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            modifier = Modifier.weight(0.50f),
                            horizontalArrangement = Arrangement.SpaceEvenly,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            if (leftLvl != null) {
                                HorizontalBatteryColumn(
                                    level = leftLvl,
                                    charging = left.status == BatteryStatus.CHARGING ||
                                        left.status == BatteryStatus.OPTIMIZED_CHARGING,
                                    fg = fg
                                )
                            }
                            if (rightLvl != null) {
                                HorizontalBatteryColumn(
                                    level = rightLvl,
                                    charging = right.status == BatteryStatus.CHARGING ||
                                        right.status == BatteryStatus.OPTIMIZED_CHARGING,
                                    fg = fg
                                )
                            }
                        }
                        Box(
                            modifier = Modifier.weight(0.50f),
                            contentAlignment = Alignment.Center
                        ) {
                            if (caseLvl != null) {
                                HorizontalBatteryColumn(
                                    level = caseLvl,
                                    charging = case.status == BatteryStatus.CHARGING ||
                                        case.status == BatteryStatus.OPTIMIZED_CHARGING,
                                    fg = fg
                                )
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(22.dp))

                    // Centered device name only (matching native ColorOS 17 popup)
                    Text(
                        text = name,
                        fontSize = 22.sp,
                        fontWeight = FontWeight.Medium,
                        color = fg,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.Center
                    )

                    Spacer(modifier = Modifier.height(26.dp))

                    // Bottom ColorOS 17 pill buttons: Settings | Done (or Connect) with Bounce + Contour Glow
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        ColorOs17PopupPillButton(
                            text = if (isDe) "Einstellungen" else "Settings",
                            containerColor = secondaryBtnBg,
                            contentColor = secondaryBtnFg,
                            isDark = darkTheme,
                            glowColor = if (darkTheme) Color.White else PopupColorOsTeal,
                            modifier = Modifier.weight(1f),
                            onClick = {
                                runCatching {
                                    context.startActivity(
                                        Intent(context, ColorOsAirPodsSettingsActivity::class.java)
                                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    )
                                }
                                onDismiss()
                            }
                        )

                        ColorOs17PopupPillButton(
                            text = if (airPodsConnected) {
                                if (isDe) "Fertig" else "Done"
                            } else {
                                stringResource(R.string.connect)
                            },
                            containerColor = PopupColorOsTeal,
                            contentColor = Color.White,
                            isDark = darkTheme,
                            glowColor = Color(0xFFD6F7FF),
                            modifier = Modifier.weight(1f),
                            onClick = {
                                if (airPodsConnected) onDismiss() else onConnect()
                            }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ColorOs17PopupPillButton(
    text: String,
    containerColor: Color,
    contentColor: Color,
    isDark: Boolean,
    glowColor: Color,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val density = androidx.compose.ui.platform.LocalDensity.current
    val maxTravelPx = with(density) { 14.dp.toPx() }
    val dragX = remember { androidx.compose.animation.core.Animatable(0f) }
    val dragY = remember { androidx.compose.animation.core.Animatable(0f) }
    var pressed by remember { mutableStateOf(false) }

    val pressScale by androidx.compose.animation.core.animateFloatAsState(
        targetValue = if (pressed) 0.94f else 1f,
        animationSpec = spring(dampingRatio = 0.52f, stiffness = 380f),
        label = "popupBtnBounce"
    )
    val normX = (kotlin.math.abs(dragX.value) / maxTravelPx).coerceIn(0f, 1.2f)
    val normY = (kotlin.math.abs(dragY.value) / maxTravelPx).coerceIn(0f, 1.2f)

    Surface(
        modifier = modifier
            .height(54.dp)
            .graphicsLayer {
                translationX = dragX.value
                translationY = dragY.value
                scaleX = pressScale * (1f + normX * 0.06f - normY * 0.03f)
                scaleY = pressScale * (1f + normY * 0.08f - normX * 0.03f)
            }
            .clip(RoundedCornerShape(27.dp))
            .colorOsContourGlow(
                cornerRadius = 27.dp,
                isDark = isDark,
                ambientBorderAlpha = 0.14f,
                glowColor = glowColor
            )
            .pointerInput(maxTravelPx) {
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
                                releasedInside = kotlin.math.hypot(totalDx.toDouble(), totalDy.toDouble()) < with(density) { 80.dp.toPx() }
                                break
                            }
                            totalDx = change.position.x - down.position.x
                            totalDy = change.position.y - down.position.y
                            val dx = (maxTravelPx * kotlin.math.tanh((totalDx / (maxTravelPx * 2.4f)).toDouble())).toFloat()
                            val dy = (maxTravelPx * kotlin.math.tanh((totalDy / (maxTravelPx * 2.4f)).toDouble())).toFloat()
                            scope.launch {
                                dragX.snapTo(dx)
                                dragY.snapTo(dy)
                            }
                            change.consume()
                        }
                    } finally {
                        pressed = false
                        scope.launch { dragX.animateTo(0f, spring(dampingRatio = 0.46f, stiffness = 320f)) }
                        scope.launch { dragY.animateTo(0f, spring(dampingRatio = 0.46f, stiffness = 320f)) }
                    }
                    if (releasedInside) onClick()
                }
            },
        shape = RoundedCornerShape(27.dp),
        color = containerColor
    ) {
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = text,
                fontSize = 16.sp,
                fontWeight = FontWeight.Medium,
                color = contentColor
            )
        }
    }
}

@Composable
private fun HorizontalBatteryColumn(
    level: Int,
    charging: Boolean,
    fg: Color
) {
    val fillColor = if (level <= 20) PopupColorOsRed else fg
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        // Larger ColorOS 17 battery icon centered directly above the percentage
        Box(
            modifier = Modifier.height(20.dp),
            contentAlignment = Alignment.Center
        ) {
            Canvas(modifier = Modifier.size(width = 30.dp, height = 15.dp)) {
                val bodyW = size.width - 3.6.dp.toPx()
                val bodyH = size.height
                val stroke = 1.3.dp.toPx()
                drawRoundRect(
                    color = fg.copy(alpha = 0.58f),
                    topLeft = Offset(stroke / 2f, stroke / 2f),
                    size = Size(bodyW - stroke, bodyH - stroke),
                    cornerRadius = CornerRadius(3.8.dp.toPx(), 3.8.dp.toPx()),
                    style = Stroke(width = stroke)
                )
                drawRoundRect(
                    color = fg.copy(alpha = 0.58f),
                    topLeft = Offset(bodyW + 1.dp.toPx(), bodyH * 0.28f),
                    size = Size(2.4.dp.toPx(), bodyH * 0.44f),
                    cornerRadius = CornerRadius(1.2.dp.toPx(), 1.2.dp.toPx())
                )
                val pad = 2.6.dp.toPx()
                val maxFillW = (bodyW - pad * 2f).coerceAtLeast(1f)
                val fillW = maxFillW * (level / 100f).coerceIn(0.08f, 1f)
                drawRoundRect(
                    color = fillColor,
                    topLeft = Offset(pad, pad),
                    size = Size(fillW, bodyH - pad * 2f),
                    cornerRadius = CornerRadius(1.8.dp.toPx(), 1.8.dp.toPx())
                )
            }
            if (charging) {
                Canvas(
                    modifier = Modifier
                        .size(width = 10.dp, height = 14.dp)
                        .offset(x = 22.dp)
                ) {
                    val bolt = androidx.compose.ui.graphics.Path().apply {
                        moveTo(size.width * 0.62f, 0f)
                        lineTo(size.width * 0.08f, size.height * 0.54f)
                        lineTo(size.width * 0.48f, size.height * 0.54f)
                        lineTo(size.width * 0.36f, size.height)
                        lineTo(size.width * 0.92f, size.height * 0.44f)
                        lineTo(size.width * 0.52f, size.height * 0.44f)
                        close()
                    }
                    drawPath(bolt, color = fg)
                }
            }
        }
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = "$level",
            fontSize = 16.sp,
            fontWeight = FontWeight.Medium,
            color = if (level <= 20) PopupColorOsRed else fg,
            textAlign = TextAlign.Center
        )
    }
}
