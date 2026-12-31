package me.kavishdevar.librepods.presentation.overlays

import android.content.Intent
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.Drawable
import android.widget.ImageView
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectVerticalDragGestures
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import kotlin.math.roundToInt
import io.github.suqi8.coui.kmp.basic.Button
import io.github.suqi8.coui.kmp.basic.ButtonDefaults
import io.github.suqi8.coui.kmp.basic.Text
import io.github.suqi8.coui.kmp.theme.COUITheme
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.core.devices.Battery
import me.kavishdevar.librepods.core.devices.BatteryComponent
import me.kavishdevar.librepods.core.devices.BatteryStatus
import me.kavishdevar.librepods.presentation.activities.ColorOsAirPodsSettingsActivity
import me.kavishdevar.librepods.presentation.activities.ColorOsCouiTheme
import java.util.Locale

/**
 * Authentic COUI 17 bottom sheet popup matching the native ColorOS 17 AirPods popup:
 * docked full-width COUI surface, animated AirPods and case, centered horizontal battery
 * icons underneath each component, centered device name, and genuine COUI 17 capsule buttons
 * with COUITouchMotionAnimator drag-stretch, edge lighting, inner shadow & touch spotlight.
 */
@Composable
internal fun ColorOs17BottomPopupContent(
    name: String,
    batteries: Set<Battery>,
    modelName: String,
    cardState: ProximityCardState,
    airPodsConnected: Boolean,
    darkTheme: Boolean,
    onConnect: () -> Unit,
    onDismiss: () -> Unit,
    onClosed: () -> Unit
) {
    ColorOsCouiTheme {
        val context = LocalContext.current
        val colors = COUITheme.colorScheme
        val isDe = remember { Locale.getDefault().language.equals("de", ignoreCase = true) }
        val visibilityState = remember {
            MutableTransitionState(false).apply { targetState = true }
        }

        val scope = rememberCoroutineScope()
        val density = LocalDensity.current
        val dismissThresholdPx = remember(density) { with(density) { 72.dp.toPx() } }
        val flingVelocityThresholdPx = remember(density) { with(density) { 450.dp.toPx() } }
        val dragOffsetY = remember { Animatable(0f) }

        LaunchedEffect(cardState) {
            if (cardState == ProximityCardState.VISIBLE) {
                dragOffsetY.snapTo(0f)
            }
            visibilityState.targetState = cardState == ProximityCardState.VISIBLE
        }

        LaunchedEffect(visibilityState.currentState, visibilityState.isIdle) {
            if (!visibilityState.currentState && visibilityState.isIdle && cardState == ProximityCardState.CLOSED) {
                onClosed()
            }
        }

        val cardBg = colors.surface
        val fg = colors.labelPrimary

        val left = batteries.find { it.component == BatteryComponent.LEFT }
        val right = batteries.find { it.component == BatteryComponent.RIGHT }
        val case = batteries.find { it.component == BatteryComponent.CASE }
        val leftLvl = left?.level?.takeIf { it in 1..100 }
        val rightLvl = right?.level?.takeIf { it in 1..100 }
        val liveCaseLvl = case?.takeIf { it.level in 1..100 && it.status != BatteryStatus.DISCONNECTED }?.level
        val keepAliveManager = remember(context) {
            (context.applicationContext as? me.kavishdevar.librepods.LibrePodsApplication)?.ownerKeepAliveManager
        }
        val keepAliveState = keepAliveManager?.state?.collectAsState()?.value
        val bestExactCase = keepAliveState?.let { keepAliveManager.bestExactCaseBattery() }
        val (caseLvl, caseChg) = when {
            liveCaseLvl != null && (bestExactCase == null || (case?.timestamp ?: 0L) >= bestExactCase.timestampMs) ->
                liveCaseLvl to (case?.status == BatteryStatus.CHARGING || case?.status == BatteryStatus.OPTIMIZED_CHARGING)
            bestExactCase != null && bestExactCase.isExact ->
                bestExactCase.percent to (bestExactCase.chargingStatus == BatteryStatus.CHARGING || bestExactCase.chargingStatus == BatteryStatus.OPTIMIZED_CHARGING)
            case != null && case.level in 1..100 ->
                case.level to false
            else -> null to false
        }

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
                    animationSpec = tween(180)
                ) + fadeIn(tween(100)),
                exit = slideOutVertically(
                    targetOffsetY = { it },
                    animationSpec = tween(160)
                ) + fadeOut(tween(100))
            ) {
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .offset { IntOffset(0, dragOffsetY.value.roundToInt().coerceAtLeast(0)) }
                        .pointerInput(onDismiss) {
                            val velocityTracker = VelocityTracker()
                            detectVerticalDragGestures(
                                onDragStart = {
                                    velocityTracker.resetTracking()
                                },
                                onVerticalDrag = { change, dragAmount ->
                                    velocityTracker.addPosition(change.uptimeMillis, change.position)
                                    val next = (dragOffsetY.value + dragAmount).coerceAtLeast(0f)
                                    if (next > 0f || dragAmount > 0f) {
                                        change.consume()
                                        scope.launch { dragOffsetY.snapTo(next) }
                                    }
                                },
                                onDragEnd = {
                                    val velocityY = velocityTracker.calculateVelocity().y
                                    if (dragOffsetY.value >= dismissThresholdPx ||
                                        (dragOffsetY.value > dismissThresholdPx * 0.35f && velocityY >= flingVelocityThresholdPx)
                                    ) {
                                        onDismiss()
                                    } else {
                                        scope.launch {
                                            dragOffsetY.animateTo(
                                                0f,
                                                animationSpec = spring(
                                                    dampingRatio = Spring.DampingRatioMediumBouncy,
                                                    stiffness = Spring.StiffnessMedium
                                                )
                                            )
                                        }
                                    }
                                },
                                onDragCancel = {
                                    scope.launch {
                                        dragOffsetY.animateTo(
                                            0f,
                                            animationSpec = spring(
                                                dampingRatio = Spring.DampingRatioMediumBouncy,
                                                stiffness = Spring.StiffnessMedium
                                            )
                                        )
                                    }
                                }
                            )
                        },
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
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(164.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            ColorOsPopupArtwork(modelName)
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
                                        fg = fg,
                                        lowColor = colors.error
                                    )
                                }
                                if (rightLvl != null) {
                                    HorizontalBatteryColumn(
                                        level = rightLvl,
                                        charging = right.status == BatteryStatus.CHARGING ||
                                            right.status == BatteryStatus.OPTIMIZED_CHARGING,
                                        fg = fg,
                                        lowColor = colors.error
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
                                        charging = caseChg,
                                        fg = fg,
                                        lowColor = colors.error
                                    )
                                }
                            }
                        }

                        Spacer(modifier = Modifier.height(22.dp))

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

                        // Genuine COUI 17 capsule buttons (COUITouchMotionAnimator stretch + material edge lighting)
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Button(
                                onClick = {
                                    runCatching {
                                        context.startActivity(
                                            Intent(context, ColorOsAirPodsSettingsActivity::class.java)
                                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                        )
                                    }
                                    onDismiss()
                                },
                                colors = ButtonDefaults.buttonColors(),
                                materialBackdrop = false,
                                minHeight = 48.dp,
                                modifier = Modifier
                                    .weight(1f)
                                    .height(48.dp)
                            ) {
                                Text(
                                    text = if (isDe) "Einstellungen" else "Settings",
                                    style = COUITheme.textStyles.buttonM,
                                )
                            }

                            Button(
                                onClick = {
                                    if (airPodsConnected) onDismiss() else onConnect()
                                },
                                colors = ButtonDefaults.buttonColorsPrimary(),
                                materialBackdrop = false,
                                minHeight = 48.dp,
                                modifier = Modifier
                                    .weight(1f)
                                    .height(48.dp)
                            ) {
                                Text(
                                    text = if (airPodsConnected) {
                                        if (isDe) "Fertig" else "Done"
                                    } else {
                                        stringResource(R.string.connect)
                                    },
                                    style = COUITheme.textStyles.buttonM,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun HorizontalBatteryColumn(
    level: Int,
    charging: Boolean,
    fg: Color,
    lowColor: Color
) {
    val fillColor = if (level <= 20) lowColor else fg
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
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
                    val bolt = Path().apply {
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
            color = if (level <= 20) lowColor else fg,
            textAlign = TextAlign.Center
        )
    }
}


@Composable
private fun ColorOsPopupArtwork(modelName: String) {
    // Always use the bundled ColorOS-17 recreation. The OEM drawable fallback could show a
    // different AirPods/Case model depending on the installed MyDevices version. LoopingVideoView
    // mutes the source explicitly, so this visual animation never plays audio in the popup.
    LoopingVideoView(
        videoResId = R.raw.coloros_airpods_popup_loop,
        modifier = Modifier
            .fillMaxWidth()
            .height(160.dp)
    )
}
