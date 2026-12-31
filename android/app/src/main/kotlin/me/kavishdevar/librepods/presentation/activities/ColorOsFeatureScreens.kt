// GPL-3.0 – Authentic COUI 17 Compose UI for Stage 3 LibrePods feature screens.
package me.kavishdevar.librepods.presentation.activities

import android.content.Context
import android.content.Intent
import android.media.MediaPlayer
import android.view.HapticFeedbackConstants
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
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
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Favorite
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
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import io.github.suqi8.coui.kmp.basic.BasicComponent
import io.github.suqi8.coui.kmp.basic.Button
import io.github.suqi8.coui.kmp.basic.ButtonDefaults
import io.github.suqi8.coui.kmp.basic.Card
import io.github.suqi8.coui.kmp.basic.DropdownImpl
import io.github.suqi8.coui.kmp.basic.DropdownItem
import io.github.suqi8.coui.kmp.basic.Icon
import io.github.suqi8.coui.kmp.basic.LinearProgressIndicator
import io.github.suqi8.coui.kmp.basic.ListPopupColumn
import io.github.suqi8.coui.kmp.basic.PopupPositionProvider
import io.github.suqi8.coui.kmp.basic.ProgressIndicatorDefaults
import io.github.suqi8.coui.kmp.basic.Text
import io.github.suqi8.coui.kmp.basic.TextField
import io.github.suqi8.coui.kmp.basic.TextFieldMode
import io.github.suqi8.coui.kmp.basic.preciseClickAnchor
import io.github.suqi8.coui.kmp.basic.rememberPreciseClickState
import io.github.suqi8.coui.kmp.icon.COUIIcons
import io.github.suqi8.coui.kmp.icon.basic.Close
import io.github.suqi8.coui.kmp.icon.extended.Delete
import io.github.suqi8.coui.kmp.icon.extended.Play
import io.github.suqi8.coui.kmp.icon.extended.Rename
import io.github.suqi8.coui.kmp.icon.extended.Share
import io.github.suqi8.coui.kmp.layout.DialogButtonBar
import io.github.suqi8.coui.kmp.layout.DialogButtonBarAction
import io.github.suqi8.coui.kmp.overlay.OverlayDialog
import io.github.suqi8.coui.kmp.overlay.OverlayInputDialog
import io.github.suqi8.coui.kmp.overlay.OverlayListPopup
import io.github.suqi8.coui.kmp.preference.ArrowPreference
import io.github.suqi8.coui.kmp.preference.PreferenceCategory
import io.github.suqi8.coui.kmp.preference.RadioButtonLocation
import io.github.suqi8.coui.kmp.preference.RadioButtonPreference
import io.github.suqi8.coui.kmp.preference.SliderPreference
import io.github.suqi8.coui.kmp.preference.SwitchPreference
import io.github.suqi8.coui.kmp.theme.COUITheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.launch
import me.kavishdevar.librepods.LibrePodsApplication
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.core.bluetooth.aacp.types.ControlCommandIdentifier
import me.kavishdevar.librepods.core.bluetooth.att.ATTHandle
import me.kavishdevar.librepods.core.bluetooth.att.types.HearingAidSettings
import me.kavishdevar.librepods.core.bluetooth.att.types.TransparencySettings
import me.kavishdevar.librepods.core.bluetooth.att.types.parseHearingAidSettingsResponse
import me.kavishdevar.librepods.core.bluetooth.att.types.parseTransparencySettingsResponse
import me.kavishdevar.librepods.core.bluetooth.att.types.sendHearingAidSettings
import me.kavishdevar.librepods.core.bluetooth.att.types.sendTransparencySettings
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import kotlin.time.Duration.Companion.milliseconds
import me.kavishdevar.librepods.core.data.heartrate.HeartRateSample
import me.kavishdevar.librepods.core.data.recording.Recording
import me.kavishdevar.librepods.core.devices.AppleDevice
import me.kavishdevar.librepods.core.devices.ConnectionState
import me.kavishdevar.librepods.core.devices.DeviceComponent
import me.kavishdevar.librepods.core.privileged.HeadPoseTelemetry
import me.kavishdevar.librepods.presentation.screens.apple.HeadOrientationView
import me.kavishdevar.librepods.presentation.screens.apple.NO_HEAD_POSE
import me.kavishdevar.librepods.presentation.viewmodel.AppleViewModel
import me.kavishdevar.librepods.services.SpatialHeadTrackingController
import me.kavishdevar.librepods.workout.HeartRateZone
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

@Composable
internal fun ColorOsEqualizerScreen(
    viewModel: AppleViewModel,
    onBack: () -> Unit
) {
    val uiState by viewModel.uiState.collectAsState()
    val customEq = uiState.state.customEq
    val enabled = customEq.isEnabled()
    val colors = COUITheme.colorScheme
    val isDe = Locale.getDefault().language.equals("de", ignoreCase = true)
    fun loc(en: String, de: String) = if (isDe) de else en

    // Keep stable MutableFloatState instances so pointerInput never writes to a stale state after customEq updates.
    var low by remember { mutableFloatStateOf(customEq.low.toFloat()) }
    var mid by remember { mutableFloatStateOf(customEq.mid.toFloat()) }
    var high by remember { mutableFloatStateOf(customEq.high.toFloat()) }
    var eqDragging by remember { mutableStateOf(false) }

    LaunchedEffect(customEq.low, customEq.mid, customEq.high) {
        if (!eqDragging) {
            low = customEq.low.toFloat()
            mid = customEq.mid.toFloat()
            high = customEq.high.toFloat()
        }
    }

    CouiPage(
        title = stringResource(R.string.equalizer),
        onBack = onBack,
        topBarStyle = CouiTopBarStyle.Large,
        userScrollEnabled = !eqDragging,
    ) {
        item(key = "eq_mode") {
            CouiCardSection(title = loc("Mode", "Modus")) {
                item {
                    RadioButtonPreference(
                        title = stringResource(R.string.recommended),
                        selected = !enabled,
                        enabled = true,
                        radioButtonLocation = RadioButtonLocation.End,
                        onClick = { viewModel.setCustomEqEnabled(false) }
                    )
                }
                item {
                    RadioButtonPreference(
                        title = stringResource(R.string.custom),
                        selected = enabled,
                        enabled = true,
                        radioButtonLocation = RadioButtonLocation.End,
                        onClick = { viewModel.setCustomEqEnabled(true) }
                    )
                }
            }
        }

        if (enabled) {
            item(key = "eq_presets") {
                PreferenceCategory(title = loc("Presets", "Voreinstellungen"))
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp)
                        .padding(bottom = 16.dp)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 14.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        listOf(
                            loc("Flat", "Neutral") to Triple(50, 50, 50),
                            loc("Bass", "Bass") to Triple(80, 50, 45),
                            loc("Vocal", "Stimme") to Triple(40, 75, 55),
                            loc("Treble", "Höhen") to Triple(45, 55, 80)
                        ).forEach { (label, vals) ->
                            val isMatch = low.roundToInt() == vals.first &&
                                mid.roundToInt() == vals.second &&
                                high.roundToInt() == vals.third
                            Button(
                                onClick = {
                                    low = vals.first.toFloat()
                                    mid = vals.second.toFloat()
                                    high = vals.third.toFloat()
                                    viewModel.setCustomEq(vals.first, vals.second, vals.third)
                                },
                                modifier = Modifier.weight(1f),
                                minWidth = 0.dp,
                                minHeight = 36.dp,
                                insideMargin = PaddingValues(horizontal = 6.dp, vertical = 6.dp),
                                colors = if (isMatch) {
                                    ButtonDefaults.buttonColorsPrimary()
                                } else {
                                    ButtonDefaults.buttonColors(
                                        color = colors.secondary,
                                        contentColor = colors.primaryText
                                    )
                                }
                            ) {
                                Text(
                                    text = label,
                                    style = ButtonDefaults.textStyleSmall(),
                                    maxLines = 1,
                                )
                            }
                        }
                    }
                }
            }

            item(key = "eq_curve") {
                PreferenceCategory(title = loc("3-Band Equalizer", "3-Band-Equalizer"))
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp)
                        .padding(bottom = 16.dp)
                ) {
                    ColorOsEqCurveCanvas(
                        low = low,
                        mid = mid,
                        high = high,
                        lowLabel = loc("Bass", "Bass"),
                        midLabel = loc("Mid", "Mitten"),
                        highLabel = loc("Treble", "Höhen"),
                        onDraggingChange = { eqDragging = it },
                        onChanged = { l, m, h ->
                            low = l
                            mid = m
                            high = h
                        },
                        onCommit = { l, m, h ->
                            viewModel.setCustomEq(l.roundToInt(), m.roundToInt(), h.roundToInt())
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun ColorOsEqCurveCanvas(
    low: Float,
    mid: Float,
    high: Float,
    lowLabel: String,
    midLabel: String,
    highLabel: String,
    onDraggingChange: (Boolean) -> Unit,
    onChanged: (Float, Float, Float) -> Unit,
    onCommit: (Float, Float, Float) -> Unit
) {
    val colors = COUITheme.colorScheme
    val accent = colors.primary
    val gridColor = colors.divider
    var activeBand by remember { mutableIntStateOf(-1) }
    val curLow by rememberUpdatedState(low)
    val curMid by rememberUpdatedState(mid)
    val curHigh by rememberUpdatedState(high)
    val curOnDragging by rememberUpdatedState(onDraggingChange)
    val curOnChanged by rememberUpdatedState(onChanged)
    val curOnCommit by rememberUpdatedState(onCommit)

    Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 18.dp)) {
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(190.dp)
                .pointerInput(Unit) {
                    awaitEachGesture {
                        val down = awaitFirstDown(
                            requireUnconsumed = false,
                            pass = PointerEventPass.Initial
                        )
                        val w = size.width.toFloat().coerceAtLeast(1f)
                        val h = size.height.toFloat().coerceAtLeast(1f)
                        val padX = w * 0.14f
                        val padTop = 18.dp.toPx()
                        val padBot = 18.dp.toPx()
                        val xs = floatArrayOf(padX, w * 0.5f, w - padX)
                        val band = xs.indices.minByOrNull { abs(down.position.x - xs[it]) } ?: 1
                        activeBand = band
                        curOnDragging(true)
                        var lVal = curLow
                        var mVal = curMid
                        var hVal = curHigh
                        fun updateY(py: Float) {
                            val norm = (1f - ((py - padTop) / (h - padTop - padBot)).coerceIn(0f, 1f)) * 100f
                            when (band) {
                                0 -> lVal = norm
                                1 -> mVal = norm
                                else -> hVal = norm
                            }
                            curOnChanged(lVal, mVal, hVal)
                        }
                        updateY(down.position.y)
                        down.consume()
                        try {
                            while (true) {
                                val ev = awaitPointerEvent(PointerEventPass.Initial)
                                val ch = ev.changes.firstOrNull { it.id == down.id } ?: ev.changes.firstOrNull() ?: break
                                if (!ch.pressed) {
                                    ch.consume()
                                    break
                                }
                                updateY(ch.position.y)
                                ch.consume()
                            }
                        } finally {
                            activeBand = -1
                            curOnDragging(false)
                            curOnCommit(lVal, mVal, hVal)
                        }
                    }
                }
        ) {
            val w = size.width
            val h = size.height
            val padX = w * 0.14f
            val padTop = 18.dp.toPx()
            val padBot = 18.dp.toPx()
            val usableH = h - padTop - padBot

            for (frac in listOf(0f, 0.5f, 1f)) {
                val gy = padTop + usableH * frac
                drawLine(gridColor, Offset(0f, gy), Offset(w, gy), strokeWidth = 1.dp.toPx())
            }

            val pts = listOf(
                Offset(padX, padTop + usableH * (1f - low / 100f)),
                Offset(w * 0.5f, padTop + usableH * (1f - mid / 100f)),
                Offset(w - padX, padTop + usableH * (1f - high / 100f))
            )

            val curve = Path().apply {
                moveTo(0f, pts[0].y)
                lineTo(pts[0].x, pts[0].y)
                cubicTo(
                    (pts[0].x + pts[1].x) * 0.5f, pts[0].y,
                    (pts[0].x + pts[1].x) * 0.5f, pts[1].y,
                    pts[1].x, pts[1].y
                )
                cubicTo(
                    (pts[1].x + pts[2].x) * 0.5f, pts[1].y,
                    (pts[1].x + pts[2].x) * 0.5f, pts[2].y,
                    pts[2].x, pts[2].y
                )
                lineTo(w, pts[2].y)
            }
            val fill = Path().apply {
                addPath(curve)
                lineTo(w, h)
                lineTo(0f, h)
                close()
            }
            drawPath(
                path = fill,
                brush = Brush.verticalGradient(
                    colors = listOf(accent.copy(alpha = 0.28f), Color.Transparent),
                    startY = padTop,
                    endY = h
                )
            )
            drawPath(
                path = curve,
                color = accent,
                style = Stroke(width = 3.dp.toPx(), cap = StrokeCap.Round)
            )

            pts.forEachIndexed { idx, pt ->
                val active = activeBand == idx
                drawCircle(
                    color = accent.copy(alpha = if (active) 0.32f else 0.18f),
                    radius = if (active) 17.dp.toPx() else 12.dp.toPx(),
                    center = pt
                )
                drawCircle(color = accent, radius = 8.dp.toPx(), center = pt)
                drawCircle(color = Color.White, radius = 4.dp.toPx(), center = pt)
            }
        }
        Spacer(modifier = Modifier.height(10.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceAround
        ) {
            listOf(
                lowLabel to "${low.roundToInt()}%",
                midLabel to "${mid.roundToInt()}%",
                highLabel to "${high.roundToInt()}%"
            ).forEach { (lbl, pct) ->
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(lbl, style = COUITheme.textStyles.bodyXS, color = colors.labelSecondary)
                    Text(pct, style = COUITheme.textStyles.bodyS, fontWeight = FontWeight.Medium, color = colors.labelPrimary)
                }
            }
        }
    }
}

@Composable
internal fun ColorOsHeartRateScreen(
    viewModel: AppleViewModel,
    onBack: () -> Unit,
    onOpenWorkout: () -> Unit
) {
    val uiState by viewModel.uiState.collectAsState()
    val current = uiState.state.currentHeartRate
    val samples = uiState.heartRateSamples
    val colors = COUITheme.colorScheme
    var measuring by remember { mutableStateOf(current != null) }
    val isDe = Locale.getDefault().language.equals("de", ignoreCase = true)
    fun loc(en: String, de: String) = if (isDe) de else en

    CouiPage(
        title = loc("Heart Rate", "Herzfrequenz"),
        onBack = onBack,
        topBarStyle = CouiTopBarStyle.Large,
    ) {
        item(key = "hr_live_card") {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 16.dp)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp, vertical = 24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Box(
                        modifier = Modifier
                            .size(56.dp)
                            .clip(CircleShape)
                            .background(colors.red.copy(alpha = 0.16f)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Favorite,
                            contentDescription = null,
                            tint = colors.red,
                            modifier = Modifier.size(28.dp)
                        )
                    }
                    Spacer(modifier = Modifier.height(12.dp))
                    Text(
                        text = current?.bpm?.let { "$it BPM" } ?: "-- BPM",
                        fontSize = 36.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = colors.labelPrimary
                    )
                    if (samples.isNotEmpty()) {
                        Spacer(modifier = Modifier.height(6.dp))
                        val min = samples.minOf { it.bpm }
                        val max = samples.maxOf { it.bpm }
                        val avg = samples.map { it.bpm }.average().roundToInt()
                        Text(
                            text = loc(
                                "Min $min • Avg $avg • Max $max BPM",
                                "Min $min • Ø $avg • Max $max BPM"
                            ),
                            style = COUITheme.textStyles.bodyXS,
                            color = colors.labelSecondary
                        )
                    }
                    Spacer(modifier = Modifier.height(16.dp))
                    ColorOsHeartRateChart(
                        samples = samples,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(160.dp)
                    )
                    Spacer(modifier = Modifier.height(18.dp))
                    Button(
                        onClick = {
                            if (measuring) {
                                viewModel.stopHr()
                                measuring = false
                            } else {
                                viewModel.startHr()
                                measuring = true
                            }
                        },
                        colors = if (measuring) {
                            ButtonDefaults.buttonColors(
                                color = colors.error,
                                contentColor = colors.onError
                            )
                        } else {
                            ButtonDefaults.buttonColorsPrimary()
                        },
                        insideMargin = PaddingValues(horizontal = 28.dp, vertical = 12.dp)
                    ) {
                        Text(
                            text = if (measuring) loc("Stop Measurement", "Messung stoppen")
                            else loc("Start Measurement", "Messung starten"),
                            style = COUITheme.textStyles.buttonL,
                        )
                    }
                }
            }
        }

        item(key = "hr_settings") {
            CouiCardSection(title = loc("Settings", "Einstellungen")) {
                item {
                    SwitchPreference(
                        title = loc("Start automatically", "Automatisch starten"),
                        summary = loc(
                            "Automatically start heart rate measurement when wearing AirPods.",
                            "Startet die Herzfrequenzmessung automatisch beim Tragen der AirPods."
                        ),
                        checked = uiState.settings.hrmAutoStart,
                        enabled = true,
                        onCheckedChange = { checked ->
                            viewModel.updateSettings { it.copy(hrmAutoStart = checked) }
                        }
                    )
                }
            }
        }

        item(key = "hr_workout") {
            CouiCardSection(title = loc("Workout", "Workout")) {
                item {
                    ArrowPreference(
                        title = loc("Start Workout Session", "Workout-Sitzung starten"),
                        onClick = onOpenWorkout
                    )
                }
            }
        }
    }
}

@Composable
private fun ColorOsHeartRateChart(
    samples: List<HeartRateSample>,
    modifier: Modifier = Modifier
) {
    val colors = COUITheme.colorScheme
    val lineColor = colors.red
    val gridColor = colors.divider
    val labelStyle = COUITheme.textStyles.bodyXS.copy(fontSize = 10.sp, color = colors.labelSecondary)
    val textMeasurer = rememberTextMeasurer()

    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        if (w <= 0f || h <= 0f) return@Canvas
        val padLeft = 32.dp.toPx()
        val padY = 12.dp.toPx()
        val plotW = (w - padLeft).coerceAtLeast(1f)
        val spanY = (h - padY * 2).coerceAtLeast(1f)

        val pts = samples.takeLast(60)
        val rawMin = pts.minOfOrNull { it.bpm } ?: 60
        val rawMax = pts.maxOfOrNull { it.bpm } ?: 100
        val minBpm = ((floor((rawMin - 5) / 10.0) * 10).toInt()).coerceAtLeast(40)
        val maxBpm = ((ceil((rawMax + 5) / 10.0) * 10).toInt()).coerceAtLeast(minBpm + 20)
        val range = (maxBpm - minBpm).coerceAtLeast(10)
        val step = if (range > 60) 20 else 10

        var tick = minBpm
        while (tick <= maxBpm) {
            val norm = (tick - minBpm).toFloat() / range.toFloat()
            val y = padY + (1f - norm) * spanY
            drawLine(gridColor, Offset(padLeft, y), Offset(w, y), strokeWidth = 1.dp.toPx())
            val measured = textMeasurer.measure("$tick", style = labelStyle)
            drawText(
                textLayoutResult = measured,
                topLeft = Offset(0f, (y - measured.size.height / 2f).coerceIn(0f, h - measured.size.height))
            )
            tick += step
        }

        if (pts.size < 2) {
            if (pts.size == 1) {
                val norm = (pts[0].bpm - minBpm).toFloat() / range.toFloat()
                val y = padY + (1f - norm.coerceIn(0f, 1f)) * spanY
                drawCircle(lineColor, radius = 5.dp.toPx(), center = Offset(padLeft + plotW / 2f, y))
            }
            return@Canvas
        }

        val path = Path()
        val fill = Path()
        pts.forEachIndexed { idx, s ->
            val x = padLeft + idx.toFloat() / (pts.size - 1) * plotW
            val norm = (s.bpm - minBpm).toFloat() / range.toFloat()
            val y = padY + (1f - norm.coerceIn(0f, 1f)) * spanY
            if (idx == 0) {
                path.moveTo(x, y)
                fill.moveTo(x, h - padY)
                fill.lineTo(x, y)
            } else {
                path.lineTo(x, y)
                fill.lineTo(x, y)
            }
            if (idx == pts.lastIndex) {
                fill.lineTo(x, h - padY)
                fill.close()
                drawPath(
                    fill,
                    Brush.verticalGradient(
                        colors = listOf(lineColor.copy(alpha = 0.28f), Color.Transparent),
                        startY = padY,
                        endY = h - padY
                    )
                )
                drawPath(
                    path,
                    color = lineColor,
                    style = Stroke(width = 2.5.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
                )
            }
        }
    }
}

@Composable
internal fun ColorOsHearingAidScreen(
    viewModel: AppleViewModel,
    onBack: () -> Unit,
    onOpenAdjustments: () -> Unit,
    onOpenHearingTest: () -> Unit
) {
    val uiState by viewModel.uiState.collectAsState()
    val state = uiState.state
    val aidStatus = state.controlStates[ControlCommandIdentifier.HEARING_AID]
    val assistStatus = state.controlStates[ControlCommandIdentifier.HEARING_ASSIST_CONFIG]
    var enabled by remember(aidStatus, assistStatus) {
        mutableStateOf((aidStatus?.getOrNull(1) == 0x01.toByte()) && (assistStatus?.getOrNull(0) == 0x01.toByte()))
    }
    var showConfirm by remember { mutableStateOf(false) }

    CouiPage(
        title = stringResource(R.string.hearing_aid),
        onBack = onBack,
        topBarStyle = CouiTopBarStyle.Large,
        overlays = {
            OverlayDialog(
                show = showConfirm,
                title = stringResource(R.string.hearing_aid),
                summary = stringResource(R.string.hearing_aid_description),
                onDismissRequest = { showConfirm = false }
            ) {
                DialogButtonBar(
                    negative = DialogButtonBarAction(
                        text = stringResource(android.R.string.cancel),
                        onClick = { showConfirm = false }
                    ),
                    positive = DialogButtonBarAction(
                        text = stringResource(android.R.string.ok),
                        recommended = true,
                        onClick = {
                            showConfirm = false
                            enabled = true
                            viewModel.setControlCommand(ControlCommandIdentifier.HEARING_AID, byteArrayOf(0x01, 0x01))
                            viewModel.setControlCommand(ControlCommandIdentifier.HEARING_ASSIST_CONFIG, 0x01.toByte())
                        }
                    )
                )
            }
        }
    ) {
        item(key = "ha_main") {
            CouiCardSection {
                item {
                    SwitchPreference(
                        title = stringResource(R.string.hearing_aid),
                        summary = stringResource(R.string.hearing_aid_description),
                        checked = enabled,
                        enabled = true,
                        onCheckedChange = { want ->
                            if (want) {
                                showConfirm = true
                            } else {
                                enabled = false
                                viewModel.setControlCommand(ControlCommandIdentifier.HEARING_AID, byteArrayOf(0x01, 0x02))
                                viewModel.setControlCommand(ControlCommandIdentifier.HEARING_ASSIST_CONFIG, 0x02.toByte())
                            }
                        }
                    )
                }
                item {
                    ArrowPreference(
                        title = stringResource(R.string.adjustments),
                        onClick = onOpenAdjustments
                    )
                }
            }
        }

        item(key = "ha_test") {
            CouiCardSection {
                item {
                    ArrowPreference(
                        title = stringResource(R.string.update_hearing_test),
                        onClick = onOpenHearingTest
                    )
                }
            }
        }
    }
}

@OptIn(FlowPreview::class)
@Composable
internal fun ColorOsHearingAidAdjustmentsScreen(
    viewModel: AppleViewModel,
    onBack: () -> Unit
) {
    val uiState by viewModel.uiState.collectAsState()
    val state = uiState.state
    val isDe = Locale.getDefault().language.equals("de", ignoreCase = true)
    fun loc(en: String, de: String) = if (isDe) de else en

    var amplification by rememberSaveable { mutableFloatStateOf(0.5f) }
    var balance by rememberSaveable { mutableFloatStateOf(0f) }
    var tone by rememberSaveable { mutableFloatStateOf(0f) }
    var ambientNoiseReduction by rememberSaveable { mutableFloatStateOf(0f) }
    var conversationBoost by rememberSaveable { mutableStateOf(false) }
    var leftEQ by remember { mutableStateOf(FloatArray(8)) }
    var rightEQ by remember { mutableStateOf(FloatArray(8)) }
    var ownVoiceAmplification by rememberSaveable { mutableFloatStateOf(0.5f) }
    var initialized by rememberSaveable { mutableStateOf(false) }
    var userEdited by remember { mutableStateOf(false) }
    var latestSent by remember { mutableStateOf<HearingAidSettings?>(null) }

    fun buildSettings(): HearingAidSettings {
        val (leftAmp, rightAmp) = me.kavishdevar.librepods.core.bluetooth.att.types.splitAmplificationBalance(
            amplification = amplification,
            balance = balance
        )
        return HearingAidSettings(
            leftEQ = leftEQ,
            rightEQ = rightEQ,
            leftAmplification = leftAmp,
            rightAmplification = rightAmp,
            leftTone = tone,
            rightTone = tone,
            leftConversationBoost = conversationBoost,
            rightConversationBoost = conversationBoost,
            leftAmbientNoiseReduction = ambientNoiseReduction,
            rightAmbientNoiseReduction = ambientNoiseReduction,
            netAmplification = amplification,
            balance = balance,
            ownVoiceAmplification = ownVoiceAmplification
        )
    }

    DisposableEffect(Unit) {
        viewModel.observeATTCharacteristic(ATTHandle.HEARING_AID)
        onDispose {
            if (userEdited) {
                val finalSettings = buildSettings()
                if (finalSettings != latestSent) {
                    latestSent = finalSettings
                    sendHearingAidSettings(
                        viewModel.uiState.value.state.hearingAidData,
                        finalSettings,
                        viewModel::writeATTCharacteristic
                    )
                }
            }
            viewModel.stopObservingATTCharacteristic()
        }
    }

    LaunchedEffect(state.hearingAidData) {
        if (userEdited) return@LaunchedEffect
        parseHearingAidSettingsResponse(state.hearingAidData)?.let { parsed ->
            amplification = parsed.netAmplification
            balance = parsed.balance
            tone = parsed.leftTone
            ambientNoiseReduction = parsed.leftAmbientNoiseReduction
            conversationBoost = parsed.leftConversationBoost
            leftEQ = parsed.leftEQ.copyOf()
            rightEQ = parsed.rightEQ.copyOf()
            ownVoiceAmplification = parsed.ownVoiceAmplification
            initialized = true
        }
    }

    LaunchedEffect(Unit) {
        snapshotFlow {
            if (!userEdited) return@snapshotFlow null
            buildSettings()
        }
            .debounce(250.milliseconds)
            .collect { settings ->
                if (settings != null) {
                    latestSent = settings
                    sendHearingAidSettings(
                        viewModel.uiState.value.state.hearingAidData,
                        settings,
                        viewModel::writeATTCharacteristic
                    )
                }
            }
    }

    val swipeGainChecked = state.controlStates[ControlCommandIdentifier.HPS_GAIN_SWIPE]
        ?.getOrNull(0) == 0x01.toByte()

    CouiPage(
        title = stringResource(R.string.adjustments),
        onBack = onBack,
        topBarStyle = CouiTopBarStyle.Large,
    ) {
        item(key = "ha_adj_amp") {
            CouiCardSection(title = stringResource(R.string.amplification)) {
                item {
                    SliderPreference(
                        value = amplification,
                        onValueChange = { amplification = it; userEdited = true },
                        title = stringResource(R.string.amplification),
                        valueText = "${(amplification * 100f).roundToInt()}%",
                        valueRange = -1f..1f,
                        showKeyPoints = true,
                        keyPoints = listOf(-1f, 0f, 1f),
                        magnetThreshold = 0.04f,
                        material = true,
                    )
                }
                item {
                    SwitchPreference(
                        title = stringResource(R.string.swipe_to_control_amplification),
                        summary = stringResource(R.string.swipe_amplification_description),
                        checked = swipeGainChecked,
                        enabled = true,
                        onCheckedChange = { viewModel.setControlCommand(ControlCommandIdentifier.HPS_GAIN_SWIPE, it) }
                    )
                }
            }
        }

        item(key = "ha_adj_sound") {
            CouiCardSection(title = loc("Sound Adjustments", "Klanganpassungen")) {
                item {
                    SliderPreference(
                        value = balance,
                        onValueChange = { balance = it; userEdited = true },
                        title = stringResource(R.string.balance),
                        valueText = "${(balance * 100f).roundToInt()}%",
                        valueRange = -1f..1f,
                        showKeyPoints = true,
                        keyPoints = listOf(-1f, 0f, 1f),
                        magnetThreshold = 0.04f,
                        material = true,
                        bottomAction = {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(bottom = 2.dp),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(stringResource(R.string.left), style = COUITheme.textStyles.bodyXS, color = COUITheme.colorScheme.labelSecondary)
                                Text(stringResource(R.string.right), style = COUITheme.textStyles.bodyXS, color = COUITheme.colorScheme.labelSecondary)
                            }
                        }
                    )
                }
                item {
                    SliderPreference(
                        value = tone,
                        onValueChange = { tone = it; userEdited = true },
                        title = stringResource(R.string.tone),
                        valueText = "${(tone * 100f).roundToInt()}%",
                        valueRange = -1f..1f,
                        showKeyPoints = true,
                        keyPoints = listOf(-1f, 0f, 1f),
                        magnetThreshold = 0.04f,
                        material = true,
                        bottomAction = {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(bottom = 2.dp),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(stringResource(R.string.darker), style = COUITheme.textStyles.bodyXS, color = COUITheme.colorScheme.labelSecondary)
                                Text(stringResource(R.string.brighter), style = COUITheme.textStyles.bodyXS, color = COUITheme.colorScheme.labelSecondary)
                            }
                        }
                    )
                }
                item {
                    SliderPreference(
                        value = ambientNoiseReduction,
                        onValueChange = { ambientNoiseReduction = it; userEdited = true },
                        title = stringResource(R.string.ambient_noise_reduction),
                        valueText = "${(ambientNoiseReduction * 100f).roundToInt()}%",
                        valueRange = 0f..1f,
                        showKeyPoints = true,
                        keyPoints = listOf(0f, 0.5f, 1f),
                        magnetThreshold = 0.03f,
                        material = true,
                        bottomAction = {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(bottom = 2.dp),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(stringResource(R.string.less), style = COUITheme.textStyles.bodyXS, color = COUITheme.colorScheme.labelSecondary)
                                Text(stringResource(R.string.more), style = COUITheme.textStyles.bodyXS, color = COUITheme.colorScheme.labelSecondary)
                            }
                        }
                    )
                }
            }
        }

        item(key = "ha_adj_boost") {
            CouiCardSection {
                item {
                    SwitchPreference(
                        title = stringResource(R.string.conversation_boost),
                        summary = stringResource(R.string.conversation_boost_description),
                        checked = conversationBoost,
                        enabled = true,
                        onCheckedChange = { conversationBoost = it; userEdited = true }
                    )
                }
            }
        }
    }
}

@OptIn(FlowPreview::class)
@Composable
internal fun ColorOsUpdateHearingTestScreen(
    viewModel: AppleViewModel,
    onBack: () -> Unit
) {
    val uiState by viewModel.uiState.collectAsState()
    val state = uiState.state
    val colors = COUITheme.colorScheme

    var tone by rememberSaveable { mutableFloatStateOf(0.5f) }
    var ambientNoiseReduction by rememberSaveable { mutableFloatStateOf(0f) }
    var ownVoiceAmplification by rememberSaveable { mutableFloatStateOf(0.5f) }
    var leftAmplification by rememberSaveable { mutableFloatStateOf(0.5f) }
    var rightAmplification by rememberSaveable { mutableFloatStateOf(0.5f) }
    var conversationBoost by rememberSaveable { mutableStateOf(false) }
    var leftEQ by remember { mutableStateOf(FloatArray(8)) }
    var rightEQ by remember { mutableStateOf(FloatArray(8)) }
    var leftInputs by remember { mutableStateOf(List(8) { "0.0" }) }
    var rightInputs by remember { mutableStateOf(List(8) { "0.0" }) }
    var initialized by rememberSaveable { mutableStateOf(false) }
    var version by remember { mutableIntStateOf(0) }

    DisposableEffect(Unit) {
        viewModel.observeATTCharacteristic(ATTHandle.HEARING_AID)
        onDispose { viewModel.stopObservingATTCharacteristic() }
    }

    LaunchedEffect(state.hearingAidData) {
        parseHearingAidSettingsResponse(state.hearingAidData)?.let { parsed ->
            leftEQ = parsed.leftEQ.copyOf()
            rightEQ = parsed.rightEQ.copyOf()
            leftInputs = parsed.leftEQ.map { it.toString() }
            rightInputs = parsed.rightEQ.map { it.toString() }
            conversationBoost = parsed.leftConversationBoost
            tone = parsed.leftTone
            ambientNoiseReduction = parsed.leftAmbientNoiseReduction
            ownVoiceAmplification = parsed.ownVoiceAmplification
            leftAmplification = parsed.leftAmplification
            rightAmplification = parsed.rightAmplification
            initialized = true
        }
    }

    LaunchedEffect(Unit) {
        snapshotFlow {
            if (!initialized || version == 0) return@snapshotFlow null
            HearingAidSettings(
                leftEQ = leftEQ.copyOf(),
                rightEQ = rightEQ.copyOf(),
                leftAmplification = leftAmplification,
                rightAmplification = rightAmplification,
                leftTone = tone,
                rightTone = tone,
                leftConversationBoost = conversationBoost,
                rightConversationBoost = conversationBoost,
                leftAmbientNoiseReduction = ambientNoiseReduction,
                rightAmbientNoiseReduction = ambientNoiseReduction,
                netAmplification = leftAmplification + rightAmplification / 2f,
                balance = 0.5f + (rightAmplification - leftAmplification) / 2f,
                ownVoiceAmplification = ownVoiceAmplification
            )
        }
            .debounce(300.milliseconds)
            .collect { settings ->
                if (settings != null) {
                    sendHearingAidSettings(state.hearingAidData, settings, viewModel::writeATTCharacteristic)
                }
            }
    }

    val frequencies = remember { listOf("250 Hz", "500 Hz", "1 kHz", "2 kHz", "3 kHz", "4 kHz", "6 kHz", "8 kHz") }

    CouiPage(
        title = stringResource(R.string.update_hearing_test),
        onBack = onBack,
        topBarStyle = CouiTopBarStyle.Large,
    ) {
        item(key = "ht_instruction") {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 16.dp)
            ) {
                Text(
                    text = stringResource(R.string.hearing_test_value_instruction),
                    style = COUITheme.textStyles.bodyS,
                    color = colors.labelSecondary,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp)
                )
            }
        }

        item(key = "ht_audiogram") {
            PreferenceCategory(title = "Audiogram (dB HL)")
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 16.dp)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Spacer(modifier = Modifier.width(56.dp))
                        Text(
                            text = stringResource(R.string.left),
                            modifier = Modifier.weight(1f),
                            textAlign = TextAlign.Center,
                            style = COUITheme.textStyles.bodyS,
                            fontWeight = FontWeight.Medium,
                            color = colors.labelSecondary
                        )
                        Text(
                            text = stringResource(R.string.right),
                            modifier = Modifier.weight(1f),
                            textAlign = TextAlign.Center,
                            style = COUITheme.textStyles.bodyS,
                            fontWeight = FontWeight.Medium,
                            color = colors.labelSecondary
                        )
                    }

                    frequencies.forEachIndexed { idx, freq ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = freq,
                                modifier = Modifier.width(56.dp),
                                textAlign = TextAlign.End,
                                style = COUITheme.textStyles.bodyS,
                                color = colors.labelSecondary
                            )
                            TextField(
                                value = leftInputs[idx],
                                onValueChange = { raw ->
                                    leftInputs = leftInputs.toMutableList().also { it[idx] = raw }
                                    raw.replace(',', '.').toFloatOrNull()?.let { parsed ->
                                        leftEQ = leftEQ.copyOf().also { it[idx] = parsed }
                                        initialized = true
                                        version++
                                    }
                                },
                                backgroundMode = TextFieldMode.Rectangle,
                                minHeight = 44.dp,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                                modifier = Modifier.weight(1f)
                            )
                            TextField(
                                value = rightInputs[idx],
                                onValueChange = { raw ->
                                    rightInputs = rightInputs.toMutableList().also { it[idx] = raw }
                                    raw.replace(',', '.').toFloatOrNull()?.let { parsed ->
                                        rightEQ = rightEQ.copyOf().also { it[idx] = parsed }
                                        initialized = true
                                        version++
                                    }
                                },
                                backgroundMode = TextFieldMode.Rectangle,
                                minHeight = 44.dp,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun ColorOsHeadTrackingScreen(
    viewModel: AppleViewModel,
    onBack: () -> Unit,
    @Suppress("UNUSED_PARAMETER") onOpenDiagnostics: () -> Unit
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val uiState by viewModel.uiState.collectAsState()
    val latestPose by HeadPoseTelemetry.latest.collectAsState()
    val colors = COUITheme.colorScheme
    val isDe = Locale.getDefault().language.equals("de", ignoreCase = true)
    fun loc(en: String, de: String) = if (isDe) de else en

    val settingsPrefs = remember(ctx) {
        ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)
    }
    val headGesturesOn = uiState.settings.headGesturesEnabled
    val primaryRight = uiState.state.primaryComponent == DeviceComponent.RIGHT
    val mirrorKey = if (primaryRight) {
        SpatialHeadTrackingController.MIRROR_EAR_RIGHT_PREF_KEY
    } else {
        SpatialHeadTrackingController.MIRROR_EAR_LEFT_PREF_KEY
    }
    var flipPitchRoll by remember(mirrorKey) {
        mutableStateOf(settingsPrefs.getBoolean(mirrorKey, false))
    }
    var autoRecenter by remember {
        mutableStateOf(
            settingsPrefs.getBoolean(
                SpatialHeadTrackingController.APPLE_RECENTER_PREF_KEY,
                false
            )
        )
    }
    var gestureStatus by remember { mutableStateOf("") }
    var testingGesture by remember { mutableStateOf(false) }

    DisposableEffect(Unit) {
        viewModel.startHeadTracking()
        onDispose { viewModel.stopHeadTracking() }
    }

    LaunchedEffect(gestureStatus) {
        if (gestureStatus.isNotEmpty() && !gestureStatus.endsWith("…")) {
            delay(3_000)
            gestureStatus = ""
        }
    }

    CouiPage(
        title = loc("Head Gestures", "Kopfgesten"),
        onBack = onBack,
        topBarStyle = CouiTopBarStyle.Large,
    ) {
        item(key = "ht_3d_card") {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 16.dp)
                    .colorOsContourGlow(cornerRadius = 20.dp)
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(
                            Brush.verticalGradient(
                                colors = listOf(
                                    colors.primary.copy(alpha = 0.08f),
                                    Color.Transparent,
                                    colors.surface.copy(alpha = 0.35f)
                                )
                            )
                        )
                        .padding(horizontal = 12.dp, vertical = 10.dp)
                ) {
                    HeadOrientationView(
                        replaying = false,
                        placeholder = null,
                        pose = { out ->
                            val s = latestPose
                            if (s == null) NO_HEAD_POSE else {
                                out[0] = s.headX
                                out[1] = s.headY
                                out[2] = s.headZ
                                s.elapsedNanos / 1_000_000L
                            }
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(228.dp)
                    )
                }
            }
        }

        item(key = "ht_settings") {
            CouiCardSection(title = loc("Head Gestures", "Kopfgesten")) {
                item {
                    SwitchPreference(
                        title = loc("Head Gestures", "Kopfgesten"),
                        summary = loc(
                            "Nod your head yes or shake your head no to respond to calls and announcements.",
                            "Nicke oder schüttle den Kopf, um auf Anrufe und Ansagen zu reagieren."
                        ),
                        checked = headGesturesOn,
                        enabled = true,
                        onCheckedChange = { viewModel.setHeadGesturesEnabled(it) }
                    )
                }
                item {
                    SwitchPreference(
                        title = loc("Automatically recenter after 5 seconds", "Nach 5 Sekunden automatisch zentrieren"),
                        summary = loc(
                            "Recenters head orientation when your head stays still for 5 seconds.",
                            "Zentriert die Kopfausrichtung, wenn der Kopf 5 Sekunden ruhig bleibt."
                        ),
                        checked = autoRecenter,
                        enabled = true,
                        onCheckedChange = { checked ->
                            autoRecenter = checked
                            settingsPrefs.edit()
                                .putBoolean(SpatialHeadTrackingController.APPLE_RECENTER_PREF_KEY, checked)
                                .apply()
                            me.kavishdevar.librepods.utils.SettingsSavedToast.show(ctx)
                        }
                    )
                }
                item {
                    SwitchPreference(
                        title = loc("Flip Pitch / Roll (Invert)", "Neigung / Rollen umkehren"),
                        summary = loc(
                            "Inverts pitch and roll axes for the active primary AirPod.",
                            "Kehrt Neigungs- und Rollachse für den aktiven primären AirPod um."
                        ),
                        checked = flipPitchRoll,
                        enabled = true,
                        onCheckedChange = { checked ->
                            flipPitchRoll = checked
                            settingsPrefs.edit().putBoolean(mirrorKey, checked).apply()
                            me.kavishdevar.librepods.utils.SettingsSavedToast.show(ctx)
                        }
                    )
                }
            }
        }

        item(key = "ht_test") {
            PreferenceCategory(title = loc("Test Gestures", "Gesten testen"))
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 16.dp)
                    .colorOsContourGlow(cornerRadius = 20.dp)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(
                            Brush.verticalGradient(
                                colors = listOf(
                                    colors.surface.copy(alpha = 0.25f),
                                    Color.Transparent
                                )
                            )
                        )
                        .padding(horizontal = 18.dp, vertical = 16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Button(
                        onClick = {
                            testingGesture = true
                            gestureStatus = loc("Nod or shake your head…", "Nicke oder schüttle den Kopf…")
                            scope.launch {
                                viewModel.detectHeadGestures { yes ->
                                    testingGesture = false
                                    gestureStatus = if (yes) {
                                        loc("\"Yes\" gesture detected", "„Ja“-Geste erkannt")
                                    } else {
                                        loc("\"No\" gesture detected", "„Nein“-Geste erkannt")
                                    }
                                }
                            }
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .colorOsContourGlow(cornerRadius = 24.dp),
                        colors = ButtonDefaults.buttonColorsPrimary(),
                        materialBackdrop = false,
                        minHeight = 48.dp
                    ) {
                        Text(
                            text = if (testingGesture) {
                                loc("Listening…", "Erkennung läuft…")
                            } else {
                                loc("Test Gestures", "Gesten testen")
                            },
                            style = COUITheme.textStyles.buttonM,
                            maxLines = 1
                        )
                    }
                    if (gestureStatus.isNotEmpty()) {
                        Spacer(modifier = Modifier.height(12.dp))
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(14.dp))
                                .background(colors.secondary.copy(alpha = 0.72f))
                                .border(
                                    width = 0.75.dp,
                                    color = colors.divider.copy(alpha = 0.5f),
                                    shape = RoundedCornerShape(14.dp)
                                )
                                .padding(horizontal = 14.dp, vertical = 8.dp)
                        ) {
                            Text(
                                text = gestureStatus,
                                style = COUITheme.textStyles.bodyS,
                                fontWeight = FontWeight.Medium,
                                color = colors.labelPrimary,
                                textAlign = TextAlign.Center
                            )
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ColorOsRecorderScreen(
    viewModel: AppleViewModel?,
    offlineRepository: me.kavishdevar.librepods.repository.RecordingRepository? = null,
    onBack: () -> Unit
) {
    val ctx = LocalContext.current
    val view = LocalView.current
    val uiState = viewModel?.uiState?.collectAsState()?.value
    val isRecording = uiState?.state?.recordingState?.isRecording == true
    val isL2capConnected = uiState?.isL2capConnected == true
    val canRecord = isL2capConnected || isRecording
    var offlineRecordings by remember { mutableStateOf<List<Recording>>(emptyList()) }
    val recordings = uiState?.recordings ?: offlineRecordings
    val scope = rememberCoroutineScope()
    val colors = COUITheme.colorScheme
    val isDe = Locale.getDefault().language.equals("de", ignoreCase = true)
    fun loc(en: String, de: String) = if (isDe) de else en

    fun refreshList() {
        if (viewModel != null) {
            viewModel.refreshRecordings()
        } else if (offlineRepository != null) {
            scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                offlineRecordings = offlineRepository.recordings()
            }
        }
    }

    fun deleteItem(rec: Recording) {
        if (viewModel != null) {
            viewModel.deleteRecording(rec)
        } else if (offlineRepository != null) {
            scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                offlineRepository.delete(rec)
                offlineRecordings = offlineRepository.recordings()
            }
        }
    }

    var elapsedSec by remember { mutableIntStateOf(0) }
    var playingPath by remember { mutableStateOf<String?>(null) }
    var mediaPlayer by remember { mutableStateOf<MediaPlayer?>(null) }
    var menuRec by remember { mutableStateOf<Recording?>(null) }
    var renameRec by remember { mutableStateOf<Recording?>(null) }
    var renameInput by remember { mutableStateOf("") }

    DisposableEffect(Unit) {
        onDispose {
            runCatching { mediaPlayer?.stop(); mediaPlayer?.release() }
            mediaPlayer = null
        }
    }

    LaunchedEffect(Unit) { refreshList() }
    LaunchedEffect(isRecording) {
        if (isRecording) {
            elapsedSec = 0
            while (true) {
                delay(1_000)
                elapsedSec++
            }
        } else {
            delay(1_200)
            refreshList()
        }
    }

    val dateFmt = remember { SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.getDefault()) }

    CouiPage(
        title = loc("Recorder", "Aufnahme"),
        onBack = onBack,
        topBarStyle = CouiTopBarStyle.Large,
        overlays = {
            OverlayInputDialog(
                show = renameRec != null,
                value = renameInput,
                onValueChange = { renameInput = it },
                title = loc("Rename recording", "Aufnahme umbenennen"),
                label = renameRec?.file?.nameWithoutExtension.orEmpty(),
                negative = DialogButtonBarAction(
                    text = stringResource(android.R.string.cancel),
                    onClick = { renameRec = null }
                ),
                positive = DialogButtonBarAction(
                    text = stringResource(android.R.string.ok),
                    recommended = true,
                    enabled = renameInput.trim().isNotEmpty(),
                    onClick = {
                        val target = renameRec
                        val clean = renameInput.trim().replace(Regex("[\\\\/:*?\"<>|]"), "_")
                        if (target != null && clean.isNotEmpty()) {
                            val dest = File(target.file.parentFile, "$clean.wav")
                            if (!dest.exists()) {
                                runCatching { target.file.renameTo(dest) }
                                refreshList()
                            }
                        }
                        renameRec = null
                    }
                ),
                onDismissRequest = { renameRec = null }
            )
        }
    ) {
        item(key = "rec_controls") {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 16.dp)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp, vertical = 24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        text = String.format(Locale.US, "%02d:%02d", elapsedSec / 60, elapsedSec % 60),
                        fontSize = 34.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = when {
                            isRecording -> colors.red
                            canRecord -> colors.labelPrimary
                            else -> colors.labelSecondary.copy(alpha = 0.45f)
                        }
                    )
                    Spacer(modifier = Modifier.height(16.dp))
                    Button(
                        onClick = {
                            if (isRecording) {
                                viewModel?.stopRecording()
                            } else if (isL2capConnected) {
                                viewModel?.startRecording()
                            }
                        },
                        enabled = canRecord,
                        minWidth = 68.dp,
                        minHeight = 68.dp,
                        insideMargin = PaddingValues(0.dp),
                        colors = when {
                            isRecording -> ButtonDefaults.buttonColors(
                                color = colors.red,
                                contentColor = colors.onError
                            )
                            canRecord -> ButtonDefaults.buttonColorsPrimary()
                            else -> ButtonDefaults.buttonColors(
                                color = colors.container8,
                                contentColor = colors.labelSecondary.copy(alpha = 0.45f)
                            )
                        },
                        modifier = Modifier.size(68.dp)
                    ) {
                        Icon(
                            imageVector = if (isRecording) COUIIcons.Basic.Close else COUIIcons.Play,
                            contentDescription = null,
                            tint = if (canRecord) Color.White else colors.labelSecondary.copy(alpha = 0.45f),
                            modifier = Modifier.size(30.dp)
                        )
                    }
                    Spacer(modifier = Modifier.height(12.dp))
                    Text(
                        text = when {
                            isRecording -> loc("Recording with AirPods…", "Aufnahme über AirPods…")
                            !isL2capConnected -> loc("Connect AirPods to record", "AirPods verbinden, um aufzunehmen")
                            else -> loc("Tap to record audio", "Tippen zum Aufnehmen")
                        },
                        style = COUITheme.textStyles.bodyS,
                        color = colors.labelSecondary
                    )
                }
            }
        }

        item(key = "rec_list") {
            CouiCardSection(title = loc("Saved Recordings", "Gespeicherte Aufnahmen")) {
                if (recordings.isEmpty()) {
                    item {
                        BasicComponent(
                            title = loc("No recordings yet", "Noch keine Aufnahmen"),
                            startAction = {
                                Icon(
                                    imageVector = COUIIcons.Play,
                                    contentDescription = null,
                                    tint = colors.labelSecondary,
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                        )
                    }
                } else {
                    recordings.forEach { rec ->
                        item {
                            val isThisPlaying = playingPath == rec.file.absolutePath
                            val preciseClick = rememberPreciseClickState()
                            val menuItems = remember(rec, isDe) {
                                listOf(
                                    DropdownItem(
                                        text = loc("Rename", "Umbenennen"),
                                        icon = { m ->
                                            Icon(
                                                imageVector = COUIIcons.Rename,
                                                contentDescription = null,
                                                tint = colors.labelPrimary,
                                                modifier = m
                                            )
                                        }
                                    ),
                                    DropdownItem(
                                        text = loc("Share", "Teilen"),
                                        icon = { m ->
                                            Icon(
                                                imageVector = COUIIcons.Share,
                                                contentDescription = null,
                                                tint = colors.labelPrimary,
                                                modifier = m
                                            )
                                        }
                                    ),
                                    DropdownItem(
                                        text = loc("Delete", "Löschen"),
                                        alert = true,
                                        icon = { m ->
                                            Icon(
                                                imageVector = COUIIcons.Delete,
                                                contentDescription = null,
                                                tint = colors.error,
                                                modifier = m
                                            )
                                        }
                                    )
                                )
                            }
                            Box {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .preciseClickAnchor(preciseClick)
                                        .combinedClickable(
                                            onClick = {
                                                runCatching {
                                                    mediaPlayer?.stop()
                                                    mediaPlayer?.release()
                                                    mediaPlayer = null
                                                }
                                                if (isThisPlaying) {
                                                    playingPath = null
                                                } else {
                                                    runCatching {
                                                        val mp = MediaPlayer().apply {
                                                            setDataSource(rec.file.absolutePath)
                                                            prepare()
                                                            setOnCompletionListener {
                                                                playingPath = null
                                                                release()
                                                                mediaPlayer = null
                                                            }
                                                            start()
                                                        }
                                                        mediaPlayer = mp
                                                        playingPath = rec.file.absolutePath
                                                    }
                                                }
                                            },
                                            onLongClick = {
                                                view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                                                menuRec = rec
                                            }
                                        )
                                        .padding(horizontal = 16.dp, vertical = 14.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(36.dp)
                                            .clip(CircleShape)
                                            .background(colors.secondary),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Icon(
                                            imageVector = if (isThisPlaying) COUIIcons.Basic.Close else COUIIcons.Play,
                                            contentDescription = null,
                                            tint = colors.primaryText,
                                            modifier = Modifier.size(18.dp)
                                        )
                                    }
                                    Spacer(modifier = Modifier.width(14.dp))
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = rec.file.nameWithoutExtension,
                                            style = COUITheme.textStyles.headlineXS,
                                            color = colors.labelPrimary
                                        )
                                        Text(
                                            text = dateFmt.format(Date(rec.file.lastModified())),
                                            style = COUITheme.textStyles.bodyXS,
                                            color = colors.labelSecondary
                                        )
                                    }
                                }

                                // Authentic COUI 17 blurred popup list menu anchored at finger touch point
                                OverlayListPopup(
                                    show = menuRec == rec,
                                    alignment = PopupPositionProvider.Align.End,
                                    preciseClickState = preciseClick,
                                    onDismissRequest = { menuRec = null }
                                ) {
                                    ListPopupColumn {
                                        menuItems.forEachIndexed { idx, item ->
                                            DropdownImpl(
                                                item = item,
                                                optionSize = menuItems.size,
                                                isSelected = false,
                                                index = idx,
                                                reserveIconSlot = true,
                                                onSelectedIndexChange = { chosen ->
                                                    menuRec = null
                                                    when (chosen) {
                                                        0 -> {
                                                            renameInput = rec.file.nameWithoutExtension
                                                            renameRec = rec
                                                        }
                                                        1 -> {
                                                            runCatching {
                                                                val uri = FileProvider.getUriForFile(
                                                                    ctx,
                                                                    "${ctx.packageName}.provider",
                                                                    rec.file
                                                                )
                                                                val share = Intent(Intent.ACTION_SEND).apply {
                                                                    type = "audio/wav"
                                                                    putExtra(Intent.EXTRA_STREAM, uri)
                                                                    clipData = android.content.ClipData.newRawUri(rec.file.name, uri)
                                                                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                                                }
                                                                ctx.startActivity(
                                                                    Intent.createChooser(share, rec.file.nameWithoutExtension)
                                                                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                                                )
                                                            }.onFailure { android.util.Log.w("ColorOsRecorder", "Share recording failed", it) }
                                                        }
                                                        2 -> {
                                                            if (isThisPlaying) {
                                                                runCatching { mediaPlayer?.stop(); mediaPlayer?.release() }
                                                                mediaPlayer = null
                                                                playingPath = null
                                                            }
                                                            deleteItem(rec)
                                                        }
                                                    }
                                                }
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun ColorOsWorkoutScreen(
    app: LibrePodsApplication,
    onBack: () -> Unit
) {
    val workoutState by app.workoutManager.state.collectAsState()
    val colors = COUITheme.colorScheme
    val isDe = Locale.getDefault().language.equals("de", ignoreCase = true)
    fun loc(en: String, de: String) = if (isDe) de else en

    val sec = workoutState.measuredSeconds.toLong()
    val timeText = String.format(Locale.US, "%02d:%02d:%02d", sec / 3600, (sec % 3600) / 60, sec % 60)

    CouiPage(
        title = loc("Workout", "Workout"),
        onBack = onBack,
        topBarStyle = CouiTopBarStyle.Large,
    ) {
        item(key = "workout_live") {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 16.dp)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp, vertical = 24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        text = workoutState.latestBpm?.let { "$it BPM" } ?: "-- BPM",
                        fontSize = 40.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = colors.labelPrimary
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = timeText,
                        fontSize = 20.sp,
                        fontWeight = FontWeight.Medium,
                        color = colors.primaryText
                    )
                    Spacer(modifier = Modifier.height(18.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        if (!workoutState.active) {
                            Button(
                                onClick = { app.workoutManager.start() },
                                colors = ButtonDefaults.buttonColorsPrimary(),
                                modifier = Modifier
                                    .weight(1f)
                                    .height(46.dp)
                            ) {
                                Text(loc("Start", "Starten"), style = COUITheme.textStyles.buttonL)
                            }
                        } else {
                            Button(
                                onClick = {
                                    if (workoutState.paused) app.workoutManager.resume()
                                    else app.workoutManager.pause()
                                },
                                colors = ButtonDefaults.buttonColors(),
                                modifier = Modifier
                                    .weight(1f)
                                    .height(46.dp)
                            ) {
                                Text(
                                    text = if (workoutState.paused) loc("Resume", "Fortsetzen") else loc("Pause", "Pause"),
                                    style = COUITheme.textStyles.buttonL
                                )
                            }
                            Button(
                                onClick = { app.workoutManager.stop() },
                                colors = ButtonDefaults.buttonColors(
                                    color = colors.error,
                                    contentColor = colors.onError
                                ),
                                modifier = Modifier
                                    .weight(1f)
                                    .height(46.dp)
                            ) {
                                Text(loc("Stop", "Beenden"), style = COUITheme.textStyles.buttonL)
                            }
                        }
                    }
                }
            }
        }

        item(key = "workout_zones") {
            PreferenceCategory(title = loc("Heart Rate Zones", "Herzfrequenzzonen"))
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 16.dp)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 18.dp, vertical = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    val totalSec = workoutState.zoneCounts.sum().coerceAtLeast(1)
                    val zoneColors = listOf(colors.blue, colors.green, colors.yellow, colors.orange, colors.red)
                    HeartRateZone.entries.forEachIndexed { idx, zone ->
                        val zSec = workoutState.zoneCounts.getOrElse(idx) { 0 }
                        val frac = (zSec.toFloat() / totalSec.toFloat()).coerceIn(0f, 1f)
                        val zColor = zoneColors.getOrElse(idx) { colors.primary }
                        Column {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = "${zone.label} BPM",
                                    style = COUITheme.textStyles.bodyS,
                                    color = colors.labelPrimary
                                )
                                Text(
                                    text = String.format(Locale.US, "%02d:%02d", zSec / 60, zSec % 60),
                                    style = COUITheme.textStyles.bodyXS,
                                    color = colors.labelSecondary
                                )
                            }
                            Spacer(modifier = Modifier.height(6.dp))
                            LinearProgressIndicator(
                                progress = frac,
                                modifier = Modifier.fillMaxWidth(),
                                height = 7.dp,
                                colors = ProgressIndicatorDefaults.progressIndicatorColors(
                                    foregroundColor = zColor,
                                    backgroundColor = colors.container12
                                )
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun ColorOsTransparencyScreen(
    device: AppleDevice,
    onBack: () -> Unit
) {
    val state by device.state.collectAsState()
    val isConnected = device.connectionState.collectAsState().value == ConnectionState.CONNECTED
    val isDe = Locale.getDefault().language.equals("de", ignoreCase = true)
    fun loc(en: String, de: String) = if (isDe) de else en

    var enabled by rememberSaveable { mutableStateOf(false) }
    var amp by rememberSaveable { mutableFloatStateOf(50f) }
    var balance by rememberSaveable { mutableFloatStateOf(0f) }
    var tone by rememberSaveable { mutableFloatStateOf(0f) }
    var anr by rememberSaveable { mutableFloatStateOf(0f) }
    var boost by rememberSaveable { mutableStateOf(false) }
    var eqArr by remember { mutableStateOf(FloatArray(8)) }
    var userEdited by remember { mutableStateOf(false) }
    var dirty by remember { mutableStateOf(false) }

    fun applyParsed(parsed: TransparencySettings) {
        enabled = parsed.enabled
        amp = (parsed.netAmplification * 100f).coerceIn(-100f, 100f)
        balance = (parsed.balance * 100f).coerceIn(-100f, 100f)
        tone = (parsed.leftTone * 100f).coerceIn(-100f, 100f)
        anr = (parsed.leftAmbientNoiseReduction * 100f).coerceIn(0f, 100f)
        boost = parsed.leftConversationBoost
        eqArr = parsed.leftEQ.copyOf()
    }

    LaunchedEffect(Unit) {
        val fresh = kotlinx.coroutines.withContext(Dispatchers.IO) {
            device.readATTCharacteristic(ATTHandle.TRANSPARENCY)
        }
        if (fresh != null && !userEdited) {
            parseTransparencySettingsResponse(fresh)?.let { applyParsed(it) }
        }
    }

    LaunchedEffect(state.transparencyData) {
        if (userEdited) return@LaunchedEffect
        parseTransparencySettingsResponse(state.transparencyData)?.let { applyParsed(it) }
    }

    fun buildTransparency(): TransparencySettings {
        val ampF = amp / 100f
        val balF = balance / 100f
        val toneF = tone / 100f
        val anrF = anr / 100f
        val (leftAmp, rightAmp) = me.kavishdevar.librepods.core.bluetooth.att.types.splitAmplificationBalance(
            amplification = ampF,
            balance = balF
        )
        return TransparencySettings(
            enabled = enabled,
            leftEQ = eqArr,
            rightEQ = eqArr,
            leftAmplification = leftAmp,
            rightAmplification = rightAmp,
            leftTone = toneF,
            rightTone = toneF,
            leftConversationBoost = boost,
            rightConversationBoost = boost,
            leftAmbientNoiseReduction = anrF,
            rightAmbientNoiseReduction = anrF,
            netAmplification = ampF,
            balance = balF
        )
    }

    fun commit(showToast: Boolean = true) {
        dirty = false
        val updated = buildTransparency()
        sendTransparencySettings(
            writer = { handle, bytes ->
                kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch {
                    device.writeATTCharacteristic(handle, bytes)
                }
            },
            transparencySettings = updated
        )
        if (showToast) {
            me.kavishdevar.librepods.utils.SettingsSavedToast.show()
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            if (dirty) commit(showToast = false)
        }
    }

    CouiPage(
        title = loc("Customize Transparency Mode", "Transparenzmodus anpassen"),
        onBack = onBack,
        topBarStyle = CouiTopBarStyle.Large,
    ) {
        item(key = "transp_toggles") {
            CouiCardSection {
                item {
                    SwitchPreference(
                        title = loc("Custom Transparency Mode", "Benutzerdefinierter Transparenzmodus"),
                        summary = loc(
                            "Adjust amplification, balance, tone and ambient noise reduction.",
                            "Verstärkung, Balance, Klang und Umgebungsgeräuschreduzierung anpassen."
                        ),
                        checked = enabled,
                        enabled = isConnected,
                        onCheckedChange = {
                            userEdited = true
                            enabled = it
                            commit()
                        }
                    )
                }
                item {
                    SwitchPreference(
                        title = loc("Conversation Boost", "Konversationsverstärkung"),
                        summary = loc(
                            "Focus on the voice of the person speaking in front of you.",
                            "Fokussiert auf die Stimme der Person direkt vor dir."
                        ),
                        checked = boost,
                        enabled = isConnected && enabled,
                        onCheckedChange = {
                            userEdited = true
                            boost = it
                            commit()
                        }
                    )
                }
            }
        }

        item(key = "transp_sliders") {
            CouiCardSection(title = loc("Sound Adjustments", "Klanganpassungen")) {
                item {
                    SliderPreference(
                        value = amp,
                        onValueChange = { userEdited = true; dirty = true; amp = it },
                        onValueChangeFinished = { commit() },
                        title = loc("Amplification", "Verstärkung"),
                        valueText = "${amp.roundToInt()}%",
                        valueRange = -100f..100f,
                        enabled = isConnected && enabled,
                        showKeyPoints = true,
                        keyPoints = listOf(-100f, 0f, 100f),
                        magnetThreshold = 0.04f,
                        material = true
                    )
                }
                item {
                    SliderPreference(
                        value = balance,
                        onValueChange = { userEdited = true; dirty = true; balance = it },
                        onValueChangeFinished = { commit() },
                        title = loc("Balance", "Balance"),
                        valueText = "${balance.roundToInt()}%",
                        valueRange = -100f..100f,
                        enabled = isConnected && enabled,
                        showKeyPoints = true,
                        keyPoints = listOf(-100f, 0f, 100f),
                        magnetThreshold = 0.04f,
                        material = true
                    )
                }
                item {
                    SliderPreference(
                        value = tone,
                        onValueChange = { userEdited = true; dirty = true; tone = it },
                        onValueChangeFinished = { commit() },
                        title = loc("Tone", "Klangfarbe"),
                        valueText = "${tone.roundToInt()}%",
                        valueRange = -100f..100f,
                        enabled = isConnected && enabled,
                        showKeyPoints = true,
                        keyPoints = listOf(-100f, 0f, 100f),
                        magnetThreshold = 0.04f,
                        material = true
                    )
                }
                item {
                    SliderPreference(
                        value = anr,
                        onValueChange = { userEdited = true; dirty = true; anr = it },
                        onValueChangeFinished = { commit() },
                        title = loc("Ambient Noise Reduction", "Umgebungsgeräuschreduzierung"),
                        valueText = "${anr.roundToInt()}%",
                        valueRange = 0f..100f,
                        enabled = isConnected && enabled,
                        showKeyPoints = true,
                        keyPoints = listOf(0f, 50f, 100f),
                        magnetThreshold = 0.03f,
                        material = true
                    )
                }
            }
        }
    }
}
